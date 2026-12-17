package dev.miubridge.phone

import dev.miubridge.core.CallTiming
import dev.miubridge.R
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.miubridge.core.CommandHandler
import dev.miubridge.core.CommandResult
import dev.miubridge.core.CommandSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

data class PhoneState(
    val shellReady: Boolean = false,
    val a11yReady: Boolean = false,
    val message: String = "",
    /** When an agent last acted on the background display (elapsedRealtime), 0 if never. */
    val lastUsedAt: Long = 0,
    /** The background display was put away after a while without use; the next call brings it back. */
    val resting: Boolean = false,
)

/**
 * Drives apps on a background virtual display: starts the shell-user helper through local adb,
 * keeps one authenticated connection to it, and reads the display through [ScreenReaderService].
 */

/** Packages whose text fields phone_type never writes to by guess: the lock screen and the system's own. */
private val SYSTEM_EDITORS = setOf("com.android.systemui", "android", "com.android.settings", "com.miui.securitycenter", "com.miui.securityinputmethod")

class PhoneController(private val context: Context) : CommandHandler {
    private val _state = MutableStateFlow(PhoneState())
    val state: StateFlow<PhoneState> = _state

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val setupLock = Mutex()
    private val sessionFile = File(context.filesDir, "phone_helper.json")

    private val screenKeeper = ScreenKeeper(context)
    @Volatile private var helper: HelperClient? = null
    @Volatile private var screen: Screen? = null
    private val lastSnapshots = ConcurrentHashMap<Int, UiSnapshot>()
    private val lastFrameHashes = ConcurrentHashMap<Int, String>()
    @Volatile private var lastWakeAt = 0L
    @Volatile private var lastWakeLocked: Boolean? = null
    @Volatile private var lastWakeInteractive: Boolean? = null
    @Volatile private var protectedDisplay = -1
    @Volatile private var protectedPkg: String? = null
    @Volatile private var protectedWindowVer = -1L
    @Volatile private var protectedCheckedAt = 0L
    @Volatile private var lastProtected: List<String> = emptyList()
    @Volatile private var pendingProtected: PendingProtected? = null

    private fun lastSnapshotOf(displayId: Int): UiSnapshot? = lastSnapshots[displayId]

    private fun setLastSnapshot(displayId: Int, snap: UiSnapshot?) {
        lastFrameHashes.remove(displayId)
        if (snap == null) lastSnapshots.remove(displayId) else lastSnapshots[displayId] = snap
    }

    private fun backgroundSnapshot(): UiSnapshot? = screen?.id?.let { lastSnapshots[it] }

    private class PendingProtected(
        val displayId: Int,
        val windowVer: Long,
        val job: Deferred<List<String>?>,
    )

    private class Screen(val id: Int, val width: Int, val height: Int, val dpi: Int)
    private class BadRequest(message: String, val code: String = "bad_request") : Exception(message)

    init {
        scope.launch {
            ScreenReaderService.current.collect { svc -> _state.update { it.copy(a11yReady = svc != null) } }
        }
    }

    private val prefs = context.getSharedPreferences("phone", Context.MODE_PRIVATE)
    /** Which apps the owner lets agents open (all, unless they chose otherwise). */
    val appPolicy = AppPolicy(context)

    /** The owner's choice to keep the screen dimly on (never auto-lock) while the service runs. */
    var standby: Boolean
        get() = prefs.getBoolean("standby", false)
        set(value) { prefs.edit().putBoolean("standby", value).apply() }

    /** Applies [standby] while the service runs; always off when it stops. */
    fun applyStandby(serviceRunning: Boolean) = screenKeeper.setStandby(serviceRunning && standby)

    private val setupLog = ArrayDeque<String>()

    private fun diag(line: String) {
        val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        synchronized(setupLog) {
            if (setupLog.size >= 40) setupLog.removeFirst()
            setupLog.addLast("$ts $line")
        }
    }

    /** Redacted diagnostic summary for troubleshooting setup failures (no tokens or private keys). */
    fun diagnosticLog(): String = buildString {
        appendLine("Miu Bridge ${dev.miubridge.BuildConfig.VERSION_NAME} (${dev.miubridge.BuildConfig.VERSION_CODE})")
        appendLine("Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})")
        appendLine("Wireless: on=${WirelessAdb.isOn(context)} paired=${WirelessAdb.isPaired(context)} canSwitchOn=${WirelessAdb.canSwitchOn(context)}")
        appendLine("State: shellReady=${state.value.shellReady} a11yReady=${state.value.a11yReady} resting=${state.value.resting}")
        appendLine("Message: ${state.value.message}")
        appendLine("--- recent setup ---")
        synchronized(setupLog) {
            if (setupLog.isEmpty()) appendLine("(none)")
            else setupLog.forEach { appendLine(it) }
        }
    }

    /** Connects to (or starts) the shell helper and the background display. Safe to call repeatedly. */
    suspend fun ensureShell(): Boolean = setupLock.withLock {
        withContext(Dispatchers.IO) {
            try {
                setUp()
                true
            } catch (e: ShellUnavailableException) {
                diag("fail unavailable: ${e.message}")
                fail(context.getString(R.string.phone_err_no_shell))
            } catch (e: ShellNotAuthorizedException) {
                diag("fail auth(wireless=${e.wireless}): ${e.message}")
                fail(context.getString(if (e.wireless) R.string.phone_err_wireless_auth else R.string.phone_err_not_authorized))
            } catch (e: HelperError) {
                diag("fail helper: ${e.message}")
                fail(context.getString(R.string.phone_err_helper, e.message.orEmpty()))
            } catch (e: Exception) {
                val detail = listOfNotNull(e.javaClass.simpleName, e.message?.trim()?.take(80)?.takeIf { it.isNotEmpty() }).joinToString(": ")
                diag("fail exception: $detail")
                Log.w(TAG, "phone setup failed", e)
                fail(context.getString(R.string.phone_err_start, detail))
            }
        }
    }

    /** Drops the helper (its virtual display and the apps on it close). [ensureShell] starts a new one. */
    fun close() {
        val h = helper
        helper = null
        screen = null
        lastSnapshots.clear()
        lastFrameHashes.clear()
        currentPackages.clear()
        resetCaches()
        ScreenReaderService.targetDisplay = -1
        screenKeeper.release()
        _state.update { it.copy(shellReady = false, message = context.getString(R.string.phone_closed)) }
        if (h != null) thread(name = "phone-close") {
            runCatching { h.call("quit", timeoutMs = 2_000) }
            h.close()
        }
    }

    private var idle: Job? = null

    /**
     * Puts the background display away once nothing has used it for [REST_AFTER_MS]: the helper
     * process stops and the apps on it close, so nothing keeps drawing or running for no one. The
     * next call starts it again and is told the apps were closed.
     */
    private fun restAfterIdle() {
        idle?.cancel()
        idle = scope.launch {
            delay(REST_AFTER_MS)
            val h = helper ?: return@launch
            // Someone is watching or operating the display through a hand-off link: that is use too.
            val watched = runCatching { withContext(Dispatchers.IO) { h.call("casting", timeoutMs = 3_000) } }.getOrNull()?.json?.optBoolean("casting") == true
            if (watched) {
                restAfterIdle()
                return@launch
            }
            Log.i(TAG, "background display unused for ${REST_AFTER_MS / 60_000} min; putting it away")
            close()
            restarted = true
            _state.update { it.copy(shellReady = true, resting = true, message = context.getString(R.string.phone_resting)) }
        }
    }

    private var leaving: Job? = null

    /** True while the background display is asleep because [leaveAfterUse] put it so. */
    @Volatile private var left = false

    /**
     * Once the agent has gone quiet for [LEAVE_AFTER_MS], the app on the background display stops
     * being in front, as when the owner leaves an app: it keeps its state but no longer runs as the
     * app on screen. The next call wakes the display and the app is back where it was.
     */
    private fun leaveAfterUse() {
        leaving?.cancel()
        leaving = scope.launch {
            delay(LEAVE_AFTER_MS)
            val h = helper ?: return@launch
            left = runCatching { h.call("sleep").json.optBoolean("slept") }
                .onFailure { Log.w(TAG, "could not put the background display to sleep: ${it.message}") }
                .getOrDefault(false)
        }
    }

    override fun specs(): Map<String, CommandSpec> = PhoneSpecs.all

    override fun guideMarkdown(): String = PhoneSpecs.guide

    override suspend fun invoke(name: String, params: JSONObject): CommandResult {
        // Listing apps and asking for status touch nothing on the display, so they work in any state
        // and must not keep the owner's screen lit.
        val passive = name == "phone_apps" || name == "phone_status"
        val isMain = try {
            name in DISPLAY_COMMANDS && parseDisplay(params)
        } catch (e: BadRequest) {
            return CommandResult.Error(e.message ?: "bad request", e.code)
        }
        if (!passive && !isMain) leaving?.cancel()
        return try {
            work(name, params, passive, isMain)
        } finally {
            if (!passive && !isMain) leaveAfterUse()
        }
    }

