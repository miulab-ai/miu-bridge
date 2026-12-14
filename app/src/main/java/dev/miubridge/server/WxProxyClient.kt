package dev.miubridge.server

import android.content.Context
import android.util.Log
import dev.miubridge.R
import dev.miubridge.core.Awake
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Android lifecycle + preferences wrapper around [WxProxyEngine].
 * Owned by [dev.miubridge.BridgeService] alongside [RelayClient].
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
