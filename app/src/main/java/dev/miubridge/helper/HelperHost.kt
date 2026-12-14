package dev.miubridge.helper

import android.graphics.BitmapFactory
import android.os.Handler
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/** A failure whose message is safe to send back to the app. */
class HelperFailure(message: String) : Exception(message)

/** Executes the app's requests inside the shell-user helper. One request at a time. */
internal class HelperHost(private val main: Handler, private val apk: String) {
    private val screen = VirtualScreen(main)
    private val input by lazy { InputInjector() }

    /** The sound of the apps on the background display, kept off the phone's speaker: see [AppAudio]. */
    private val audio = AppAudio()

    /** When the owner last touched or typed on the display through a hand-off link (uptime ms). */
    @Volatile private var ownerActedAt = 0L

    /** The display as video for the computer the phone is plugged into: see [Cast]. */
    val cast = Cast(screen, { input }, { wake(it) }, audio, { ownerActedAt = android.os.SystemClock.uptimeMillis() })
    private val tasks by lazy { Tasks() }
    private val keepRunning by lazy { KeepRunning(main) }
    private val recorder by lazy { Recorder(screen, audio) }
    private val lock = Any()

    fun handle(request: JSONObject): Pair<JSONObject, ByteArray?> {
        val op = request.optString("op")
        return try {
            // A recording takes its time; everything else goes on meanwhile.
            if (op == "record") record(request) else synchronized(lock) { dispatch(op, request) }
        } catch (e: HelperFailure) {
            error(e.message ?: "failed") to null
        } catch (e: Throwable) {
            Log.w(HelperMain.TAG, "op $op failed", e)
            val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
            error("$op failed: ${cause.javaClass.simpleName}") to null
        }
    }

    fun shutdown() {
        audio.release()
        keepRunning.release()
        screen.release()
    }

    /** The task last given to the owner by "handoff", or -1. */
    private var handedOff = -1

    private fun dispatch(op: String, r: JSONObject): Pair<JSONObject, ByteArray?> {
        if (op in AGENT_INPUT && !isMainDisplay(r)) {
            ownerBusy()
            cast.agentActed()
        }
        return answer(op, r)
    }

    /**
     * Refuses the agent's input while the owner is operating the display through a hand-off link, and
     * for [OWNER_QUIET_MS] after their last touch or key: the two would otherwise fight over it.
     */
    private fun ownerBusy() {
        val quiet = android.os.SystemClock.uptimeMillis() - ownerActedAt
        if (ownerActedAt > 0 && quiet < OWNER_QUIET_MS) {
            throw HelperFailure(
                "$OWNER_BUSY the owner is operating the background display through a hand-off link (last touch ${quiet / 1000} s ago). " +
                    "Reading it (snapshot, screenshot) works; taps, typing and launching are refused until they have left it alone " +
                    "for ${OWNER_QUIET_MS / 1000} s.",
            )
        }
    }

    private fun record(r: JSONObject): Pair<JSONObject, ByteArray?> {
        val take = recorder.record(r.optInt("seconds", 10).coerceIn(1, if (r.optBoolean("video", true)) 60 else 120), r.optBoolean("video", true))
        return ok().put("bin", true).put("mime", take.mime).put("seconds", take.seconds).put("sound", take.sound) to take.bytes
    }

    /** The apps on the background display that are not also open on the owner's screen: their sound is taken. */
    private fun followSound(all: List<Tasks.Entry> = tasks.list()) {
        val d = screen.displayId
        val elsewhere = all.filter { it.displayId != d }.flatMap { it.packages }.toSet()
        audio.follow(all.filter { it.displayId == d }.flatMap { it.packages }.distinct().filter { it !in elsewhere })
    }