    private suspend fun work(name: String, params: JSONObject, passive: Boolean, isMain: Boolean): CommandResult = try {
        val isShell = name == "phone_shell"
        if (isShell && !shellAccess) {
            throw BadRequest(
                "Shell access is turned off on this phone. Ask the owner to turn it on in Miu Bridge (More → Shell access) if you need shell commands.",
                "shell_disabled",
            )
        }
        if (!passive) {
            if (!isMain && !isShell) screenKeeper.touch()
            restAfterIdle()
        }
        if (isMain) {
            if (screenKeeper.isLocked() || !deviceInteractive()) {
                val why = if (screenKeeper.isLocked()) "locked; ask the owner to unlock it first." else "off; ask the owner to wake it first."
                throw BadRequest("the phone's main screen is $why", "phone_locked")
            }
        } else if (!passive && !isShell && screenKeeper.blocksBackground()) {
            throw BadRequest("the phone is locked; on this Android version the background display cannot be used behind the lock screen. Ask the owner to unlock the phone, then retry.", "phone_locked")
        }
        val needSetup = if (isMain || isShell) helper == null else screen == null
        if (!passive && name in PhoneSpecs.all && needSetup && !ensureShell()) {
            throw BadRequest("the background display is not ready: ${state.value.message}", "display_not_ready")
        }
        // The background display sleeps when the phone does; wake it (and only it) before working on it.
        if (!passive && !isMain && !isShell && name in PhoneSpecs.all) helper?.let { h ->
            val locked = deviceLocked()
            val interactive = deviceInteractive()
            val now = SystemClock.elapsedRealtime()
            val needWake = left || screen == null ||
                name == "phone_launch" || name == "phone_open_url" || name == "phone_takeback" ||
                locked != lastWakeLocked || interactive != lastWakeInteractive ||
                now - lastWakeAt >= WAKE_FRESH_MS
            if (needWake) {
                CallTiming.measure("wake_ms") {
                    runCatching { h.call("wake", JSONObject().put("locked", locked)).json.optInt("display", -1) }.getOrNull()
                }?.let { id ->
                    lastWakeAt = SystemClock.elapsedRealtime()
                    lastWakeLocked = locked
                    lastWakeInteractive = interactive
                    val s = screen
                    // The helper makes the display anew when the phone locks or unlocks; the open apps move with it.
                    if (s != null && id > 0 && id != s.id) {
                        lastSnapshots.remove(s.id)
                        lastFrameHashes.remove(s.id)
                        currentPackages.remove(s.id)
                        screen = Screen(id, s.width, s.height, s.dpi)
                        ScreenReaderService.targetDisplay = id
                        protectedDisplay = -1
                        lastProtected = emptyList()
                        left = true
                    }
                }
            }
        }
        if (!passive && !isMain && !isShell && left) {
            left = false
            // The app comes back to the front a moment after the display wakes; reading before that sees nothing.
            val s = screen
            val svc = ScreenReaderService.current.value
            if (s != null && svc != null) withTimeoutOrNull(BACK_IN_FRONT_MS) {
                while (withContext(Dispatchers.IO) { svc.snapshot(s.id, s.width, s.height) }.refs.isEmpty()) delay(100)
            }
        }
        // Android drops our accessibility service when the app is updated; turn it back on.
        if (!passive && ScreenReaderService.current.value == null) {
            val h = helper
            val s = screen
            if (h != null && s != null) runCatching { setupLock.withLock { ensureAccessibility(h, s.id) } }
        }
        if (isMain) {
            ScreenReaderService.touchMainWatch()
            guardMainApp(allowLaunch = name == "phone_launch" || name == "phone_open_url")
        }
        if (!passive && name in PhoneSpecs.all) _state.update { it.copy(lastUsedAt = SystemClock.elapsedRealtime(), resting = false) }
        val target = when {
            passive -> null
            isMain -> mainScreen()
            name in DISPLAY_COMMANDS -> requireScreen()
            else -> screen
        }
        val prevFrameHash = target?.let { lastFrameHashes[it.id] }
        var result = if (name in PACED) paced(name, params, target ?: requireScreen()) { run(name, params, target) } else run(name, params, target)
        if (result is CommandResult.Ok && name in RETURNS_SCREEN && !passive && target != null) shielded(name, result, target)
        if (result is CommandResult.Ok && name in RETURNS_SCREEN && target != null) result = withPicture(name, result, params.optBoolean("screenshot"), target, prevFrameHash)
        if (!isMain && restarted && result is CommandResult.Ok && !passive) {
            restarted = false
            result.payload.put("restarted", true).put(
                "notice",
                "The background display was restarted a moment ago (it was put away after a while without use, or the app was updated). " +
                    "Apps that were open on it were closed by that, not by a crash. Launch what you need again.",
            )
        }
        result
    } catch (e: BadRequest) {
        CommandResult.Error(e.message ?: "bad request", e.code)
    } catch (e: HelperError) {
        val m = e.message ?: "phone helper failed"
        if (m.startsWith(OWNER_BUSY)) CommandResult.Error(m.removePrefix(OWNER_BUSY).trim(), "owner_busy")
        else CommandResult.Error(m, "helper_failed")
    } catch (e: IOException) {
        CommandResult.Error("phone helper unavailable: ${state.value.message.ifBlank { e.javaClass.simpleName }}", "display_not_ready")
    } finally {
        pendingProtected?.job?.cancel()
        pendingProtected = null
    }

    /** Refuses to read or operate display 0 when the app in front is blocked by [appPolicy]. */
    private suspend fun guardMainApp(allowLaunch: Boolean = false) {
        if (allowLaunch) return
        val svc = ScreenReaderService.current.value
        val top = svc?.topPackage(0) ?: run {
            runCatching { withHelper { it.call("top_package", JSONObject().put("display", 0), timeoutMs = 4_000) } }
                .getOrNull()?.json?.optString("package")?.takeIf { it.isNotEmpty() && it != "null" }
        }
        if (!appPolicy.allows(top)) {
            setLastSnapshot(0, null)
            throw BadRequest(appPolicy.refusal(top), "blocked_app")
        }
    }

    /**
     * Starts an asynchronous `protected` query if the cached result is stale for the current display
     * and window version, so `dumpsys window windows` (~150–250 ms) overlaps with `svc.snapshot()`.
     */
    private fun prefetchProtected(displayId: Int, svc: ScreenReaderService, force: Boolean = false) {
        val h = helper ?: return
        val ver = svc.windowVersion(displayId)
        val now = SystemClock.elapsedRealtime()
        val stale = force ||
            displayId != protectedDisplay ||
            ver != protectedWindowVer ||
            lastProtected.isNotEmpty() ||
            now - protectedCheckedAt >= PROTECTED_TTL_MS
        if (!stale) return
        val existing = pendingProtected
        if (existing != null && existing.displayId == displayId && existing.windowVer == ver) return
        existing?.job?.cancel()
        pendingProtected = PendingProtected(
            displayId = displayId,
            windowVer = ver,
            job = scope.async(Dispatchers.IO) {
                runCatching { h.call("protected", JSONObject().put("display", displayId), timeoutMs = 6_000) }.getOrNull()
                    ?.json?.optJSONArray("windows")?.let { arr -> List(arr.length()) { arr.getString(it) } }
            },
        )
    }

    /**
     * Says so in a result when a window in front is protected from capture (FLAG_SECURE): on the
     * background display it is black in screenshots and in the hand-off video (see SecureWindows).
     * Reuses the last check while the display, package, and window set have not changed, and consumes
     * any in-flight check started alongside `snapshot()` so same-page and window-transition checks add
     * little or no serial latency.
     */
    private suspend fun shielded(name: String, result: CommandResult.Ok, s: Screen) {
        val svc = ScreenReaderService.current.value
        val pkg = result.payload.optString("package").takeIf { it.isNotEmpty() && it != "null" }
        val ver = svc?.windowVersion(s.id) ?: -1L
        val now = SystemClock.elapsedRealtime()
        val pending = pendingProtected.also { pendingProtected = null }
        val mustCheck = svc == null ||
            name == "phone_launch" || name == "phone_open_url" ||
            s.id != protectedDisplay ||
            pkg != protectedPkg ||
            ver != protectedWindowVer ||
            lastProtected.isNotEmpty() ||
            lastSnapshotOf(s.id)?.unreadable == true ||
            now - protectedCheckedAt >= PROTECTED_TTL_MS
        val names = if (!mustCheck) {
            pending?.job?.cancel()
            lastProtected
        } else if (pending != null && pending.displayId == s.id && pending.windowVer == ver) {
            val found = CallTiming.measure("protected_ms") { pending.job.await() } ?: return
            protectedDisplay = s.id
            protectedPkg = pkg
            protectedWindowVer = ver
            protectedCheckedAt = SystemClock.elapsedRealtime()
            lastProtected = found
            found
        } else {
            pending?.job?.cancel()
            val h = helper ?: return
            val windows = CallTiming.measure("protected_ms") {
                runCatching { withContext(Dispatchers.IO) { h.call("protected", JSONObject().put("display", s.id), timeoutMs = 6_000) } }.getOrNull()
            }?.json?.optJSONArray("windows") ?: return
            val found = (0 until windows.length()).map { windows.getString(it) }
            protectedDisplay = s.id
            protectedPkg = pkg
            protectedWindowVer = ver
            protectedCheckedAt = SystemClock.elapsedRealtime()
            lastProtected = found
            found
        }
        if (names.isEmpty()) return
        val text = if (s.id == 0) {
            "Protected from capture (FLAG_SECURE): ${names.joinToString()}. Screenshots of it are black; its elements may still read here."
        } else {
            "Protected from capture (FLAG_SECURE): ${names.joinToString()}. On the background display it is black " +
                "in screenshots and in the video of a hand-off link, and taps and keys sent to it do not reach it; its " +
                "elements still read here. Only the phone's own screen shows and operates it (phone_handoff)."
        }
        result.payload.put("protected", JSONArray(names))
        result.payload.put("notice", result.payload.optString("notice").let { if (it.isEmpty()) text else "$it\n$text" })
    }

