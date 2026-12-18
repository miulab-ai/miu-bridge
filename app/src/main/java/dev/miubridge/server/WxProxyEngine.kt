package dev.miubridge.server

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure JVM / Kotlin reverse SOCKS5 client engine for Miu wxproxy.
 * Connects outbound over WSS to `wxproxy-server.mjs`, authenticates with `tunnelToken`,
 * and forwards validated public-IPv4 TCP streams with windowed backpressure.
 *
 * Kept free of Android Context so it can be thoroughly unit- and integration-tested on the JVM.
 */
class WxProxyEngine(
    private val wsUrl: String,
    private val tunnelToken: String,
    private val allowPrivate: Boolean = false,
    private val lookup: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) },
    private val maxStreams: Int = WxProxyProtocol.MAX_STREAMS_PER_TUNNEL,
    private val wsHighWater: Long = WxProxyProtocol.WS_HIGH_WATER,
    private val onStatus: (Status) -> Unit = {},
    private val onTouchAwake: () -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    data class Status(
        val connected: Boolean,
        val userId: String = "",
        val activeStreams: Int = 0,
        val reason: String = "",
        val permanentAuthError: Boolean = false,
    )

    private class StreamState(
        val id: Long,
        val socket: Socket,
        val ws: WebSocket,
        val writeQueue: Channel<ByteArray> = Channel(capacity = Channel.UNLIMITED),
        val sendWindow: AtomicInteger = AtomicInteger(WxProxyProtocol.STREAM_WINDOW),
        val windowSignal: Channel<Unit> = Channel(capacity = Channel.CONFLATED),
        val lastActiveAt: AtomicLong = AtomicLong(System.currentTimeMillis()),
        val closed: AtomicBoolean = AtomicBoolean(false),
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(WxProxyProtocol.CONNECT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val stopped = AtomicBoolean(false)
    private val reconnectSignal = Channel<Unit>(capacity = Channel.CONFLATED)
    private var scope: CoroutineScope? = null
    @Volatile private var activeWs: WebSocket? = null
    @Volatile private var authedUserId: String = ""
    private val streams = ConcurrentHashMap<Long, StreamState>()
    private val pendingOpens = ConcurrentHashMap.newKeySet<Long>()

    fun start() {
        if (scope != null) return
        stopped.set(false)
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        s.launch {
            var backoffMs = 1_000L
            while (isActive && !stopped.get()) {
                val closedSignal = Job()
                val authFailed = AtomicBoolean(false)
                val lastSeen = AtomicLong(System.currentTimeMillis())
                val authed = AtomicBoolean(false)

                val listener = object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (activeWs !== webSocket || stopped.get()) return
                        lastSeen.set(System.currentTimeMillis())
                        onTouchAwake()
                        val authMsg = JSONObject()
                            .put("type", "auth")
                            .put("token", tunnelToken)
                            .toString()
                        webSocket.send(authMsg)
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (activeWs !== webSocket || stopped.get()) return
                        lastSeen.set(System.currentTimeMillis())
                        val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
                        if (msg.optString("type") == "auth_ok") {
                            authed.set(true)
                            backoffMs = 1_000L
                            authedUserId = msg.optString("userId", "")
                            onTouchAwake()
                            emitStatus(connected = true, reason = "connected")
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        if (activeWs !== webSocket || stopped.get() || !authed.get()) return
                        lastSeen.set(System.currentTimeMillis())
                        val frame = WxProxyProtocol.unpackFrame(bytes.toByteArray()) ?: return
                        when (frame.type) {
                            WxProxyProtocol.T_PING -> {
                                sendBinary(webSocket, WxProxyProtocol.packFrame(WxProxyProtocol.T_PONG, 0L))
                            }
                            WxProxyProtocol.T_PONG -> Unit
                            WxProxyProtocol.T_OPEN -> {
                                s.launch { handleOpen(s, webSocket, frame.streamId, frame.payload) }
                            }
                            WxProxyProtocol.T_DATA -> {
                                val st = streams[frame.streamId] ?: return
                                if (frame.payload.isEmpty() || st.closed.get()) return
                                st.lastActiveAt.set(System.currentTimeMillis())
                                st.writeQueue.trySend(frame.payload)
                            }
                            WxProxyProtocol.T_ACK -> {
                                val st = streams[frame.streamId] ?: return
                                if (frame.payload.size < 4) return
                                val acked = ByteBuffer.wrap(frame.payload, 0, 4).int
                                if (acked <= 0) return
                                while (true) {
                                    val cur = st.sendWindow.get()
                                    val next = (cur + acked).coerceAtMost(WxProxyProtocol.STREAM_WINDOW)
                                    if (st.sendWindow.compareAndSet(cur, next)) break
                                }
                                st.windowSignal.trySend(Unit)
                            }
                            WxProxyProtocol.T_CLOSE -> {
                                closeStream(frame.streamId, sendClose = false, sockWs = webSocket)
                            }
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        if (code == 4001 || code == 4003) authFailed.set(true)
                        webSocket.close(1000, null)
                        closedSignal.cancel()
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        if (code == 4001 || code == 4003) authFailed.set(true)
                        closedSignal.cancel()
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        log("ws failed: ${t.javaClass.simpleName} ${response?.code ?: ""}")
                        if (response?.code == 401 || response?.code == 403) {
                            authFailed.set(true)
                        }
                        closedSignal.cancel()
                    }
                }

                val ws = http.newWebSocket(Request.Builder().url(wsUrl).build(), listener)
                activeWs = ws

                val watchdog = s.launch {
                    while (isActive) {
                        delay(WxProxyProtocol.PING_INTERVAL_MS)
                        val now = System.currentTimeMillis()
                        if (now - lastSeen.get() > WxProxyProtocol.HEARTBEAT_SILENCE_MS) {
                            log("heartbeat silence exceeded; closing ws")
                            ws.cancel()
                            return@launch
                        }
                        if (authed.get()) {
                            sendBinary(ws, WxProxyProtocol.packFrame(WxProxyProtocol.T_PING, 0L))
                        }
                        // Sweep idle streams
                        for (st in streams.values) {
                            if (now - st.lastActiveAt.get() > WxProxyProtocol.STREAM_IDLE_TIMEOUT_MS) {
                                closeStream(st.id, sendClose = true, sockWs = ws)
                            }
                        }
                    }
                }

                closedSignal.join()
                watchdog.cancel()
                if (activeWs === ws) activeWs = null
                ws.cancel()
                closeAllStreams()

                if (stopped.get()) break
                if (authFailed.get()) {
                    emitStatus(connected = false, reason = "auth_rejected", permanentAuthError = true)
                    break
                }
                emitStatus(connected = false, reason = "reconnecting:${backoffMs / 1000}s")
                val nudged = withTimeoutOrNull(backoffMs) {
                    reconnectSignal.receive()
                    true
                } == true
                backoffMs = if (nudged) 1_000L else (backoffMs * 9 / 5).coerceAtMost(30_000L)
            }
        }
    }

    /**
     * Immediately wakes a sleeping reconnect backoff (e.g. when Android ConnectivityManager reports
     * network restored). Set [dropActive] = true when the previous network vanished so a stale
     * socket is torn down immediately instead of waiting for heartbeat silence.
     */
    fun nudgeReconnect(dropActive: Boolean = false) {
        if (stopped.get()) return
        if (dropActive) {
            activeWs?.cancel()
        }
        reconnectSignal.trySend(Unit)
    }

    fun stop() {
        stopped.set(true)
        scope?.cancel()
        scope = null
        closeAllStreams()
        activeWs?.close(1000, "stop")
        activeWs = null
        authedUserId = ""
        emitStatus(connected = false, reason = "stopped")
    }

    private fun emitStatus(connected: Boolean, reason: String = "", permanentAuthError: Boolean = false) {
        onStatus(
            Status(
                connected = connected,
                userId = if (connected) authedUserId else "",
                activeStreams = streams.size,
                reason = reason,
                permanentAuthError = permanentAuthError,
            )
        )
    }

    private fun sendBinary(ws: WebSocket, bytes: ByteArray): Boolean {
        return runCatching { ws.send(bytes.toByteString(0, bytes.size)) }.getOrDefault(false)
    }

    private suspend fun handleOpen(s: CoroutineScope, ws: WebSocket, streamId: Long, payload: ByteArray) {
        if (activeWs !== ws || stopped.get()) return
        if (streams.size + pendingOpens.size >= maxStreams || !pendingOpens.add(streamId) || streams.containsKey(streamId)) {
            pendingOpens.remove(streamId)
            sendBinary(ws, WxProxyProtocol.packFrame(WxProxyProtocol.T_OPEN_ERR, streamId, byteArrayOf(WxProxyProtocol.SOCKS_ERR_GENERAL)))
            return
        }

        val req = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull()
        if (req == null) {
            pendingOpens.remove(streamId)
            sendBinary(ws, WxProxyProtocol.packFrame(WxProxyProtocol.T_OPEN_ERR, streamId, byteArrayOf(WxProxyProtocol.SOCKS_ERR_GENERAL)))
            return
        }
        val host = req.optString("host", "")
        val port = req.optInt("port", -1)

        val targetIp = try {
            WxProxyProtocol.resolvePublicIpv4(host, port, allowPrivate = allowPrivate, lookup = lookup)
        } catch (err: WxProxyProtocol.BlockedTargetException) {
            pendingOpens.remove(streamId)
            if (activeWs === ws) {
                sendBinary(ws, WxProxyProtocol.packFrame(WxProxyProtocol.T_OPEN_ERR, streamId, byteArrayOf(err.socksCode)))
            }
            return
        } catch (_: Exception) {
            pendingOpens.remove(streamId)
            if (activeWs === ws) {
                sendBinary(ws, WxProxyProtocol.packFrame(WxProxyProtocol.T_OPEN_ERR, streamId, byteArrayOf(WxProxyProtocol.SOCKS_ERR_BLOCKED)))
            }
            return
        }

        if (activeWs !== ws || stopped.get()) {
            pendingOpens.remove(streamId)
            return
        }

        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(targetIp, port), WxProxyProtocol.CONNECT_TIMEOUT_MS)
        } catch (err: Exception) {
            pendingOpens.remove(streamId)
            runCatching { socket.close() }
            if (activeWs === ws) {
                val code = if (err is ConnectException) WxProxyProtocol.SOCKS_ERR_CONN_REFUSED else WxProxyProtocol.SOCKS_ERR_HOST_UNREACHABLE
                sendBinary(ws, WxProxyProtocol.packFrame(WxProxyProtocol.T_OPEN_ERR, streamId, byteArrayOf(code)))
            }
            return
        }

        val st = StreamState(id = streamId, socket = socket, ws = ws)
        streams[streamId] = st
        pendingOpens.remove(streamId)

        if (activeWs !== ws || stopped.get()) {
            closeStream(streamId, sendClose = false, sockWs = ws)
            return
        }

        onTouchAwake()
        sendBinary(ws, WxProxyProtocol.packFrame(WxProxyProtocol.T_OPEN_OK, streamId))
        emitStatus(connected = true, reason = "connected")

        // Downlink writer coroutine: WS T_DATA -> TCP socket, sends T_ACK after write
        s.launch {
            try {
                val out = socket.getOutputStream()
                for (chunk in st.writeQueue) {
                    if (st.closed.get() || activeWs !== ws) break
                    out.write(chunk)
                    st.lastActiveAt.set(System.currentTimeMillis())
                    if (activeWs === ws && !st.closed.get()) {
                        sendBinary(ws, WxProxyProtocol.packAck(streamId, chunk.size))
                    }
                }
            } catch (_: Exception) {
                // Socket write error -> close stream
            } finally {
                closeStream(streamId, sendClose = true, sockWs = ws)
            }
        }

        // Uplink reader coroutine: TCP socket -> WS T_DATA, honors sendWindow + wsHighWater
        s.launch {
            val buf = ByteArray(WxProxyProtocol.MAX_DATA_CHUNK)
            try {
                val input = socket.getInputStream()
                while (!st.closed.get() && activeWs === ws && !stopped.get()) {
                    // Backpressure: wait while sendWindow <= 0 or WebSocket outbound queue exceeds high water
                    while (!st.closed.get() && activeWs === ws && !stopped.get()) {
                        val winOk = st.sendWindow.get() > 0
                        val queueOk = ws.queueSize() < wsHighWater
                        if (winOk && queueOk) break
                        if (!queueOk) {
                            delay(20)
                        } else {
                            st.windowSignal.receive()
                        }
                    }
                    if (st.closed.get() || activeWs !== ws || stopped.get()) break

                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    st.lastActiveAt.set(System.currentTimeMillis())
                    st.sendWindow.addAndGet(-n)
                    val slice = if (n == buf.size) buf.copyOf() else buf.copyOfRange(0, n)
                    if (!sendBinary(ws, WxProxyProtocol.packFrame(WxProxyProtocol.T_DATA, streamId, slice))) {
                        break
                    }
                }
            } catch (_: Exception) {
                // Socket read closed / errored
            } finally {
                closeStream(streamId, sendClose = true, sockWs = ws)
            }
        }
    }

    private fun closeStream(streamId: Long, sendClose: Boolean, sockWs: WebSocket?) {
        val st = streams.remove(streamId) ?: return
        if (!st.closed.compareAndSet(false, true)) return
        st.writeQueue.close()
        st.windowSignal.close()
        if (sendClose && sockWs != null && activeWs === sockWs) {
            sendBinary(sockWs, WxProxyProtocol.packFrame(WxProxyProtocol.T_CLOSE, streamId))
        }
        runCatching { st.socket.close() }
        if (activeWs != null && !stopped.get()) {
            emitStatus(connected = true, reason = "connected")
        }
    }

    private fun closeAllStreams() {
        pendingOpens.clear()
        for (id in streams.keys.toList()) {
            closeStream(id, sendClose = false, sockWs = null)
        }
    }
}
