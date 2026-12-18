package dev.miubridge.server

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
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
 * When enabled, holds standing PARTIAL_WAKE_LOCK + WifiLock and watches [ConnectivityManager]
 * so a plugged-in spare Android device keeps its home-broadband SOCKS5 tunnel alive 24/7
 * without freezing in Android Doze.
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
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var netSeenOnce = false

    private fun acquireKeepAliveLocks() {
        val appCtx = context.applicationContext
        runCatching {
            if (wakeLock == null) {
                val pm = appCtx.getSystemService(PowerManager::class.java)
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "miubridge:wxproxy")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld != true) wakeLock?.acquire()
        }.onFailure { Log.w(TAG, "acquire wakeLock failed: ${it.message}") }

        runCatching {
            if (wifiLock == null) {
                val wm = appCtx.getSystemService(WifiManager::class.java)
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "miubridge:wxproxy-wifi")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld != true) wifiLock?.acquire()
        }.onFailure { Log.w(TAG, "acquire wifiLock failed: ${it.message}") }
    }

    private fun releaseKeepAliveLocks() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wifiLock = null
    }

    private fun registerNetworkWatcher() {
        unregisterNetworkWatcher()
        netSeenOnce = false
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!netSeenOnce) {
                    netSeenOnce = true
                    return
                }
                Log.i(TAG, "network available -> nudging wxproxy reconnect")
                engine?.nudgeReconnect(dropActive = false)
            }

            override fun onLost(network: Network) {
                Log.i(TAG, "network lost -> dropping stale wxproxy socket")
                engine?.nudgeReconnect(dropActive = true)
            }
        }
        runCatching {
            cm.registerDefaultNetworkCallback(cb)
            netCallback = cb
        }.onFailure { Log.w(TAG, "registerDefaultNetworkCallback failed: ${it.message}") }
    }

    private fun unregisterNetworkWatcher() {
        val cb = netCallback ?: return
        netCallback = null
        runCatching {
            context.applicationContext.getSystemService(ConnectivityManager::class.java)
                ?.unregisterNetworkCallback(cb)
        }
    }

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
        acquireKeepAliveLocks()
        registerNetworkWatcher()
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
        unregisterNetworkWatcher()
        releaseKeepAliveLocks()
        engine?.stop()
        engine = null
        val cfg = Config.load(context)
        _state.value = State(
            enabled = cfg.enabled,
            configured = cfg.isValid,
            connected = false,
            message = context.getString(if (cfg.isValid) R.string.wxproxy_off else R.string.wxproxy_not_configured),
        )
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