    private fun answer(op: String, r: JSONObject): Pair<JSONObject, ByteArray?> = when (op) {
        "agent_input" -> ok() to null
        "casting" -> ok().put("casting", cast.watched) to null
        "hello" -> ok().put("apk", apk).put("pid", android.os.Process.myPid()).put("display", screen.displayId) to null
        "display" -> {
            val id = screen.ensure(r.getInt("width"), r.getInt("height"), r.getInt("dpi"), r.optBoolean("locked"))
            ok().put("display", id).put("trusted", screen.trusted).put("width", screen.width).put("height", screen.height).put("dpi", screen.dpi) to null
        }
        "wake" -> {
            keyboardFollowsLock(r.optBoolean("locked"))
            // Marked before the display wakes: waking it is what lets a frozen app run again, and
            // the mark is what keeps it running after (see KeepRunning).
            val d = display()
            val all = tasks.list()
            val open = all.filter { it.displayId == d }.flatMap { it.packages }.distinct()
            keepRunning.cover(open)
            var woke = wake(d)
            if (keepRunning.anyFrozen(open)) woke = thaw(open)
            followSound(all)
            ok().put("woke", woke).put("display", d) to null
        }
        "sleep" -> ok().put("slept", screen.turn(on = false)) to null
        "protected" -> ok().put("windows", org.json.JSONArray(SecureWindows.on(targetDisplay(r)))) to null
        "top_package" -> ok().put("package", tasks.list().firstOrNull { it.displayId == targetDisplay(r) }?.packages?.firstOrNull() ?: JSONObject.NULL) to null
        "screenshot" -> {
            val maxWidth = r.optInt("maxWidth", 720)
            val quality = r.optInt("quality", 70)
            val shot = if (isMainDisplay(r)) screenshotMain(maxWidth, quality) else screen.screenshot(maxWidth, quality)
            val json = ok().put("bin", true).put("width", shot.width).put("height", shot.height)
                .put("frame_hash", shot.fingerprint)
            if (shot.black) json.put("black", true)
            json to shot.jpeg
        }
        "tap" -> { input.tap(targetDisplay(r), r.getInt("x"), r.getInt("y")); ok() to null }
        "long_press" -> { input.longPress(targetDisplay(r), r.getInt("x"), r.getInt("y"), r.optLong("ms", 800)); ok() to null }
        "swipe" -> {
            input.swipe(targetDisplay(r), r.getInt("x1"), r.getInt("y1"), r.getInt("x2"), r.getInt("y2"), r.optLong("ms", 300))
            ok() to null
        }
        "key" -> { input.key(targetDisplay(r), r.getInt("code")); ok() to null }
        "paste" -> {
            ShellClipboard.set(r.getString("text"))
            input.key(targetDisplay(r), android.view.KeyEvent.KEYCODE_PASTE)
            ok() to null
        }
        "launch" -> start(targetDisplay(r), r.optString("package").ifEmpty { null }, stringList(r.getJSONArray("intent"))) to null
        "handoff" -> {
            val top = tasks.list().firstOrNull { it.displayId == display() } ?: throw HelperFailure("nothing is open on the background display")
            tasks.moveToDisplay(top.id, 0)
            handedOff = top.id
            ok().put("package", top.packages.firstOrNull()) to null
        }
        // The reverse of handoff: the very task that was given to the owner comes back as they left
        // it. Only that task: nothing else is ever pulled off the owner's screen.
        "takeback" -> {
            val task = tasks.list().firstOrNull { it.id == handedOff && it.displayId != display() }
                ?: throw HelperFailure("no handed-off app is waiting on the owner's screen")
            tasks.moveToDisplay(task.id, display())
            handedOff = -1
            ok().put("package", task.packages.firstOrNull()).put("task", task.id) to null
        }
        // The app the owner still holds from "handoff", if it is still open on their screen.
        "handed_off" -> {
            val task = tasks.list().firstOrNull { it.id == handedOff && it.displayId != display() }
            ok().put("package", task?.packages?.firstOrNull() ?: JSONObject.NULL) to null
        }
        "return_task" -> {
            tasks.moveToDisplay(r.getInt("task"), 0)
            handedOff = r.getInt("task")
            ok() to null
        }
        "clear" -> {
            val d = display()
            val onDisplay = tasks.list().filter { it.displayId == d }
            onDisplay.forEach { tasks.remove(it.id) }
            ok().put("removed", onDisplay.size) to null
        }
        "exec" -> {
            val res = Exec.run(stringList(r.getJSONArray("argv")), r.optLong("timeoutMs", 10_000))
            ok().put("code", res.code).put("out", res.out) to null
        }
        "quit" -> ok() to null
        else -> throw HelperFailure("unknown op $op")
    }