    private fun resetCaches() {
        lastWakeAt = 0L
        lastWakeLocked = null
        lastWakeInteractive = null
        protectedDisplay = -1
        protectedPkg = null
        protectedWindowVer = -1L
        protectedCheckedAt = 0L
        lastProtected = emptyList()
        lastFrameHashes.clear()
        pendingProtected?.job?.cancel()
        pendingProtected = null
    }

    private class CapturedShot(
        val imageWidth: Int,
        val imageHeight: Int,
        val scale: Double,
        val black: Boolean,
        val frameHash: String,
        val jpeg: ByteArray?,
    )

    private suspend fun captureShot(s: Screen): CapturedShot {
        val reply = withHelper {
            it.call("screenshot", JSONObject().put("maxWidth", 720).put("quality", 70).put("display", s.id))
        }
        val w = reply.json.getInt("width")
        return CapturedShot(
            imageWidth = w,
            imageHeight = reply.json.getInt("height"),
            scale = s.width.toDouble() / w,
            black = reply.json.optBoolean("black", false),
            frameHash = reply.json.optString("frame_hash", ""),
            jpeg = reply.bytes,
        )
    }

    /**
     * Adds a picture of the screen to a result that carries its element tree: when the caller asked
     * for one, and always when the app in front exposes no tree, since the picture is then the only
     * way to see it. Saves the second round trip a separate phone_screenshot would cost.
     */
    private suspend fun withPicture(
        name: String,
        result: CommandResult.Ok,
        asked: Boolean,
        s: Screen,
        prevFrameHash: String?,
    ): CommandResult.Ok {
        val snap = lastSnapshotOf(s.id)
        val noTree = snap != null && (snap.unreadable || (snap.refs.isEmpty() && snap.packageName != null))
        if (!asked && !noTree) return result
        val shot = runCatching { captureShot(s) }.getOrNull() ?: return result
        if (shot.frameHash.isNotEmpty()) lastFrameHashes[s.id] = shot.frameHash
        result.payload
            .put("image_width", shot.imageWidth)
            .put("image_height", shot.imageHeight)
            .put("scale", shot.scale)
        if (shot.black) {
            result.payload.put("black", true)
            if (!result.payload.has("protected")) appendNotice(result.payload, BLACK_FRAME_NOTICE)
        }
        if (name in VERIFIED_ACTIONS && !result.payload.has("changed") && prevFrameHash != null && shot.frameHash.isNotEmpty()) {
            val changed = prevFrameHash != shot.frameHash
            result.payload.put("changed", changed)
            val pkg = result.payload.optString("package").takeIf { it.isNotEmpty() && it != "null" }
            evaluateActionNotice(changed, s.id, screenKeeper.isLocked(), pkg)?.let { appendNotice(result.payload, it) }
        }
        return CommandResult.Ok(result.payload, listOfNotNull(shot.jpeg))
    }

    /** What state the phone is in, read without touching the display. */
    private suspend fun status(): JSONObject {
        val s = screen
        val svc = ScreenReaderService.current.value
        val locked = screenKeeper.isLocked()
        // Asked of a helper that is already running, never one started for this: status touches nothing.
        val handedOff = helper?.let { h ->
            runCatching { withContext(Dispatchers.IO) { h.call("handed_off", timeoutMs = 2_000) } }.getOrNull()
                ?.json?.optString("package")?.takeIf { it.isNotEmpty() && it != "null" }
        }
        val main = mainScreen()
        val interactive = deviceInteractive()
        val mainPkg = if (locked || !interactive) null else svc?.topPackage(0)
        val mainObj = JSONObject()
            .put("id", main.id)
            .put("width", main.width)
            .put("height", main.height)
            .put("dpi", main.dpi)
            .put("interactive", interactive)
            .put("package", mainPkg ?: JSONObject.NULL)
        if (mainPkg != null && !appPolicy.allows(mainPkg)) mainObj.put("blocked", true)
        val out = JSONObject()
            .put("version", context.packageManager.getPackageInfo(context.packageName, 0).versionName)
            // Which phone this is: an agent may know more than one.
            .put("device", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
            .put("locked", locked)
            .put("blocks_background", screenKeeper.blocksBackground())
            // Put away after a while without use still counts as ready: the next call brings it back.
            .put("ready", (s != null && helper != null) || state.value.resting)
            .put("resting", state.value.resting)
            .put("reader", svc != null)
            .put("restarted", restarted)
            .put("handed_off", handedOff ?: JSONObject.NULL)
            .put("shell", shellAccess)
            .put("main_display", mainObj)
        if (s != null) {
            out.put("display", JSONObject().put("id", s.id).put("width", s.width).put("height", s.height).put("dpi", s.dpi))
            // While the app is out of the foreground the display shows no window; it is still the app that comes back.
            out.put("package", svc?.topPackage(s.id) ?: backgroundSnapshot()?.packageName?.takeIf { left } ?: JSONObject.NULL)
        } else out.put("message", state.value.message)
        return out
    }

    private suspend fun run(name: String, params: JSONObject, target: Screen?): CommandResult = when (name) {
        "phone_apps" -> CommandResult.Ok(JSONObject().put("apps", apps(params.optString("query"))))
        "phone_status" -> CommandResult.Ok(status())
        "phone_launch" -> launch(target ?: requireScreen(), params.str("package"))
        "phone_snapshot" -> CommandResult.Ok(snapshot(target ?: requireScreen(), null))
        "phone_screenshot" -> screenshot(target ?: requireScreen())
        "phone_tap" -> {
            val s = target ?: requireScreen()
            point(s, params).let { (x, y) -> act(s, "tapped $x,$y") { it.call("tap", xy(x, y, s.id)) } }
        }
        "phone_long_press" -> {
            val s = target ?: requireScreen()
            point(s, params).let { (x, y) ->
                act(s, "long-pressed $x,$y") { it.call("long_press", xy(x, y, s.id).put("ms", 800)) }
            }
        }
        "phone_swipe" -> swipe(target ?: requireScreen(), params)
        "phone_type" -> type(target ?: requireScreen(), params.str("text", allowEmpty = true), params.optString("ref").ifBlank { null })
        "phone_key" -> key(target ?: requireScreen(), params.str("key"))
        "phone_open_url" -> openUrl(target ?: requireScreen(), params.str("url"))
        "phone_record" -> record(params, video = true)
        "phone_listen" -> record(params, video = false)
        "phone_handoff" -> handoff()
        "phone_takeback" -> takeback()
        "phone_wait" -> waitFor(target ?: requireScreen(), params)
        "phone_shell" -> runShell(params)
        else -> CommandResult.Error("unknown command $name", "unknown_tool")
    }

    /** Whether the owner has explicitly opted in to `phone_shell` in Miu Bridge's settings menu (off by default). */
    var shellAccess: Boolean
        get() = prefs.getBoolean("shell_access", false)
        set(value) { prefs.edit().putBoolean("shell_access", value).apply() }

    private suspend fun runShell(params: JSONObject): CommandResult {
        if (!shellAccess) {
            return CommandResult.Error(
                "Shell access is turned off on this phone. Ask the owner to turn it on in Miu Bridge (More → Shell access) if you need shell commands.",
                "shell_disabled",
            )
        }
        val command = params.str("command").trim()
        if (command.isEmpty()) throw BadRequest("command is required")
        val timeoutS = params.optInt("timeout_s", 30).coerceIn(1, 120)
        val timeoutMs = timeoutS * 1000L
        val reply = withHelper {
            it.call(
                "exec",
                JSONObject().put("argv", JSONArray(listOf("sh", "-c", command))).put("timeoutMs", timeoutMs),
                timeoutMs + 5_000L,
            )
        }
        val raw = reply.json.optString("out", "")
        val truncated = raw.length > MAX_SHELL_OUTPUT
        val out = if (truncated) raw.take(MAX_SHELL_OUTPUT) else raw
        val payload = JSONObject()
            .put("exit_code", reply.json.optInt("code", 0))
            .put("output", out)
        if (truncated) payload.put("truncated", true)
        return CommandResult.Ok(payload)
    }

    // --- pacing ---

    /** The owner's choice: "auto" paces by app and screen, "fast" never waits. */
    var pace: String
        get() = prefs.getString("pace", "auto").orEmpty()
        set(value) { prefs.edit().putString("pace", value).apply() }

    /** Called when an app shows a rate-limit or verification screen: (package, the phrase seen). */
    var onFriction: ((String, String) -> Unit)? = null

    private val pacing = Pacing()
    private val slowUntil = HashMap<String, Long>()
    @Volatile private var restarted = false
    private val currentPackages = ConcurrentHashMap<Int, String>()

    /**
     * No app is named: the phone's own apps and apps without internet access have no account to
     * protect; an app that recently showed a rate-limit or verification screen stays slow for
     * [SLOW_COOLDOWN_MS]; the rest get a human tempo.
     */
    private fun tempoFor(pkg: String?): Pacing.Tempo {
        if (pace == "fast") return Pacing.Tempo.FAST
        if (pkg == null) return Pacing.Tempo.HUMAN
        val until = slowUntil[pkg]
        if (until != null) {
            if (SystemClock.elapsedRealtime() < until) return Pacing.Tempo.SLOW
            slowUntil.remove(pkg)
        }
        val pm = context.packageManager
        val info = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return Pacing.Tempo.HUMAN
        val online = pm.checkPermission(android.Manifest.permission.INTERNET, pkg) == PackageManager.PERMISSION_GRANTED
        val system = info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
        return if (system || !online) Pacing.Tempo.FAST else Pacing.Tempo.HUMAN
    }

    /** Holds [action] back to a human tempo, limits long runs of screens, and watches for friction. */
    private suspend fun paced(name: String, params: JSONObject, s: Screen, action: suspend () -> CommandResult): CommandResult {
        val target = if (name == "phone_launch") params.optString("package").ifBlank { null } else currentPackages[s.id]
        val tempo = tempoFor(target)
        if (name in CHANGES_SCREEN) pacing.limitFor(target, tempo, SystemClock.elapsedRealtime())?.let { ms ->
            return CommandResult.Error(
                "You have gone through many screens of this app in a row. To keep the owner's account safe, stop here: " +
                    "answer with what you have read, or ask the owner whether to continue. Moving to another screen in this " +
                    "app is possible again in about ${(ms / 60_000) + 1} min; scrolling and typing still work.",
                "paced",
            )
        }
        delay(pacing.waitBefore(SystemClock.elapsedRealtime()))

        val before = lastSnapshotOf(s.id)?.text
        val result = action()
        if (result !is CommandResult.Ok) return result
        val pkg = result.payload.optString("package").takeIf { it.isNotEmpty() && it != "null" } ?: target
        if (pkg != null) currentPackages[s.id] = pkg else currentPackages.remove(s.id)
        val after = result.payload.optString("snapshot")
        val readable = after.lines().size > 3
        // Without a readable tree (some apps hide it) go by the kind of action.
        val (newScreen, newChars) = when {
            name == "phone_swipe" || name == "phone_type" -> false to 0
            readable -> Pacing.change(before, after)
            else -> (name in CHANGES_SCREEN) to 0
        }
        pacing.noteAction(pkg, tempoFor(pkg), newScreen, newChars, SystemClock.elapsedRealtime())

        val phrase = if (pkg != null && pace != "fast") Pacing.friction(after) else null
        if (phrase != null && pkg != null) {
            val nowMs = SystemClock.elapsedRealtime()
            val alreadySlow = (slowUntil[pkg] ?: 0L) > nowMs
            slowUntil[pkg] = nowMs + SLOW_COOLDOWN_MS
            if (!alreadySlow) runCatching { onFriction?.invoke(pkg, phrase) }
            val nextStep = if (s.id == 0) {
                "ask the owner to clear it on their screen, and tell them what happened."
            } else {
                "call phone_handoff so the owner can clear it, and tell them what happened."
            }
            result.payload.put(
                "warning",
                "This app is showing a rate-limit or verification screen (\"$phrase\"). Stop acting in it and do not retry: " +
                    "$nextStep From now on the phone paces this app more slowly.",
            )
        }
        return result
    }

    // --- commands ---

    /** Apps an agent could open: (label, package) of every launchable app but this one, by label. */
    fun launchableApps(): List<Pair<String, String>> {
        val pm = context.packageManager
        return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo }
            .filter { it.packageName != context.packageName }
            .distinctBy { it.packageName }
            .map { it.loadLabel(pm).toString() to it.packageName }
            .sortedBy { it.first }
    }

