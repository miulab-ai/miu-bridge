package dev.miubridge.server

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.util.Log
import dev.miubridge.R
import dev.miubridge.core.Awake
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Android lifecycle + preferences wrapper around [WxProxyEngine].
 * Owned by [dev.miubridge.BridgeService] alongside [RelayClient].
 *
 * Holds a standing partial WakeLock + low-latency WifiLock ONLY while the wxproxy tunnel is
 * enabled and running, so screen-off Doze/radio sleep does not freeze the 10s WebSocket heartbeat
 * and kick cloud wxbot offline.
 */
class WxProxyClient(private val context: Context) {
    data class State(
        val enabled: Boolean = false,
        val configured: Boolean = false,
        val connected: Boolean = false,
        val userId: String = "",
        val activeStreams: Int = 0,
        val message: String = "",
    )

    private var engine: WxProxyEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    fun start() {
        stop()
        val cfg = Config.load(context)
        if (!cfg.enabled || !cfg.isValid) {
            _state.value = State(
                enabled = cfg.enabled,
                configured = cfg.isValid,
                connected = false,
                message = context.getString(if (cfg.isValid) R.string.wxproxy_off else R.string.wxproxy_not_configured),
            )
            return
        }
        acquireKeepAlive()
        registerNetworkWatch()
        _state.value = State(
            enabled = true,
            configured = true,
            connected = false,
            message = context.getString(R.string.wxproxy_connecting),
        )
        engine = WxProxyEngine(
            wsUrl = cfg.wsUrl,
            tunnelToken = cfg.tunnelToken,
            onTouchAwake = { Awake.touch() },
            log = { msg -> Log.i(TAG, msg) },
            onStatus = { st ->
                val text = when {
                    st.connected && st.userId.isNotBlank() ->
                        context.getString(R.string.wxproxy_connected_user, st.userId)
                    st.connected ->
                        context.getString(R.string.wxproxy_connected)
                    st.permanentAuthError ->
                        context.getString(R.string.wxproxy_auth_error)
                    st.reason.startsWith("reconnecting:") ->
                        context.getString(R.string.wxproxy_reconnecting, st.reason.removePrefix("reconnecting:"))
                    else ->
                        context.getString(R.string.wxproxy_off)
                }
                _state.value = State(
                    enabled = true,
                    configured = true,
                    connected = st.connected,
                    userId = st.userId,
                    activeStreams = st.activeStreams,
                    message = text,
                )
            },
        ).also { it.start() }
    }

    fun stop() {
        unregisterNetworkWatch()
        engine?.stop()
        engine = null
        releaseKeepAlive()
        val cfg = Config.load(context)
        _state.value = State(
            enabled = cfg.enabled,
            configured = cfg.isValid,
            connected = false,
            message = context.getString(if (cfg.isValid) R.string.wxproxy_off else R.string.wxproxy_not_configured),
        )
    }

    private fun acquireKeepAlive() {
        runCatching {
            val pm = context.applicationContext.getSystemService(PowerManager::class.java)
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "miubridge:wxproxy").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) wakeLock?.acquire()
        }.onFailure { Log.w(TAG, "wakeLock acquire failed: ${it.message}") }

        runCatching {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
            if (wifiLock == null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "miubridge:wxproxy").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) wifiLock?.acquire()
        }.onFailure { Log.w(TAG, "wifiLock acquire failed: ${it.message}") }
    }

    private fun releaseKeepAlive() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wifiLock = null
    }

    private fun registerNetworkWatch() {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!_state.value.connected) {
                    Log.i(TAG, "network available while disconnected; triggering immediate reconnect")
                    engine?.reconnectNow()
                }
            }
        }
        runCatching {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        }.onFailure { Log.w(TAG, "registerDefaultNetworkCallback failed: ${it.message}") }
    }

    private fun unregisterNetworkWatch() {
        val cb = networkCallback ?: return
        networkCallback = null
        runCatching {
            context.applicationContext.getSystemService(ConnectivityManager::class.java)
                ?.unregisterNetworkCallback(cb)
        }
    }

    data class Config(
        val enabled: Boolean,
        val wsUrl: String,
        val tunnelToken: String,
    ) {
        val isValid: Boolean
            get() = WxProxyProtocol.isValidWsUrl(wsUrl) && tunnelToken.trim().length >= 24

        companion object {
            const val DEFAULT_WS_URL = "wss://go.miulab.ai/wxproxy/tunnel"
            private const val PREFS = "wxproxy"

            fun load(context: Context): Config {
                val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                return Config(
                    enabled = p.getBoolean("enabled", false),
                    wsUrl = p.getString("ws_url", DEFAULT_WS_URL)?.trim().takeUnless { it.isNullOrEmpty() } ?: DEFAULT_WS_URL,
                    tunnelToken = p.getString("tunnel_token", "")?.trim().orEmpty(),
                )
            }

            fun save(context: Context, wsUrl: String, tunnelToken: String, enabled: Boolean) {
                val cleanUrl = wsUrl.trim().ifEmpty { DEFAULT_WS_URL }
                val cleanTok = tunnelToken.trim()
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putBoolean("enabled", enabled)
                    .putString("ws_url", cleanUrl)
                    .putString("tunnel_token", cleanTok)
                    .apply()
            }

            fun clear(context: Context) {
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putBoolean("enabled", false)
                    .remove("tunnel_token")
                    .apply()
            }
        }
    }

    companion object {
        private const val TAG = "WxProxyClient"
        private val _state = MutableStateFlow(State())
        val state: StateFlow<State> = _state
    }
}
