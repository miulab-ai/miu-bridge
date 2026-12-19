package dev.miubridge.server

import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.ByteBuffer

/**
 * Shared frame protocol and fail-closed egress IP/port filter for Miu wxproxy.
 * Wire-compatible with miu-personal-agent/wxproxy/common.mjs and wxproxy-server.mjs.
 */
object WxProxyProtocol {
    const val T_OPEN: Byte = 1
    const val T_OPEN_OK: Byte = 2
    const val T_OPEN_ERR: Byte = 3
    const val T_DATA: Byte = 4
    const val T_ACK: Byte = 5
    const val T_CLOSE: Byte = 6
    const val T_PING: Byte = 7
    const val T_PONG: Byte = 8

    const val SOCKS_ERR_GENERAL: Byte = 0x01
    const val SOCKS_ERR_BLOCKED: Byte = 0x02
    const val SOCKS_ERR_HOST_UNREACHABLE: Byte = 0x04
    const val SOCKS_ERR_CONN_REFUSED: Byte = 0x05
    const val SOCKS_ERR_ADDR_UNSUPPORTED: Byte = 0x08

    const val MAX_DATA_CHUNK: Int = 32 * 1024
    const val STREAM_WINDOW: Int = 256 * 1024
    const val WS_HIGH_WATER: Long = 512L * 1024L
    const val MAX_STREAMS_PER_TUNNEL: Int = 64
    const val STREAM_IDLE_TIMEOUT_MS: Long = 10 * 60_000L
    const val CONNECT_TIMEOUT_MS: Int = 12_000
    const val HEARTBEAT_SILENCE_MS: Long = 65_000L
    const val PING_INTERVAL_MS: Long = 10_000L

    val BLOCKED_PORTS: Set<Int> = setOf(
        0, 22, 23, 25, 135, 136, 137, 138, 139, 445, 465, 587, 3306, 3389, 5432, 6379,
    )

    class BlockedTargetException(message: String, val socksCode: Byte) : Exception(message)

    data class Frame(val type: Byte, val streamId: Long, val payload: ByteArray)

    fun packFrame(type: Byte, streamId: Long, payload: ByteArray = ByteArray(0)): ByteArray {
        val buf = ByteBuffer.allocate(5 + payload.size)
        buf.put(type)
        buf.putInt(streamId.toInt())
        if (payload.isNotEmpty()) buf.put(payload)
        return buf.array()
    }

    fun packAck(streamId: Long, bytes: Int): ByteArray {
        val buf = ByteBuffer.allocate(9)
        buf.put(T_ACK)
        buf.putInt(streamId.toInt())
        buf.putInt(bytes)
        return buf.array()
    }

    fun unpackFrame(raw: ByteArray): Frame? {
        if (raw.size < 5) return null
        val buf = ByteBuffer.wrap(raw)
        val type = buf.get()
        val streamId = buf.int.toLong() and 0xFFFF_FFFFL
        val payload = if (raw.size > 5) raw.copyOfRange(5, raw.size) else ByteArray(0)
        return Frame(type, streamId, payload)
    }

