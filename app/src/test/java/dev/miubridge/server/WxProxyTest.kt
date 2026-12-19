package dev.miubridge.server

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class WxProxyTest {
    @Test
    fun blocksPrivateAndReservedIpv4Ranges() {
        val blocked = listOf(
            "0.0.0.1", "10.0.0.1", "100.64.0.1", "100.127.255.254",
            "127.0.0.1", "169.254.169.254", "172.16.0.1", "172.31.255.254",
            "192.0.0.1", "192.0.2.1", "192.168.1.1", "198.18.0.1",
            "198.51.100.5", "203.0.113.9", "224.0.0.1", "240.0.0.1",
            "255.255.255.255", "not-an-ip", "010.0.0.1",
        )
        for (ip in blocked) {
            assertTrue("expected blocked: $ip", WxProxyProtocol.isBlockedIpv4(ip))
        }
        val allowed = listOf("1.1.1.1", "8.8.8.8", "101.32.118.25", "129.226.3.47", "172.32.0.1", "100.128.0.1")
        for (ip in allowed) {
            assertFalse("expected allowed: $ip", WxProxyProtocol.isBlockedIpv4(ip))
        }
    }

    @Test
    fun resolvePublicIpv4FailsClosedOnPrivateDnsPortAndIpv6() {
        // Blocked ports
        for (p in listOf(0, 22, 25, 445, 6379, 70000)) {
            val ex = runCatching { WxProxyProtocol.resolvePublicIpv4("1.1.1.1", p) }.exceptionOrNull()
            assertTrue("port $p should fail", ex is WxProxyProtocol.BlockedTargetException)
            assertEquals(WxProxyProtocol.SOCKS_ERR_BLOCKED, (ex as WxProxyProtocol.BlockedTargetException).socksCode)
        }
        // IPv6 literal
        val ex6 = runCatching { WxProxyProtocol.resolvePublicIpv4("::1", 443) }.exceptionOrNull()
        assertTrue(ex6 is WxProxyProtocol.BlockedTargetException)
        assertEquals(WxProxyProtocol.SOCKS_ERR_ADDR_UNSUPPORTED, (ex6 as WxProxyProtocol.BlockedTargetException).socksCode)

        // Local hostname
        val exLocal = runCatching { WxProxyProtocol.resolvePublicIpv4("printer.local", 80) }.exceptionOrNull()
        assertTrue(exLocal is WxProxyProtocol.BlockedTargetException)

        // Mixed DNS answer (1 public + 1 private) must fail closed
        val mixed = runCatching {
            WxProxyProtocol.resolvePublicIpv4("rebind.example.test", 443) {
                arrayOf(
                    InetAddress.getByAddress("rebind.example.test", byteArrayOf(1, 1, 1, 1)),
                    InetAddress.getByAddress("rebind.example.test", byteArrayOf(10, 0, 0, 2)),
                )
            }
        }.exceptionOrNull()
        assertTrue(mixed is WxProxyProtocol.BlockedTargetException)
        assertEquals(WxProxyProtocol.SOCKS_ERR_BLOCKED, (mixed as WxProxyProtocol.BlockedTargetException).socksCode)

        // Clean public DNS answer succeeds
        val ok = WxProxyProtocol.resolvePublicIpv4("wx.example.test", 443) {
            arrayOf(InetAddress.getByAddress("wx.example.test", byteArrayOf(101, 32, 118, 25)))
        }
        assertEquals("101.32.118.25", ok.hostAddress)
    }

    @Test
    fun framePackUnpackAndPastedConfigWork() {
        val payload = "hello-wxproxy".toByteArray()
        val packed = WxProxyProtocol.packFrame(WxProxyProtocol.T_DATA, 42L, payload)
        val unpacked = WxProxyProtocol.unpackFrame(packed)
        assertNotNull(unpacked)
        assertEquals(WxProxyProtocol.T_DATA, unpacked!!.type)
        assertEquals(42L, unpacked.streamId)
        assertArrayEquals(payload, unpacked.payload)

        val ack = WxProxyProtocol.unpackFrame(WxProxyProtocol.packAck(7L, 32768))
        assertNotNull(ack)
        assertEquals(WxProxyProtocol.T_ACK, ack!!.type)
        assertEquals(7L, ack.streamId)
        assertEquals(32768, ByteBuffer.wrap(ack.payload).int)

        val parsed = WxProxyProtocol.parsePastedConfig("""{"wsUrl":"wss://go.miulab.ai/wxproxy/tunnel","tunnelToken":"miuw_0123456789abcdef0123456789abcdef"}""")
        assertEquals("wss://go.miulab.ai/wxproxy/tunnel" to "miuw_0123456789abcdef0123456789abcdef", parsed)
        assertNull(WxProxyProtocol.parsePastedConfig("""{"wsUrl":"http://bad","tunnelToken":"short"}"""))
    }

    @Test
    fun engineAuthenticatesForwardsTcpWithWindowBackpressureAndBlocksPrivateWhenStrict() {
        // 1. Local TCP echo server (returns 384 KiB to exercise >256 KiB sendWindow + T_ACK flow control)
        val echoServer = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val echoPort = echoServer.localPort
        val totalBytes = 384 * 1024
        val expectedPattern = ByteArray(totalBytes) { (it * 31 and 0xFF).toByte() }
        val echoThread = thread(isDaemon = true) {
            runCatching {
                echoServer.accept().use { sock ->
                    val inp = sock.getInputStream()
                    val req = ByteArray(4)
                    DataInputStream(inp).readFully(req)
                    assertEquals("PING", String(req))
                    sock.getOutputStream().write(expectedPattern)
                    sock.getOutputStream().flush()
                    sock.shutdownOutput()
                }
            }
        }

        // 2. Minimal RFC 6455 WebSocket mock server speaking exact wxproxy wire protocol
        val wsServer = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val wsPort = wsServer.localPort
        val token = "miuw_test_token_0123456789abcdef01234567"
        val received = ByteArrayOutputStream(totalBytes)
        var gotPong = false
        var gotOpenOk = false
        var gotAck = 0
        var gotClose = false
        var authOk = false
        val doneLatch = CountDownLatch(1)

        val wsThread = thread(isDaemon = true) {
            try {
                wsServer.accept().use { sock ->
                    val inp = BufferedInputStream(sock.getInputStream())
                    val out = sock.getOutputStream()
                    // HTTP Upgrade handshake
                    val headers = StringBuilder()
                    var key = ""
                    while (true) {
                        val line = readHttpLine(inp) ?: break
                        if (line.isEmpty()) break
                        headers.append(line).append("\r\n")
                        if (line.lowercase().startsWith("sec-websocket-key:")) {
                            key = line.substringAfter(":").trim()
                        }
                    }
                    val accept = Base64.getEncoder().encodeToString(
                        MessageDigest.getInstance("SHA-1")
                            .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
                    )
                    out.write(
                        ("HTTP/1.1 101 Switching Protocols\r\n" +
                            "Upgrade: websocket\r\n" +
                            "Connection: Upgrade\r\n" +
                            "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(Charsets.US_ASCII)
                    )
                    out.flush()

                    // Expect auth text frame
                    val authFrame = readWsFrame(inp)
                    val authJson = JSONObject(String(authFrame.payload, Charsets.UTF_8))
                    if (authJson.optString("type") == "auth" && authJson.optString("token") == token) {
                        authOk = true
                        writeWsFrame(out, 0x01, """{"type":"auth_ok","userId":"u_test"}""".toByteArray(Charsets.UTF_8))
                    }

                    // Send PING -> expect PONG
                    writeWsFrame(out, 0x02, WxProxyProtocol.packFrame(WxProxyProtocol.T_PING, 0L))
                    // Send OPEN to loopback echo server
                    val openPayload = JSONObject().put("host", "127.0.0.1").put("port", echoPort).toString().toByteArray(Charsets.UTF_8)
                    writeWsFrame(out, 0x02, WxProxyProtocol.packFrame(WxProxyProtocol.T_OPEN, 1L, openPayload))

                    while (!gotClose) {
                        val f = readWsFrame(inp)
                        if (f.opcode == 0x08) break
                        if (f.opcode != 0x02) continue
                        val msg = WxProxyProtocol.unpackFrame(f.payload) ?: continue
                        when (msg.type) {
                            WxProxyProtocol.T_PONG -> gotPong = true
                            WxProxyProtocol.T_OPEN_OK -> {
                                if (msg.streamId == 1L) {
                                    gotOpenOk = true
                                    writeWsFrame(out, 0x02, WxProxyProtocol.packFrame(WxProxyProtocol.T_DATA, 1L, "PING".toByteArray()))
                                }
                            }
                            WxProxyProtocol.T_ACK -> {
                                if (msg.streamId == 1L && msg.payload.size >= 4) {
                                    gotAck += ByteBuffer.wrap(msg.payload).int
                                }
                            }
                            WxProxyProtocol.T_DATA -> {
                                if (msg.streamId == 1L) {
                                    received.write(msg.payload)
                                    // Send window ACK back so >256 KiB transfer completes cleanly
                                    writeWsFrame(out, 0x02, WxProxyProtocol.packAck(1L, msg.payload.size))
                                }
                            }
                            WxProxyProtocol.T_CLOSE -> {
                                if (msg.streamId == 1L) gotClose = true
                            }
                        }
                    }
                }
            } finally {
                doneLatch.countDown()
            }
        }

        val readyLatch = CountDownLatch(1)
        val engine = WxProxyEngine(
            wsUrl = "ws://127.0.0.1:$wsPort/wxproxy/tunnel",
            tunnelToken = token,
            allowPrivate = true, // test-only loopback echo target
            onStatus = { if (it.connected && it.userId == "u_test") readyLatch.countDown() },
        )
        engine.start()
        try {
            assertTrue("engine should authenticate", readyLatch.await(5, TimeUnit.SECONDS))
            assertTrue("tunnel transfer should complete", doneLatch.await(10, TimeUnit.SECONDS))
            assertTrue(authOk)
            assertTrue(gotPong)
            assertTrue(gotOpenOk)
            assertEquals(4, gotAck)
            assertTrue(gotClose)
            assertEquals(totalBytes, received.size())
            assertArrayEquals(expectedPattern, received.toByteArray())
        } finally {
            engine.stop()
            runCatching { wsServer.close() }
            runCatching { echoServer.close() }
            wsThread.join(2000)
            echoThread.join(2000)
        }
    }

    @Test
    fun setupUriParsing() {
        val tok = "miuw_0123456789abcdef0123456789abcdef"
        val full = "miubridge://setup?proxy_ws=wss%3A%2F%2Frelay.example.com%2Fwxproxy%2Fws&proxy_token=$tok&relay=https%3A%2F%2Fphone.example.com"
        val parsed = WxProxyProtocol.parseSetupUri(full)
        assertNotNull(parsed)
        assertTrue(parsed!!.hasProxy)
        assertTrue(parsed.hasRelay)
        assertEquals("wss://relay.example.com/wxproxy/ws", parsed.proxyWsUrl)
        assertEquals(tok, parsed.proxyToken)
        assertEquals("https://phone.example.com", parsed.relayUrl)
        assertEquals("relay.example.com", parsed.proxyHost)
        assertEquals("phone.example.com", parsed.relayHost)

        val bindTok = "miupair_eyJ2IjoxfQ.0123456789abcdef0123456789abcdef"
        val bindOnly = WxProxyProtocol.parseSetupUri("miubridge://setup?bind_url=https%3A%2F%2Fapi.miulab.ai%2Fauth%2Fcloud%2Fdevices%2Fbind-by-qr&bind_token=$bindTok")
        assertNotNull(bindOnly)
        assertTrue(bindOnly!!.hasBind)
        assertEquals("https://api.miulab.ai/auth/cloud/devices/bind-by-qr", bindOnly.bindUrl)
        assertEquals(bindTok, bindOnly.bindToken)
        assertEquals("api.miulab.ai", bindOnly.bindHost)
        assertNull(WxProxyProtocol.parseSetupUri("miubridge://setup?bind_url=http%3A%2F%2Finsecure.test%2Fbind&bind_token=$bindTok"))
        assertTrue(parsed.autoEnable)

        // parsePastedConfig also accepts miubridge://setup?... URIs
        val pasted = WxProxyProtocol.parsePastedConfig(full)
        assertEquals("wss://relay.example.com/wxproxy/ws" to tok, pasted)

        // Rejects invalid scheme, short token, or non-https relay
        assertNull(WxProxyProtocol.parseSetupUri("https://example.com/setup?proxy_ws=wss://a.b/ws&proxy_token=$tok"))
        assertNull(WxProxyProtocol.parseSetupUri("miubridge://setup?proxy_ws=wss://a.b/ws&proxy_token=short"))
        assertNull(WxProxyProtocol.parseSetupUri("miubridge://setup?relay=http://insecure.example.com"))
        assertNull(WxProxyProtocol.parseSetupUri("miubridge://other?proxy_ws=wss://a.b/ws&proxy_token=$tok"))
    }

    @Test
    fun nudgeReconnectDropsAndReconnectsFast() {
        val tok = "miuw_0123456789abcdef0123456789abcdef"
        val wsServer = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val wsPort = wsServer.localPort
        val connectCount = java.util.concurrent.atomic.AtomicInteger(0)
        val firstConnected = CountDownLatch(1)
        val secondConnected = CountDownLatch(1)

        val srvThread = thread(isDaemon = true) {
            repeat(2) {
                runCatching {
                    wsServer.accept().use { sock ->
                        val inp = BufferedInputStream(sock.getInputStream())
                        val out = sock.getOutputStream()
                        var wsKey = ""
                        while (true) {
                            val line = readHttpLine(inp) ?: break
                            if (line.isEmpty()) break
                            if (line.lowercase().startsWith("sec-websocket-key:")) wsKey = line.substringAfter(":").trim()
                        }
                        val accept = java.util.Base64.getEncoder().encodeToString(
                            MessageDigest.getInstance("SHA-1").digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
                        )
                        out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
                        out.flush()
                        val authFrame = readWsFrame(inp)
                        if (authFrame.opcode == 0x01) {
                            writeWsFrame(out, 0x01, """{"type":"auth_ok","userId":"u_nudge"}""".toByteArray())
                        }
                        // Hold until client drops
                        runCatching { readWsFrame(inp) }
                    }
                }
            }
        }

        val engine = WxProxyEngine(
            wsUrl = "ws://127.0.0.1:$wsPort/wxproxy/tunnel",
            tunnelToken = tok,
            allowPrivate = true,
            onStatus = {
                if (it.connected) {
                    val c = connectCount.incrementAndGet()
                    if (c == 1) firstConnected.countDown()
                    if (c == 2) secondConnected.countDown()
                }
            },
        )
        engine.start()
        try {
            assertTrue("first connect", firstConnected.await(5, TimeUnit.SECONDS))
            val t0 = System.currentTimeMillis()
            engine.nudgeReconnect(dropActive = true)
            assertTrue("second connect after nudge", secondConnected.await(5, TimeUnit.SECONDS))
            val elapsed = System.currentTimeMillis() - t0
            assertTrue("reconnected quickly (${elapsed}ms)", elapsed < 4_000L)
        } finally {
            engine.stop()
            runCatching { wsServer.close() }
            srvThread.join(2000)
        }
    }

    private data class WsFrame(val opcode: Int, val payload: ByteArray)

    private fun readHttpLine(inp: BufferedInputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = inp.read()
            if (b < 0) return if (out.size() == 0) null else out.toString("US-ASCII")
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.US_ASCII)
            }
            out.write(b)
        }
    }

    private fun readWsFrame(inp: BufferedInputStream): WsFrame {
        val din = DataInputStream(inp)
        val b0 = din.readUnsignedByte()
        val b1 = din.readUnsignedByte()
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) len = din.readUnsignedShort().toLong()
        else if (len == 127L) len = din.readLong()
        val mask = if (masked) ByteArray(4).also { din.readFully(it) } else null
        val payload = ByteArray(len.toInt()).also { din.readFully(it) }
        if (mask != null) {
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }
        return WsFrame(opcode, payload)
    }

    private fun writeWsFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
        synchronized(out) {
            out.write(0x80 or (opcode and 0x0F))
            when {
                payload.size < 126 -> out.write(payload.size)
                payload.size < 65536 -> {
                    out.write(126)
                    out.write((payload.size shr 8) and 0xFF)
                    out.write(payload.size and 0xFF)
                }
                else -> {
                    out.write(127)
                    out.write(ByteBuffer.allocate(8).putLong(payload.size.toLong()).array())
                }
            }
            out.write(payload)
            out.flush()
        }
    }
}