    /**
     * Starts an intent on [d] (either the background display or display 0). On the background display,
     * when the package already has a task on another display (the owner's), we ask for a new task so
     * that task is not pulled off the owner's screen.
     */
    private fun start(d: Int, pkg: String?, intentArgs: List<String>): JSONObject {
        val isMain = d == 0
        // Marked before it starts: a new process on the background display is otherwise frozen within a second.
        if (!isMain && pkg != null) keepRunning.cover(listOf(pkg))
        val before = tasks.list()
        var flags = FLAG_NEW_TASK
        if (!isMain) {
            val onOurs = pkg != null && before.any { it.displayId == d && pkg in it.packages }
            val elsewhere = pkg != null && before.any { it.displayId != d && pkg in it.packages }
            if (elsewhere && !onOurs) flags = flags or FLAG_MULTIPLE_TASK
        }
        val res = Exec.run(listOf("am", "start", "--display", d.toString(), "-f", flags.toString()) + intentArgs, 15_000)
        val failure = res.out.lineSequence().firstOrNull { it.startsWith("Error") || it.contains("Exception") }
        if (res.code != 0 || failure != null) throw HelperFailure("am start failed: ${(failure ?: res.out).take(200).trim()}")
        val after = tasks.list()
        val top = after.firstOrNull { it.displayId == d }
        if (!isMain) {
            top?.let { keepRunning.cover(it.packages) }
            followSound(after)
        }
        val strayed = !isMain && pkg != null && top?.packages?.contains(pkg) != true &&
            after.firstOrNull { it.displayId == 0 }?.packages?.contains(pkg) == true
        return ok().put("package", top?.packages?.firstOrNull()).put("onMainDisplay", strayed)
    }

    /** Captures the phone's own foreground screen (display 0) via `screencap -p`. */
    private fun screenshotMain(maxWidth: Int, quality: Int): VirtualScreen.Shot {
        val res = Exec.runBytes(listOf("screencap", "-p"), 10_000)
        if (res.code != 0 || res.out.isEmpty()) {
            val detail = res.err.trim().take(160)
            throw HelperFailure("could not capture the main screen${if (detail.isNotEmpty()) ": $detail" else ""}")
        }
        val bitmap = BitmapFactory.decodeByteArray(res.out, 0, res.out.size)
            ?: throw HelperFailure("could not decode the main screen screenshot")
        return VirtualScreen.compressBitmap(bitmap, maxWidth, quality)
    }

