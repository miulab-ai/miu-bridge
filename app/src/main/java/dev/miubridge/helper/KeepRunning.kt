package dev.miubridge.helper

import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.os.Handler
import android.util.Log

/**
 * Keeps the apps on the background display from being frozen by the power saver of Xiaomi's
 * Android (MIUI / HyperOS, the "greezer" service).
 *
 * While the phone's own screen is off, that power saver freezes every app that is not on it, the
 * app on the background display included: a second after it starts, and five seconds after any
 * moment it is let run. A frozen app still shows its last picture and a tap still reaches it,
 * but it answers nothing else: its element tree comes back empty after a timeout, and text written
 * into its field the way a keyboard does never arrives.
 *
 * The power saver leaves alone an app that "uses a virtual display": the uid that made one, or the
 * app a display was named for when it was made (IDisplayManager.setApplicationName, Xiaomi's own
 * call, open to any caller). Our display is made by the shell and shows one app after another, so
 * each app in use gets a marker of its own: a 1x1 private display that shows nothing, made under
 * that app's name. The markers go with the helper (it stops after a while unused), and from then
 * on those apps are frozen as usual.
 *
 * On phones without that power saver nothing is made.
 */
internal class KeepRunning(private val main: Handler) {
    private val greezer: Any? = runCatching {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "greezer")
            ?: return@runCatching null
        Class.forName("miui.greeze.IGreezeManager\$Stub").getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
    }.getOrNull()

    private val displays: Any? = runCatching {
        val global = Class.forName("android.hardware.display.DisplayManagerGlobal")
        val instance = global.getMethod("getInstance").invoke(null)
        global.getDeclaredField("mDm").apply { isAccessible = true }.get(instance)
    }.getOrNull()

    private val nameNext = displays?.javaClass?.methods?.firstOrNull { it.name == "setApplicationName" && it.parameterTypes.size == 1 }

    /** Whether this phone freezes apps this way and lets us name a display: then markers are made. */
    val active = greezer != null && nameNext != null

    /** Package → its marker, least recently used first. Touched only on the main looper. */
    private val markers = LinkedHashMap<String, VirtualDisplay>(MAX_MARKERS, 0.75f, true)

    /** Gives each of [packages] a marker, if it has none yet. */
    fun cover(packages: Collection<String>) {
        if (!active || packages.isEmpty()) return
        main.await {
            for (pkg in packages) {
                if (markers[pkg] != null) continue
                if (markers.size >= MAX_MARKERS) markers.entries.first().let { (old, marker) ->
                    marker.release()
                    markers.remove(old)
                }
                val marker = runCatching { make(pkg) }
                    .onFailure { Log.w(HelperMain.TAG, "could not mark $pkg against freezing: ${it.javaClass.simpleName}") }
                    .getOrNull() ?: continue
                markers[pkg] = marker
                Log.i(HelperMain.TAG, "marked $pkg against freezing (display ${marker.display.displayId})")
            }
        }
    }

    /**
     * Whether any of [packages] is frozen right now. A marker keeps an app from being frozen but
     * does not thaw one that already is; false when that cannot be read.
     */
    fun anyFrozen(packages: Collection<String>): Boolean {
        val g = greezer ?: return false
        val isFrozen = runCatching { g.javaClass.getMethod("isUidFrozen", Int::class.javaPrimitiveType) }.getOrNull() ?: return false
        return packages.any { pkg ->
            val uid = uidOf(pkg) ?: return@any false
            runCatching { isFrozen.invoke(g, uid) as Boolean }.getOrDefault(false)
        }
    }

    fun release() {
        runCatching {
            main.await {
                markers.values.forEach { runCatching { it.release() } }
                markers.clear()
            }
        }
    }

    /**
     * The name is read once, when a display is made, and stays on the phone for whoever makes the
     * next one: so it is cleared again straight after, even if making the display failed.
     */
    private fun make(pkg: String): VirtualDisplay? {
        val dm = displays ?: return null
        val setName = nameNext ?: return null
        val config = VirtualDisplayConfig.Builder("miubridge-keep", 1, 1, MARKER_DPI).setFlags(0).build()
        return try {
            setName.invoke(dm, pkg)
            createDisplay(config)
        } finally {
            runCatching { setName.invoke(dm, null) }
        }
    }

    private companion object {
        const val MAX_MARKERS = 8
        const val MARKER_DPI = 160
    }
}

/** The uid [pkg] runs as, for the phone's first user; null when it is not installed. */
internal fun uidOf(pkg: String): Int? = runCatching {
    val pm = Class.forName("android.app.ActivityThread").getMethod("getPackageManager").invoke(null)!!
    val method = pm.javaClass.methods.first { it.name == "getPackageUid" && it.parameterTypes.size == 3 }
    val flags: Any = if (method.parameterTypes[1] == Long::class.javaPrimitiveType) 0L else 0
    (method.invoke(pm, pkg, flags, 0) as Int).takeIf { it > 0 }
}.getOrNull()
