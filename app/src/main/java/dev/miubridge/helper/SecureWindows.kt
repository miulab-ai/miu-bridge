package dev.miubridge.helper

/**
 * Windows on a display that are protected from capture (FLAG_SECURE), read from the window manager's
 * dump. Android draws them only on secure displays, and the background display cannot be one (that
 * takes CAPTURE_SECURE_VIDEO_OUTPUT, which the shell user does not have): there they are black in
 * screenshots and in the cast video, and injected taps and keys do not reach them, though their element
 * tree still reads.
 */
internal object SecureWindows {
    private val HEADER = Regex("""^\s*Window #\d+ Window\{\S+ u\d+ (.+)\}:\s*$""")
    private val DISPLAY = Regex("""\bmDisplayId=(\d+)""")

    /** The visible protected windows on [displayId], by name (package/activity); empty if none. */
    fun on(displayId: Int): List<String> {
        val dump = Exec.run(listOf("dumpsys", "window", "windows"), 5_000).out
        val found = mutableListOf<String>()
        var name: String? = null
        var display = -1
        var secure = false
        var visible = false
        fun close() {
            val n = name
            if (n != null && display == displayId && secure && visible) found += n
        }
        for (line in dump.lineSequence()) {
            val header = HEADER.find(line)
            if (header != null) {
                close()
                name = header.groupValues[1]
                display = -1
                secure = false
                visible = false
                continue
            }
            if (name == null) continue
            val t = line.trim()
            if (display < 0) DISPLAY.find(t)?.let { display = it.groupValues[1].toInt() }
            if (t.startsWith("fl=") && t.split(' ').contains("SECURE")) secure = true
            if (t == "isVisible=true") visible = true
        }
        close()
        return found
    }
}