    fun parseIpv4Octets(ip: String): IntArray? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0..3) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3) return null
            if (p.length > 1 && p[0] == '0') return null
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v
        }
        return out
    }

    fun isBlockedIpv4(ip: String): Boolean {
        val o = parseIpv4Octets(ip) ?: return true
        val a = o[0]
        val b = o[1]
        val c = o[2]
        if (a == 0) return true                          // 0.0.0.0/8
        if (a == 10) return true                         // 10.0.0.0/8
        if (a == 100 && b in 64..127) return true        // 100.64.0.0/10 (CGNAT / Tailscale)
        if (a == 127) return true                        // 127.0.0.0/8
        if (a == 169 && b == 254) return true            // 169.254.0.0/16
        if (a == 172 && b in 16..31) return true         // 172.16.0.0/12
        if (a == 192 && b == 0 && c == 0) return true    // 192.0.0.0/24
        if (a == 192 && b == 0 && c == 2) return true    // 192.0.2.0/24
        if (a == 192 && b == 168) return true            // 192.168.0.0/16
        if (a == 198 && (b == 18 || b == 19)) return true // 198.18.0.0/15
        if (a == 198 && b == 51 && c == 100) return true // 198.51.100.0/24
        if (a == 203 && b == 0 && c == 113) return true  // 203.0.113.0/24
        if (a >= 224) return true                        // 224.0.0.0/4 + 240.0.0.0/4
        return false
    }

    private fun looksLikeIpv6(host: String): Boolean {
        val s = host.removePrefix("[").removeSuffix("]")
        return s.contains(':')
    }

    /**
     * Validates host & port and resolves to a concrete public IPv4 address.
     * Fails closed if ANY returned DNS IPv4 answer is private/reserved, or if IPv6 is requested.
     */
    fun resolvePublicIpv4(
        host: String,
        port: Int,
        allowPrivate: Boolean = false,
        lookup: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) },
    ): Inet4Address {
        if (port !in 1..65535 || port in BLOCKED_PORTS) {
            throw BlockedTargetException("blocked port", SOCKS_ERR_BLOCKED)
        }
        val h = host.trim().lowercase()
        if (looksLikeIpv6(h)) {
            throw BlockedTargetException("ipv6 disabled", SOCKS_ERR_ADDR_UNSUPPORTED)
        }
        if (h.isEmpty() || h.length > 253 || h.any { it.isWhitespace() || it == '\u0000' || it == ':' || it == '/' || it == '\\' }) {
            throw BlockedTargetException("invalid host", SOCKS_ERR_BLOCKED)
        }
        if (!allowPrivate && (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".internal") || h.endsWith(".lan"))) {
            throw BlockedTargetException("blocked local hostname", SOCKS_ERR_BLOCKED)
        }

        val octets = parseIpv4Octets(h)
        if (octets != null) {
            if (!allowPrivate && isBlockedIpv4(h)) {
                throw BlockedTargetException("blocked private ip", SOCKS_ERR_BLOCKED)
            }
            val raw = byteArrayOf(octets[0].toByte(), octets[1].toByte(), octets[2].toByte(), octets[3].toByte())
            return InetAddress.getByAddress(h, raw) as Inet4Address
        }

        val addrs = try {
            lookup(h)
        } catch (_: Exception) {
            throw BlockedTargetException("dns lookup failed", SOCKS_ERR_HOST_UNREACHABLE)
        }
        val ipv4s = addrs.filterIsInstance<Inet4Address>()
        if (ipv4s.isEmpty()) {
            // Only IPv6 or no A records -> reject cleanly
            val code = if (addrs.any { it is Inet6Address }) SOCKS_ERR_ADDR_UNSUPPORTED else SOCKS_ERR_HOST_UNREACHABLE
            throw BlockedTargetException("no ipv4 records", code)
        }
        for (addr in ipv4s) {
            val ip = addr.hostAddress ?: throw BlockedTargetException("invalid ipv4", SOCKS_ERR_BLOCKED)
            if (!allowPrivate && isBlockedIpv4(ip)) {
                throw BlockedTargetException("dns resolved to blocked ip", SOCKS_ERR_BLOCKED)
            }
        }
        return ipv4s.first()
    }

    data class SetupLink(
        val proxyWsUrl: String? = null,
        val proxyToken: String? = null,
        val relayUrl: String? = null,
        val bindUrl: String? = null,
        val bindToken: String? = null,
        val autoEnable: Boolean = true,
    ) {
        val hasProxy: Boolean get() = !proxyWsUrl.isNullOrBlank() && !proxyToken.isNullOrBlank()
        val hasRelay: Boolean get() = !relayUrl.isNullOrBlank()
        val hasBind: Boolean get() = !bindUrl.isNullOrBlank() && !bindToken.isNullOrBlank()
        val proxyHost: String? get() = proxyWsUrl?.let { runCatching { java.net.URI(it).host }.getOrNull() }
        val relayHost: String? get() = relayUrl?.let { runCatching { java.net.URI(it).host }.getOrNull() }
        val bindHost: String? get() = bindUrl?.let { runCatching { java.net.URI(it).host }.getOrNull() }
    }

    /**
     * Parses a generic `miubridge://setup?...` QR / deep-link URI.
     * Supported query params (all optional, at least one of proxy or relay required):
     *   - proxy_ws / wsUrl: wss://...
     *   - proxy_token / tunnelToken: >= 24 chars
     *   - relay: https://... (comma-separated allowed if every item is valid https://)
     *   - auto_enable: "0" | "false" to save without enabling immediately (default true)
     */
    fun parseSetupUri(raw: String): SetupLink? {
        val text = raw.trim()
        if (!text.startsWith("miubridge://", ignoreCase = true)) return null
        val uri = runCatching { java.net.URI(text) }.getOrNull() ?: return null
        if (!uri.scheme.equals("miubridge", ignoreCase = true)) return null
        val host = (uri.host ?: "").lowercase()
        val path = (uri.path ?: "").lowercase()
        if (host != "setup" && path != "/setup") return null

        val params = mutableMapOf<String, String>()
        val rawQuery = uri.rawQuery ?: ""
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val k = if (eq >= 0) pair.substring(0, eq) else pair
            val v = if (eq >= 0) pair.substring(eq + 1) else ""
            val dk = runCatching { java.net.URLDecoder.decode(k, "UTF-8") }.getOrNull()?.trim() ?: continue
            val dv = runCatching { java.net.URLDecoder.decode(v, "UTF-8") }.getOrNull()?.trim() ?: continue
            if (dk.isNotEmpty() && dv.isNotEmpty()) params[dk] = dv
        }

        val rawWs = params["proxy_ws"] ?: params["wsUrl"] ?: params["ws_url"]
        val rawTok = params["proxy_token"] ?: params["tunnelToken"] ?: params["tunnel_token"]
        val hasAnyProxy = !rawWs.isNullOrBlank() || !rawTok.isNullOrBlank()
        val validProxyWs = if (hasAnyProxy) {
            if (rawWs != null && rawTok != null && isValidWsUrl(rawWs) && rawTok.length >= 24 && !rawTok.any { it.isWhitespace() || it == '\u0000' }) {
                rawWs
            } else {
                return null
            }
        } else null
        val validProxyTok = if (validProxyWs != null) rawTok else null

        val rawRelay = params["relay"]
        val validRelay = if (!rawRelay.isNullOrBlank()) {
            val parts = rawRelay.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isEmpty() || parts.any { !isValidHttpsUrl(it) }) return null
            parts.joinToString(",")
        } else null

        val rawBindUrl = params["bind_url"] ?: params["bindUrl"]
        val rawBindTok = params["bind_token"] ?: params["bindToken"]
        val hasAnyBind = !rawBindUrl.isNullOrBlank() || !rawBindTok.isNullOrBlank()
        val validBindUrl = if (hasAnyBind) {
            if (rawBindUrl != null && rawBindTok != null && isValidHttpsUrl(rawBindUrl) && rawBindTok.length >= 24 && !rawBindTok.any { it.isWhitespace() || it == '\u0000' }) {
                rawBindUrl
            } else {
                return null
            }
        } else null
        val validBindTok = if (validBindUrl != null) rawBindTok else null

        if (validProxyWs == null && validRelay == null && validBindUrl == null) return null
        val autoEnable = params["auto_enable"]?.lowercase() !in setOf("0", "false", "no")
        return SetupLink(
            proxyWsUrl = validProxyWs,
            proxyToken = validProxyTok,
            relayUrl = validRelay,
            bindUrl = validBindUrl,
            bindToken = validBindTok,
            autoEnable = autoEnable,
        )
    }

    /**
     * Parses pasted config input (JSON `{ wsUrl, tunnelToken }` or `miubridge://setup?...` URI).
     * Returns Pair(wsUrl, tunnelToken) or null if invalid.
     */
    fun parsePastedConfig(raw: String): Pair<String, String>? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (text.startsWith("miubridge://", ignoreCase = true)) {
            val link = parseSetupUri(text) ?: return null
            return if (link.hasProxy) link.proxyWsUrl!! to link.proxyToken!! else null
        }
        if (text.startsWith("{")) {
            val obj = runCatching { JSONObject(text) }.getOrNull() ?: return null
            val wsUrl = obj.optString("wsUrl", obj.optString("ws_url", "")).trim()
            val token = obj.optString("tunnelToken", obj.optString("tunnel_token", obj.optString("token", ""))).trim()
            return if (isValidWsUrl(wsUrl) && token.length >= 24) wsUrl to token else null
        }
        return null
    }

    fun isValidHttpsUrl(raw: String): Boolean {
        val s = raw.trim()
        if (!s.startsWith("https://")) return false
        return s.length in 10..512 && !s.any { it.isWhitespace() || it == '\u0000' }
    }

    fun isValidWsUrl(raw: String): Boolean {
        val s = raw.trim()
        if (!s.startsWith("wss://") && !s.startsWith("ws://")) return false
        return s.length in 10..512 && !s.any { it.isWhitespace() || it == '\u0000' }
    }
}