    private fun apps(query: String = ""): JSONArray {
        val out = JSONArray()
        launchableApps()
            .filter { (label, pkg) -> query.isBlank() || label.contains(query, ignoreCase = true) || pkg.contains(query, ignoreCase = true) }
            .forEach { (label, pkg) ->
                val app = JSONObject().put("label", label).put("package", pkg)
                if (!appPolicy.allows(pkg)) app.put("blocked", true)
                out.put(app)
            }
        return out
    }

    private suspend fun launch(s: Screen, pkg: String): CommandResult {
        if (!appPolicy.allows(pkg)) return blocked(pkg)
        val component = context.packageManager.getLaunchIntentForPackage(pkg)?.component
            ?: return CommandResult.Error("$pkg is not installed or has no launcher activity", "not_installed")
        return startOnScreen(s, pkg, listOf("-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER, "-n", component.flattenToString()), "launched $pkg")
    }

    private suspend fun openUrl(s: Screen, url: String): CommandResult {
        val uri = Uri.parse(url)
        if (uri.scheme.isNullOrBlank()) throw BadRequest("url needs a scheme, e.g. https://")
        val target = context.packageManager.resolveActivity(Intent(Intent.ACTION_VIEW, uri), PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName?.takeIf { it != "android" }
        if (!appPolicy.allows(target)) return blocked(target)
        return startOnScreen(s, target, listOf("-a", Intent.ACTION_VIEW, "-d", url), "opened url")
    }

    private suspend fun startOnScreen(s: Screen, pkg: String?, intent: List<String>, done: String): CommandResult {
        val before = lastSnapshotOf(s.id)
        val noisy = ScreenReaderService.current.value?.isNoisy(s.id) == true
        val reply = withHelper { h ->
            h.call("launch", JSONObject().put("package", pkg ?: "").put("intent", JSONArray(intent)).put("display", s.id), 20_000)
        }
        if (s.id > 0 && reply.json.optBoolean("onMainDisplay")) {
            return CommandResult.Error("the app opened on the owner's main screen instead of the background display (it reuses its existing task); ask the owner to close it there first", "on_main_display")
        }
        return CommandResult.Ok(awaitFirstScreen(s, done, settled(s, before, noisy, forceProtected = true), target = pkg, previousPkg = before?.packageName))
    }

    /**
     * After a launch the window can be up before the app has drawn anything, or the previous app's
     * window can still be on the display for a moment, so the first snapshot would be empty or stale.
     * Waits until the screen has moved off [previousPkg] (or reached [target]) and has elements, or it
     * is clear that this app shows none (its tree is hidden), for at most [timeoutMs].
     */
    private suspend fun awaitFirstScreen(
        s: Screen,
        done: String,
        first: UiSnapshot?,
        target: String? = null,
        previousPkg: String? = null,
        timeoutMs: Long = 5_000,
    ): JSONObject {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var result = snapshot(s, done, first)
        var treelessSince = 0L
        while (SystemClock.elapsedRealtime() < deadline) {
            val snap = lastSnapshotOf(s.id) ?: break // no accessibility service: nothing to wait on
            val stillOldApp = !target.isNullOrBlank() && snap.packageName != target &&
                (previousPkg == null || snap.packageName == previousPkg)
            if (!stillOldApp && snap.refs.size >= 2) break
            val now = SystemClock.elapsedRealtime()
            // A window that stays without elements for a while is a tree-less app, not a slow one.
            if (!stillOldApp && snap.packageName != null) {
                if (treelessSince == 0L) treelessSince = now else if (now - treelessSince > 1_500) break
            } else treelessSince = 0L
            delay(250)
            result = snapshot(s, done)
        }
        return result
    }

    private suspend fun screenshot(s: Screen): CommandResult {
        val shot = captureShot(s)
        if (shot.frameHash.isNotEmpty()) lastFrameHashes[s.id] = shot.frameHash
        val payload = JSONObject()
            .put("display", s.id)
            .put("width", s.width).put("height", s.height)
            .put("image_width", shot.imageWidth).put("image_height", shot.imageHeight)
            .put("scale", shot.scale)
        if (shot.black) {
            payload.put("black", true)
            appendNotice(payload, BLACK_FRAME_NOTICE)
        }
        return CommandResult.Ok(payload, listOfNotNull(shot.jpeg))
    }

    private suspend fun swipe(s: Screen, p: JSONObject): CommandResult {
        val ms = p.optInt("duration_ms", 300).coerceIn(50, 5_000)
        val dir = p.optString("direction").lowercase()
        val (from, to) = if (dir.isNotEmpty()) {
            val cx = s.width / 2
            val cy = s.height / 2
            val dy = s.height * 3 / 10
            val dx = s.width * 3 / 10
            when (dir) {
                "up" -> (cx to cy + dy) to (cx to cy - dy)
                "down" -> (cx to cy - dy) to (cx to cy + dy)
                "left" -> (cx + dx to cy) to (cx - dx to cy)
                "right" -> (cx - dx to cy) to (cx + dx to cy)
                else -> throw BadRequest("direction must be up, down, left or right")
            }
        } else {
            if (!listOf("x1", "y1", "x2", "y2").all(p::has)) throw BadRequest("give direction, or x1, y1, x2, y2")
            checked(s, p.getInt("x1"), p.getInt("y1")) to checked(s, p.getInt("x2"), p.getInt("y2"))
        }
        val args = JSONObject().put("x1", from.first).put("y1", from.second).put("x2", to.first).put("y2", to.second).put("ms", ms).put("display", s.id)
        return act(s, "swiped ${dir.ifEmpty { "${from.first},${from.second} → ${to.first},${to.second}" }}") {
            it.call("swipe", args, ms + 10_000L)
        }
    }

    private fun deviceLocked(): Boolean = context.getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked

    private fun deviceInteractive(): Boolean = context.getSystemService(android.os.PowerManager::class.java).isInteractive

    /** A recording of the background display, with the apps' sound (see the helper's Recorder). */
    private suspend fun record(params: JSONObject, video: Boolean): CommandResult {
        val most = if (video) 60 else 120
        val seconds = params.optInt("seconds", 0)
        if (seconds !in 1..most) throw BadRequest("seconds must be 1 to $most")
        val reply = withHelper { it.call("record", JSONObject().put("seconds", seconds).put("video", video), seconds * 1000L + 30_000) }
        val mime = reply.json.optString("mime", if (video) "video/mp4" else "audio/mp4")
        val payload = JSONObject().put("recorded_seconds", seconds).put("mime", mime).put("bytes", reply.bytes?.size ?: 0)
            .put("sound", reply.json.optBoolean("sound"))
        if (video && !reply.json.optBoolean("sound")) payload.put("notice", "No sound in this recording: no app on the background display could be heard.")
        return CommandResult.Ok(payload, media = listOfNotNull(reply.bytes?.let { dev.miubridge.core.Media(it, mime) }))
    }

    private suspend fun type(s: Screen, text: String, ref: String?): CommandResult {
        // On the background display, typing goes through accessibility, not the helper: ask whether the owner holds it.
        if (s.id > 0) withHelper { it.call("agent_input") }
        val before = lastSnapshotOf(s.id)
        val svc = ScreenReaderService.current.value
        val node = if (ref != null) {
            if (svc == null) throw BadRequest("the accessibility service is not connected yet; try again shortly", "reader_unavailable")
            locate(s, ref).node ?: throw BadRequest("$ref has no node")
        } else {
            svc?.focusedInput(s.id)
        }
        if (node == null) {
            // Some apps (WeChat) hide their fields from accessibility. Unlocked, paste into whatever has focus.
            // Locked, Android gives no app the clipboard, but the display then takes the keyboard (see
            // VirtualScreen.flagCandidates), so the text is written as a keyboard would write it.
            if (!deviceLocked()) {
                val res = act(s, "pasted ${text.length} characters into the focused field; check with phone_screenshot") {
                    it.call("paste", JSONObject().put("text", text).put("display", s.id))
                }
                if (res is CommandResult.Ok) res.payload.put("verified", false)
                return res
            }
            // A screen that shows no element tree (a map, a canvas, a web view) names no app; then the app
            // the keyboard is attached to is taken, unless it is the system's (the lock screen's PIN field
            // is) or one agents are kept out of: while locked, the main display shows only the lock screen.
            val pkg = svc?.topPackage(s.id) ?: lastSnapshotOf(s.id)?.packageName
                ?: svc?.editorPackage()?.takeIf { it !in SYSTEM_EDITORS && it != context.packageName && appPolicy.allows(it) }
            if (pkg != null && svc != null && withContext(Dispatchers.IO) { svc.typeAsKeyboard(pkg, text) }) {
                settle(s)
                val payload = snapshot(s, "typed ${text.length} characters into the focused field; check with phone_screenshot")
                payload.put("verified", false)
                val after = lastSnapshotOf(s.id)
                val treeChanged = compareTrees(before, after)
                if (treeChanged != null) {
                    payload.put("changed", treeChanged)
                    evaluateActionNotice(treeChanged, s.id, screenKeeper.isLocked(), after?.packageName)?.let { appendNotice(payload, it) }
                }
                return CommandResult.Ok(payload)
            }
            // Say what was found, not a guess at the cause: a field may well have focus.
            val editor = svc?.editorPackage()
            val why = when {
                svc == null -> "the accessibility service is not connected"
                pkg == null -> "the phone is locked and this screen shows no element tree, so no app could be named to type into; the keyboard is attached to ${editor ?: "no app"}${if (editor != null) " (not one typing is allowed into)" else ""}"
                else -> "the phone is locked and typing as a keyboard into $pkg did not take; the keyboard is attached to ${editor ?: "no app"}"
            }
            throw BadRequest("could not type: $why. Check with phone_screenshot; if no field has focus, tap it and send the text again", "not_actionable")
        }
        val outcome = withContext(Dispatchers.IO) { ScreenReaderService.setText(node, text) }
        if (!outcome.ok) throw BadRequest("could not set text (the element is not an editable field, or the app refused)")
        settle(s)
        val afterText = if (!outcome.isPassword && outcome.target != null) {
            withContext(Dispatchers.IO) { ScreenReaderService.readFieldText(outcome.target) }
        } else null
        val payload = snapshot(s, "typed ${text.length} characters")
        val after = lastSnapshotOf(s.id)
        val effect = evaluateTypeEffect(
            requested = text,
            beforeText = outcome.beforeText,
            afterText = afterText,
            isPassword = outcome.isPassword,
            beforeTree = before?.text,
            beforeUnreadable = !hasTree(before),
            afterTree = after?.text,
            afterUnreadable = !hasTree(after),
        )
        effect.verified?.let { payload.put("verified", it) }
        effect.changed?.let { payload.put("changed", it) }
        effect.notice?.let { appendNotice(payload, it) }
        return CommandResult.Ok(payload)
    }

    private suspend fun key(s: Screen, key: String): CommandResult = when (key.lowercase()) {
        "back" -> act(s, "pressed back") { it.call("key", JSONObject().put("code", KeyEvent.KEYCODE_BACK).put("display", s.id)) }
        "enter" -> act(s, "pressed enter") { it.call("key", JSONObject().put("code", KeyEvent.KEYCODE_ENTER).put("display", s.id)) }
        "home" -> if (s.id == 0) {
            act(s, "pressed home") { it.call("key", JSONObject().put("code", KeyEvent.KEYCODE_HOME).put("display", 0)) }
        } else {
            act(s, "closed the apps on the background display") { it.call("clear") }
        }
        else -> throw BadRequest("key must be back, enter or home")
    }

    private suspend fun handoff(): CommandResult {
        val s = screen
        val reply = withHelper { it.call("handoff") }
        val pkg = reply.json.optString("package")
        _state.update { it.copy(message = context.getString(R.string.phone_handed_off, pkg.ifBlank { context.getString(R.string.phone_the_app) })) }
        if (s != null) setLastSnapshot(s.id, null)
        return CommandResult.Ok(
            JSONObject().put("moved", pkg).put("note", "The app is now on the owner's main screen; tell the owner what needs their attention. When they say they are done, phone_takeback brings it back as they left it."),
        )
    }

    /** Brings the app given to the owner by [handoff] back to the background display, in the state the owner left it. */
    private suspend fun takeback(): CommandResult {
        val s = requireScreen()
        val before = lastSnapshotOf(s.id)
        val reply = try {
            withHelper { it.call("takeback") }
        } catch (e: HelperError) {
            return CommandResult.Error("Nothing to take back: no app handed off by phone_handoff is on the owner's screen. Launch the app instead.", "not_found")
        }
        val pkg = reply.json.optString("package")
        // The owner may have ended up in an app they keep agents out of: give it straight back.
        if (!appPolicy.allows(pkg)) {
            withHelper { it.call("return_task", JSONObject().put("task", reply.json.getInt("task"))) }
            return blocked(pkg)
        }
        return CommandResult.Ok(snapshot(s, "took $pkg back from the owner's screen, as they left it", settled(s, before)))
    }

    private fun blocked(pkg: String?) = CommandResult.Error(appPolicy.refusal(pkg), "blocked_app")

    // --- shared steps ---

    /** Runs a helper action, waits for the display to settle, and returns the new snapshot. */
    private suspend fun act(s: Screen, done: String, action: (HelperClient) -> Unit): CommandResult {
        val before = lastSnapshotOf(s.id)
        val noisy = ScreenReaderService.current.value?.isNoisy(s.id) == true
        CallTiming.measure("action_ms") { withHelper(action) }
        val after = CallTiming.measure("settle_ms") { settled(s, before, noisy) }
        val payload = CallTiming.measure("read_ms") { snapshot(s, done, after) }
        val treeChanged = compareTrees(before, after)
        if (treeChanged != null) {
            payload.put("changed", treeChanged)
            evaluateActionNotice(treeChanged, s.id, screenKeeper.isLocked(), after?.packageName)?.let { appendNotice(payload, it) }
        }
        return CommandResult.Ok(payload)
    }

    /**
     * The screen once an action has taken effect, read once and within one time limit. First the
     * display goes quiet ([settle]). Then two things can mean the result is not on the screen yet:
     * nothing at all has changed (the app accepted the action but still shows the old screen, as a
     * browser does before it starts drawing the next page), which gets a moment longer; or a
     * progress indicator that was not there before is showing, which is waited out. Null when the
     * element tree cannot be read.
     */
    private suspend fun settled(s: Screen, before: UiSnapshot?, noisy: Boolean = false, forceProtected: Boolean = false): UiSnapshot? {
        settle(s, noisy)
        val svc = ScreenReaderService.current.value ?: return null
        val start = SystemClock.elapsedRealtime()
        while (true) {
            prefetchProtected(s.id, svc, force = forceProtected)
            val snap = withContext(Dispatchers.IO) { svc.snapshot(s.id, s.width, s.height) }
            val waited = SystemClock.elapsedRealtime() - start
            val loading = snap.busy && before?.busy != true && waited < LOADING_WAIT_MS
            val unchanged = before != null && snap.text == before.text && waited < UNCHANGED_WAIT_MS
            // An Activity transition briefly leaves the display with no elements before the new
            // window inflates its views; wait the same window before accepting a tree-less screen.
            val blankTransition = before != null && before.refs.isNotEmpty() && snap.refs.isEmpty() && waited < UNCHANGED_WAIT_MS
            if (!loading && !unchanged && !blankTransition) return snap.also { stillLoading = it.busy && before?.busy != true }
            delay(250)
        }
    }

    /** Set by [settled]: the screen it returned was still showing a progress indicator when time ran out. */
    @Volatile private var stillLoading = false

    private suspend fun snapshot(s: Screen, done: String?, taken: UiSnapshot? = null): JSONObject {
        val json = JSONObject().put("display", s.id)
        if (done != null) json.put("done", done)
        val svc = ScreenReaderService.current.value
        if (svc == null) {
            setLastSnapshot(s.id, null)
            return json.put("snapshot", "(accessibility service not connected; use phone_screenshot)")
        }
        val snap = taken ?: run {
            prefetchProtected(s.id, svc)
            withContext(Dispatchers.IO) { svc.snapshot(s.id, s.width, s.height) }
        }
        if (s.id == 0 && !appPolicy.allows(snap.packageName)) {
            setLastSnapshot(0, null)
            throw BadRequest(appPolicy.refusal(snap.packageName), "blocked_app")
        }
        if (taken != null && stillLoading) json.put("loading", true)
        setLastSnapshot(s.id, snap)
        return json.put("package", snap.packageName ?: JSONObject.NULL).put("snapshot", snap.text)
    }

    /**
     * Waits for the action to show up on [s] (first event within 800 ms), then for
     * 250 ms without events, and through window transitions that briefly leave it with no window;
     * never longer than ~1.5 s (or ~450 ms when [noisy] is true, i.e. the screen was already
     * streaming continuous video/animation events before the action).
     */
    private suspend fun settle(s: Screen, noisy: Boolean = false) {
        val svc = ScreenReaderService.current.value ?: return delay(800)
        val display = s.id
        val hadWindows = svc.hasWindows(display)
        val start = SystemClock.uptimeMillis()
        val cap = if (noisy) NOISY_SETTLE_MS else 1_500L
        delay(100)
        while (true) {
            val now = SystemClock.uptimeMillis()
            val last = svc.lastEventAt(display)
            val changed = last >= start
            val hasWin = !hadWindows || svc.hasWindows(display)
            if (now - start >= 1_500L) return
            if (now - start >= cap && hasWin) return
            val quiet = (changed && now - last >= 250) || (!changed && now - start >= 800)
            if (quiet && hasWin) return
            delay(50)
        }
    }

    private suspend fun point(s: Screen, p: JSONObject): Pair<Int, Int> {
        val target = p.optString("ref")
        if (target.isNotBlank()) return CallTiming.measure("locate_ms") { locate(s, target) }.let { l ->
            // Land a few pixels off the centre, never on the same dot twice.
            if (pace == "fast") l.x to l.y
            else (l.x + (-3..3).random()).coerceIn(0, s.width - 1) to (l.y + (-3..3).random()).coerceIn(0, s.height - 1)
        }
        if (!p.has("x") || !p.has("y")) throw BadRequest("give ref (a ref or a selector), or x and y")
        return checked(s, p.getInt("x"), p.getInt("y"))
    }

    private class Located(val x: Int, val y: Int, val node: AccessibilityNodeInfo?)

    /**
     * Where the element named by [target] is right now. A ref is an element, not a spot: its live
     * node is asked for its current position, and if the app has replaced that node it is found again
     * by role, name and id. A selector is matched against a fresh snapshot, waiting up to [timeoutMs]
     * for it to appear; it must name exactly one element. Either way the position must hold still
     * before it is used, so a page that is still loading does not shift the tap onto something else.
     */
    private suspend fun locate(s: Screen, target: String, timeoutMs: Long = 3_000): Located {
        val svc = ScreenReaderService.current.value
            ?: throw BadRequest("the accessibility service is not connected, so elements cannot be found; use x and y from phone_screenshot", "reader_unavailable")
        // A look at the screen for finding the element only. It must not replace lastSnapshot: the agent
        // has not seen it, and its refs are numbered afresh, so the agent's next ref would name another element.
        suspend fun fresh() = withContext(Dispatchers.IO) { svc.snapshot(s.id, s.width, s.height) }
        fun describe(key: String, r: UiRef) = "[$key] ${r.role}" + (r.name?.let { " \"$it\"" } ?: "") + (r.id?.let { " #$it" } ?: "")

        val key = Selector.refKey(target)
        val entry: UiRef = if (key != null) {
            val before = lastSnapshotOf(s.id) ?: throw BadRequest("unknown ref $target; refs come from the latest snapshot, call phone_snapshot", "not_found")
            val known = before.refs[key] ?: throw BadRequest("unknown ref $target; refs come from the latest snapshot, call phone_snapshot", "not_found")
            val wasOneOf = before.refs.values.count { it.sameElementAs(known) }
            // Fast path: refresh the live node directly (~2 ms) instead of re-reading the whole screen.
            val fast = withContext(Dispatchers.IO) { svc.verifyRef(s.id, s.width, s.height, known, unique = wasOneOf == 1) }
            if (fast != null) fast
            else {
                val now = fresh()
                // The same live node is not enough: lists reuse a row's node for another item as they scroll.
                // It must still show the same element, and one of several alike must not have moved.
                val node = known.handle as? AccessibilityNodeInfo
                val kept = node?.let { h -> now.refs.values.firstOrNull { it.handle == h } }
                    ?.takeIf { it.sameElementAs(known) && (wasOneOf == 1 || (it.x == known.x && it.y == known.y)) }
                if (kept != null) kept
                else {
                    // The node now shows something else, or the app replaced it. Its role, name and id are
                    // what is left to recognise it by, and only when nothing else on the screen shares them.
                    val same = now.refs.values.filter { it.sameElementAs(known) }
                    when {
                        same.size == 1 && wasOneOf == 1 -> same.single()
                        same.isEmpty() -> throw BadRequest("${describe(key, known)} is no longer on the screen; take a new phone_snapshot", "not_found")
                        else -> throw BadRequest("the screen changed and ${describe(key, known)} can no longer be told apart from ${same.size} similar elements; take a new phone_snapshot", "ambiguous")
                    }
                }
            }
        } else {
            val selector = try { Selector.parse(target) } catch (e: IllegalArgumentException) { throw BadRequest(e.message ?: "bad selector") }
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            var found: UiRef? = null
            while (found == null) {
                val hits = selector.matches(fresh())
                when {
                    hits.size == 1 -> found = hits.single().value
                    hits.size > 1 -> throw BadRequest(
                        "$target matches ${hits.size} elements: " + hits.take(5).joinToString("; ") { describe(it.key, it.value) } +
                            ". Add \" >> nth=N\" (0-based) or use a ref",
                        "ambiguous",
                    )
                    SystemClock.elapsedRealtime() > deadline -> throw BadRequest("no element matches $target on the current screen", "not_found")
                    else -> delay(300)
                }
            }
            found
        }
        if (!entry.enabled) throw BadRequest("that element is disabled", "not_actionable")

        val node = entry.handle as? AccessibilityNodeInfo ?: return Located(entry.x, entry.y, null)
        fun box() = Rect().also(node::getBoundsInScreen)
        var rect = box()
        // Wait for it to stop moving (a list still loading, an animation), up to about a second.
        for (i in 0 until 8) {
            delay(120)
            if (!withContext(Dispatchers.IO) { node.refresh() }) break
            val next = box()
            if (next == rect) break
            rect = next
        }
        val x = (maxOf(rect.left, 0) + minOf(rect.right, s.width)) / 2
        val y = (maxOf(rect.top, 0) + minOf(rect.bottom, s.height)) / 2
        if (rect.isEmpty || x !in 0 until s.width || y !in 0 until s.height) {
            throw BadRequest("that element is not on the visible part of the screen; scroll to it and take a new phone_snapshot", "not_actionable")
        }
        return Located(x, y, node)
    }

    /** Waits until [target] is on the screen, or (state "gone") until it no longer is. */
    private suspend fun waitFor(s: Screen, p: JSONObject): CommandResult {
        val svc = ScreenReaderService.current.value ?: throw BadRequest("the accessibility service is not connected", "reader_unavailable")
        val target = p.str("target")
        val gone = when (p.optString("state").ifBlank { "visible" }) {
            "visible" -> false
            "gone" -> true
            else -> throw BadRequest("state must be visible or gone")
        }
        val timeout = p.optLong("timeout_ms", 5_000).coerceIn(200, 20_000)
        val selector = try { Selector.parse(target) } catch (e: IllegalArgumentException) { throw BadRequest(e.message ?: "bad selector") }
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (true) {
            val snap = withContext(Dispatchers.IO) { svc.snapshot(s.id, s.width, s.height) }
            if (s.id == 0 && !appPolicy.allows(snap.packageName)) {
                setLastSnapshot(0, null)
                throw BadRequest(appPolicy.refusal(snap.packageName), "blocked_app")
            }
            setLastSnapshot(s.id, snap)
            val present = selector.matches(snap).isNotEmpty()
            if (present != gone) {
                return CommandResult.Ok(JSONObject().put("display", s.id).put("done", if (gone) "$target is gone" else "$target is on the screen")
                    .put("package", snap.packageName ?: JSONObject.NULL).put("snapshot", snap.text))
            }
            if (SystemClock.elapsedRealtime() > deadline) {
                return CommandResult.Error("after ${timeout} ms $target is ${if (gone) "still on the screen" else "not on the screen"}", "wait_timeout")
            }
            delay(300)
        }
    }

    private fun checked(s: Screen, x: Int, y: Int): Pair<Int, Int> {
        if (x !in 0 until s.width || y !in 0 until s.height) throw BadRequest("point $x,$y is outside the ${s.width}x${s.height} display")
        return x to y
    }

    private fun requireScreen(): Screen = screen ?: throw IOException("background display not ready")

    /** Calls the helper, (re)starting it if needed; retries once if the helper died mid-call. */
    private suspend fun <T> withHelper(block: (HelperClient) -> T): T {
        repeat(2) { attempt ->
            val h = helper ?: run {
                if (!ensureShell()) throw IOException(state.value.message)
                helper ?: throw IOException("helper missing")
            }
            try {
                return withContext(Dispatchers.IO) { block(h) }
            } catch (e: IOException) {
                Log.w(TAG, "helper call failed: ${e.javaClass.simpleName}")
                if (helper === h) {
                    helper = null
                    h.close()
                    _state.update { it.copy(shellReady = false) }
                }
                if (attempt == 1) throw e
            }
        }
        error("unreachable")
    }

    // --- setup ---

    private suspend fun setUp() {
        val existing = helper
        if (existing != null && screen != null) {
            try {
                existing.call("hello", timeoutMs = 3_000)
                ensureAccessibility(existing, screen!!.id)
                return
            } catch (e: IOException) {
                helper = null
                existing.close()
            }
        }
        val hadDisplay = sessionFile.isFile
        val reused = reuseHelper()
        val client = reused ?: startHelper()
        // A new helper means a new display: whatever was open on the old one is gone, and agents should be told why.
        if (reused == null && hadDisplay) restarted = true
        val (width, height, dpi) = displayShape()
        val made = client.call("display", JSONObject().put("width", width).put("height", height).put("dpi", dpi).put("locked", deviceLocked())).json
        val id = made.getInt("display")
        helper = client
        resetCaches()
        // A helper that outlived this process keeps the display it already made; go by what it reports.
        screen = Screen(id, made.optInt("width", width), made.optInt("height", height), made.optInt("dpi", dpi))
        ScreenReaderService.targetDisplay = id
        _state.update { it.copy(shellReady = true, message = context.getString(R.string.phone_ready)) }
        ensureAccessibility(client, id)
    }

    /**
     * The background display takes this phone's own screen size and density, so an app that the owner
     * later opens on the main screen (or that is handed over) looks the same there: apps lay themselves
     * out for the display they start on, and many do not redo it well when moved to a different one.
     * A screen that is not phone-shaped (a tablet, an unfolded foldable) gets an upright phone-shaped
     * column of the same height and density instead, which is what apps and agents both handle best.
     */
    private fun mainScreen(): Screen {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(metrics)
        return Screen(0, metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
    }

    private fun displayShape(): Triple<Int, Int, Int> {
        val main = mainScreen()
        return shapeFor(main.width, main.height, main.dpi)
    }

    /** Reuses a running helper from an earlier app process if it answers and runs this APK. */
    private fun reuseHelper(): HelperClient? {
        val session = HelperClient.Session.load(sessionFile) ?: return null
        val client = runCatching { HelperClient.connect(session) }.getOrNull() ?: return null
        return try {
            if (client.call("hello", timeoutMs = 3_000).json.optString("apk") == context.applicationInfo.sourceDir) {
                client
            } else {
                runCatching { client.call("quit", timeoutMs = 2_000) }
                client.close()
                null
            }
        } catch (e: Exception) {
            client.close()
            null
        }
    }

    private suspend fun startHelper(): HelperClient {
        progress(context.getString(R.string.phone_connecting))
        val key = AdbKey.of(context)
        val session = HelperClient.Session.fresh()
        openShell(key).use { shell ->
            if (WirelessAdb.isPaired(context) && !WirelessAdb.canSwitchOn(context)) {
                // Lets the app switch wireless debugging back on by itself after a reboot.
                runCatching { shell.exec("pm grant ${context.packageName} android.permission.WRITE_SECURE_SETTINGS") }
            }
            progress(context.getString(R.string.phone_starting))
            shell.exec(
                HelperClient.launchCommand(context.applicationInfo.sourceDir, session.port),
                stdin = (session.secret + "\n").toByteArray(),
                timeoutMs = 10_000,
            )
            session.save(sessionFile)
            // Keep the adb connection open until the helper answers: closing it at once can take the
            // just-started helper down with it on some phones.
            val deadline = SystemClock.uptimeMillis() + 10_000
            while (SystemClock.uptimeMillis() < deadline) {
                delay(250)
                runCatching { HelperClient.connect(session) }.getOrNull()?.let { return it }
            }
        }
        throw HelperError("helper did not start (port ${session.port})")
    }

    /**
     * This phone's wireless debugging (paired from the app, no computer) when it is on or we may
     * switch it on; otherwise the legacy port left open by `adb tcpip 5555`.
     */
    private fun openShell(key: AdbKey): AdbShell {
        val paired = WirelessAdb.isPaired(context)
        val wirelessOn = WirelessAdb.isOn(context) || (paired && WirelessAdb.switchOn(context))
        var wirelessError: IOException? = null
        diag("openShell: paired=$paired wirelessOn=$wirelessOn")
        // Only a phone paired from the app gets wireless debugging switched on by us (e.g. after a reboot).
        if (wirelessOn) {
            progress(context.getString(R.string.phone_finding_port))
            val endpoints = WirelessAdb.findLocalEndpoints(context, WirelessAdb.CONNECT_SERVICE, 10_000)
            diag("wireless endpoints: ${endpoints.joinToString { "${it.host}:${it.port}" }.ifEmpty { "(none)" }}")
            // Right after pairing, Android may take a moment to trust the new key.
            val attempts = if (paired) 3 else 1
            if (endpoints.isNotEmpty()) for (attempt in 1..attempts) {
                for (ep in endpoints) {
                    val hosts = linkedSetOf("127.0.0.1", ep.host)
                    for (host in hosts) {
                        try {
                            return AdbShell.connect(host, ep.port, key, AdbKey.NAME) {}
                                .also {
                                    diag("connected via wireless $host:${ep.port}")
                                    Log.i(TAG, "shell via wireless debugging ($host:${ep.port})")
                                }
                        } catch (e: IOException) {
                            diag("wireless $host:${ep.port} attempt $attempt failed: ${e.javaClass.simpleName}: ${e.message}")
                            // Prefer keeping a wireless auth error over a later generic unavailable error.
                            if (wirelessError == null || e is ShellNotAuthorizedException) wirelessError = e
                        }
                    }
                }
                if (attempt < attempts) Thread.sleep(1_000)
            }
        }
        try {
            return AdbShell.connect("127.0.0.1", ADB_PORT, key, AdbKey.NAME) {
                progress(context.getString(R.string.phone_wait_allow))
            }.also {
                diag("connected via adb tcpip 127.0.0.1:$ADB_PORT")
                Log.i(TAG, "shell via adb tcpip port")
            }
        } catch (e: ShellUnavailableException) {
            diag("tcpip 127.0.0.1:$ADB_PORT unavailable: ${e.message}")
            throw wirelessError ?: e
        }
    }

    /** A small JPEG of the background display for the owner to watch, or null when it is not running. */
    suspend fun preview(): ByteArray? {
        val h = helper ?: return null
        if (screen == null) return null
        return runCatching {
            withContext(Dispatchers.IO) { h.call("screenshot", JSONObject().put("maxWidth", 540).put("quality", 60)).bytes }
        }.getOrNull()
    }

    /** Enables our accessibility service through the helper (keeping others enabled) and waits for it to bind. */
    private suspend fun ensureAccessibility(client: HelperClient, displayId: Int) {
        if (ScreenReaderService.current.value == null) {
            val ours = ComponentName(context, ScreenReaderService::class.java)
            val current = shell(client, "settings", "get", "secure", "enabled_accessibility_services").trim()
            val entries = current.split(':').filter { it.isNotBlank() && it != "null" }
            if (entries.none { ComponentName.unflattenFromString(it) == ours }) {
                shell(client, "settings", "put", "secure", "enabled_accessibility_services", (entries + ours.flattenToString()).joinToString(":"))
            }
            shell(client, "settings", "put", "secure", "accessibility_enabled", "1")
            withTimeoutOrNull(8_000) { ScreenReaderService.current.first { it != null } }
        }
        val ready = ScreenReaderService.current.value != null
        _state.update {
            it.copy(a11yReady = ready, message = context.getString(if (ready) R.string.phone_ready else R.string.phone_ready_no_reader))
        }
    }

    private fun shell(client: HelperClient, vararg argv: String): String =
        client.call("exec", JSONObject().put("argv", JSONArray(argv.toList())).put("timeoutMs", 10_000)).json.optString("out")

    private fun progress(message: String) = _state.update { it.copy(message = message) }

    private fun fail(message: String): Boolean {
        _state.update { it.copy(shellReady = false, message = message) }
        return false
    }

    private fun xy(x: Int, y: Int, displayId: Int) = JSONObject().put("x", x).put("y", y).put("display", displayId)

    private fun JSONObject.str(key: String, allowEmpty: Boolean = false): String {
        if (!has(key) || isNull(key)) throw BadRequest("missing $key")
        val v = optString(key)
        if (!allowEmpty && v.isBlank()) throw BadRequest("$key is empty")
        return v
    }

    companion object {
        /** Leads a helper error that refused input because the owner holds the display (HelperHost.OWNER_BUSY). */
        private const val OWNER_BUSY = "owner_busy:"
        /** Upright; the phone's own size when it is phone-shaped (16:9 or taller), else a 9:20 column of its long side. */
        internal fun shapeFor(w: Int, h: Int, dpi: Int): Triple<Int, Int, Int> {
            val short = minOf(w, h)
            val long = maxOf(w, h)
            val width = if (long * 9 >= short * 16) short else (long * 9 / 20) / 2 * 2
            return Triple(width, long, dpi)
        }


        /**
         * Resolves the optional `display` parameter: `"background"` (default) -> false,
         * `"main"` / `"foreground"` / `0` -> true. Rejects unknown values.
         */
        internal fun parseDisplay(params: JSONObject): Boolean {
            if (!params.has("display") || params.isNull("display")) return false
            return when (val raw = params.opt("display")) {
                is Number -> when (raw.toInt()) {
                    0 -> true
                    else -> throw BadRequest("display must be \"background\" (default) or \"main\"")
                }
                is String -> when (raw.trim().lowercase()) {
                    "", "background", "bg", "virtual" -> false
                    "main", "foreground", "fg", "0" -> true
                    else -> throw BadRequest("display must be \"background\" (default) or \"main\"")
                }
                else -> throw BadRequest("display must be \"background\" (default) or \"main\"")
            }
        }

        /** Commands that accept `display: "background" | "main"`. */
        internal val DISPLAY_COMMANDS = setOf(
            "phone_launch", "phone_open_url", "phone_snapshot", "phone_screenshot",
            "phone_tap", "phone_long_press", "phone_swipe", "phone_type", "phone_key", "phone_wait",
        )

        /** Actions expected to change the screen; used to attach `changed` and no-change notices. */
        internal val VERIFIED_ACTIONS = setOf(
            "phone_tap", "phone_long_press", "phone_swipe", "phone_type", "phone_key",
        )

        /** System permission dialog packages that Android/ROMs block from background taps while locked. */
        internal val PERMISSION_PACKAGES = setOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.lbe.security.miui",
        )

        internal const val BLACK_FRAME_NOTICE =
            "This screenshot is completely black: the display is not compositing frames (the phone may be asleep or the window is protected)."

        /** True when [snap] carries an actual element tree (not an empty/tree-less canvas). */
        internal fun hasTree(snap: UiSnapshot?): Boolean = snap != null && !snap.unreadable && snap.refs.isNotEmpty()

        /**
         * Compares two snapshots by their element trees. Returns null when neither side has any
         * elements (e.g. a Flutter/WebView canvas with 0 refs), deferring change detection to
         * screenshot frame-hash comparison instead of falsely comparing two identical empty headers.
         */
        internal fun compareTrees(before: UiSnapshot?, after: UiSnapshot?): Boolean? {
            if (before == null || after == null) return null
            val bHas = hasTree(before)
            val aHas = hasTree(after)
            if (!bHas && !aHas) return null
            if (bHas != aHas) return true
            return before.text != after.text
        }

        internal data class TypeEffect(val verified: Boolean?, val changed: Boolean?, val notice: String?)

        internal fun appendNotice(payload: JSONObject, text: String) {
            val existing = payload.optString("notice")
            if (existing.isEmpty()) payload.put("notice", text)
            else if (text !in existing) payload.put("notice", "$existing\n$text")
        }

        internal fun evaluateActionNotice(
            changed: Boolean?,
            displayId: Int,
            locked: Boolean,
            afterPackage: String?,
        ): String? {
            if (changed != false) return null
            if (displayId > 0 && locked && afterPackage in PERMISSION_PACKAGES) {
                return "The screen did not change: this is an OS permission dialog while the phone is locked. " +
                    "Android/ROM blocks interacting with system permission dialogs until the phone's main screen is unlocked."
            }
            return "The screen did not change after this action."
        }

        internal fun evaluateTypeEffect(
            requested: String,
            beforeText: String?,
            afterText: String?,
            isPassword: Boolean,
            beforeTree: String?,
            beforeUnreadable: Boolean,
            afterTree: String?,
            afterUnreadable: Boolean,
        ): TypeEffect {
            val treeComparable = beforeTree != null && !beforeUnreadable && afterTree != null && !afterUnreadable
            val treeChanged = if (treeComparable) beforeTree != afterTree else null
            if (isPassword) {
                return TypeEffect(verified = null, changed = treeChanged, notice = null)
            }
            if (afterText != null) {
                val verified = afterText == requested
                val textChanged = beforeText?.let { afterText != it }
                val changed = when {
                    textChanged == true || treeChanged == true -> true
                    textChanged == false && treeChanged != true -> false
                    else -> treeChanged
                }
                val notice = if (!verified) {
                    if (afterText.isEmpty()) {
                        "The input field is still empty after typing (the app accepted ACTION_SET_TEXT but did not keep the text)."
                    } else {
                        "After typing, the input field reads \"${afterText.take(80)}\" instead of the requested text."
                    }
                } else null
                return TypeEffect(verified = verified, changed = changed, notice = notice)
            }
            // Node could not be refreshed (e.g., screen navigated or input closed after typing).
            return if (treeChanged == false) {
                TypeEffect(verified = false, changed = false, notice = "The screen did not change after typing.")
            } else {
                TypeEffect(verified = null, changed = treeChanged, notice = null)
            }
        }

        /** Actions that change the screen and so are held to a tempo. */
        private val PACED = setOf("phone_launch", "phone_open_url", "phone_tap", "phone_long_press", "phone_swipe", "phone_type", "phone_key")
        /** Of those, the ones that can take the agent to another screen (scrolling and typing do not). */
        private val CHANGES_SCREEN = setOf("phone_launch", "phone_open_url", "phone_tap", "phone_long_press", "phone_key")
        /** Results of these carry the element tree, and can carry a picture with it. */
        private val RETURNS_SCREEN = setOf("phone_launch", "phone_open_url", "phone_snapshot", "phone_tap", "phone_long_press", "phone_swipe", "phone_type", "phone_key", "phone_wait")
        private const val REST_AFTER_MS = 10 * 60_000L
        private const val LEAVE_AFTER_MS = 60_000L
        private const val BACK_IN_FRONT_MS = 2_000L
        private const val WAKE_FRESH_MS = 3_000L
        private const val PROTECTED_TTL_MS = 15_000L
        /** Settle cap when the screen was already streaming continuous events (e.g. playing video). */
        private const val NOISY_SETTLE_MS = 450L
        /** How long a result waits for a progress indicator the action started. */
        private const val LOADING_WAIT_MS = 4_500L
        /** How long an action that changed nothing is given to show its effect. */
        private const val UNCHANGED_WAIT_MS = 1_500L
        private const val SLOW_COOLDOWN_MS = 30 * 60_000L
        private const val MAX_SHELL_OUTPUT = 65_536
        private const val TAG = "PhoneController"
        private const val ADB_PORT = 5555
    }
}