    /**
     * Wakes the background display's own power group, leaving the phone's screen as it is. Android puts
     * that group to sleep along with the phone; asleep, it draws nothing: screenshots are black and a
     * launched app never shows. Also turns the display back on after "sleep".
     */
    private fun wake(displayId: Int): Boolean {
        screen.turn(on = true)
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "power")
        val power = Class.forName("android.os.IPowerManager\$Stub").getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
        val wakeUp = runCatching {
            power.javaClass.getMethod("wakeUpWithDisplayId", Long::class.java, Int::class.java, String::class.java, String::class.java, Int::class.java)
        }.getOrNull()
        if (wakeUp != null) {
            wakeUp.invoke(power, android.os.SystemClock.uptimeMillis(), WAKE_REASON_APPLICATION, "miubridge", SHELL, displayId)
            return true
        }
        // Before that call existed (it came after Android 15's first release): a wake lock tied to the
        // display wakes its group when acquired, and is let go at once.
        val acquire = power.javaClass.methods.firstOrNull { it.name == "acquireWakeLock" && it.parameterTypes.size >= 7 } ?: return false
        val token = android.os.Binder()
        val args = arrayOf<Any?>(token, SCREEN_BRIGHT_WAKE_LOCK or ACQUIRE_CAUSES_WAKEUP, "miubridge:wake", SHELL, null, null, displayId, null)
        acquire.invoke(power, *args.copyOf(acquire.parameterTypes.size))
        power.javaClass.getMethod("releaseWakeLock", android.os.IBinder::class.java, Int::class.java).invoke(power, token, 0)
        return true
    }

    /**
     * The display takes the keyboard exactly while the phone is locked (see VirtualScreen.flagCandidates).
     * Android fixes that when a display is made, so a change of lock state means a new display, with the
     * open apps moved across as they are. Before Android 14 displays are not barred from focus at all.
     */
    private fun keyboardFollowsLock(locked: Boolean) {
        if (android.os.Build.VERSION.SDK_INT < 34 || screen.takesKeyboard == locked) return
        val old = display()
        val open = tasks.list().filter { it.displayId == old }
        screen.remake(locked) { fresh -> open.asReversed().forEach { tasks.moveToDisplay(it.id, fresh) } }
        Log.i(HelperMain.TAG, "phone ${if (locked) "locked" else "unlocked"}: moved ${open.size} apps from display $old to ${screen.displayId}")
    }

    /**
     * An app marked too late (frozen before its mark) is let run again when its display comes on:
     * so ours is turned off and on. The display only counts as off a moment after its surface is
     * taken away; turned straight back on, nothing changed and nothing is thawed. Waits until the
     * thaw has landed, trying twice.
     */
    private fun thaw(packages: List<String>): Boolean {
        var woke = false
        for (attempt in 1..2) {
            screen.turn(on = false)
            Thread.sleep(OFF_HOLD_MS)
            woke = wake(display())
            val until = android.os.SystemClock.uptimeMillis() + THAW_WAIT_MS
            while (keepRunning.anyFrozen(packages) && android.os.SystemClock.uptimeMillis() < until) Thread.sleep(100)
            val frozen = keepRunning.anyFrozen(packages)
            Log.i(HelperMain.TAG, "turned the display off and on for ${packages.joinToString()}: ${if (frozen) "still frozen" else "thawed"}")
            if (!frozen) break
        }
        return woke
    }

    private fun isMainDisplay(r: JSONObject): Boolean = r.has("display") && r.optInt("display", -1) == 0

    private fun targetDisplay(r: JSONObject): Int = if (isMainDisplay(r)) 0 else display()

    private fun display(): Int = screen.displayId.takeIf { it > 0 } ?: throw HelperFailure("background display not created")

    private fun ok() = JSONObject().put("ok", true)
    private fun error(message: String) = JSONObject().put("ok", false).put("error", message)
    private fun stringList(a: JSONArray) = List(a.length()) { a.getString(it) }

    private companion object {
        const val FLAG_NEW_TASK = 0x10000000
        const val FLAG_MULTIPLE_TASK = 0x08000000
        const val WAKE_REASON_APPLICATION = 2
        const val SCREEN_BRIGHT_WAKE_LOCK = 0x0000000a
        const val ACQUIRE_CAUSES_WAKEUP = 0x10000000
        const val SHELL = "com.android.shell"
        const val OFF_HOLD_MS = 400L
        const val THAW_WAIT_MS = 1_500L
        const val OWNER_QUIET_MS = 20_000L
        /** Leads the error of input refused for [ownerBusy]; the app turns it into the code "owner_busy". */
        const val OWNER_BUSY = "owner_busy:"
        val AGENT_INPUT = setOf("agent_input", "tap", "long_press", "swipe", "key", "paste", "launch", "clear", "handoff")
    }
}
