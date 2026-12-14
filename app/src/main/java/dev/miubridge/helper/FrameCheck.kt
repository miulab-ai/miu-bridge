package dev.miubridge.helper

/**
 * Lightweight inspection on an already-decoded frame (given by its dimensions and an ARGB pixel
 * sampler):
 * - [black]: true when every sampled pixel across the full frame is effectively black (max RGB <= 12).
 * - [fingerprint]: 16-hex-char 64-bit FNV-1a hash of quantized RGB sampled across the app body
 *   (skipping the top 8% status bar and bottom 6% nav bar), used to detect whether a tree-less
 *   screen visually changed after an action.
 */
object FrameCheck {
    data class Stats(val black: Boolean, val fingerprint: String)

    private const val BLACK_COLS = 16
    private const val BLACK_ROWS = 24
    private const val HASH_COLS = 32
    private const val HASH_ROWS = 48
    private const val BLACK_THRESHOLD = 12
    private const val FNV_OFFSET = -3750763034362895579L // 0xcbf29ce484222325
    private const val FNV_PRIME = 1099511628211L        // 0x100000001b3

    fun inspect(width: Int, height: Int, pixelAt: (x: Int, y: Int) -> Int): Stats {
        if (width <= 0 || height <= 0) return Stats(black = true, fingerprint = "0000000000000000")
        var black = true
        val bCols = minOf(BLACK_COLS, width)
        val bRows = minOf(BLACK_ROWS, height)
        outer@ for (r in 0 until bRows) {
            val y = ((r + 0.5) * height / bRows).toInt().coerceIn(0, height - 1)
            for (c in 0 until bCols) {
                val x = ((c + 0.5) * width / bCols).toInt().coerceIn(0, width - 1)
                val argb = pixelAt(x, y)
                val red = (argb ushr 16) and 0xff
                val green = (argb ushr 8) and 0xff
                val blue = argb and 0xff
                if (red > BLACK_THRESHOLD || green > BLACK_THRESHOLD || blue > BLACK_THRESHOLD) {
                    black = false
                    break@outer
                }
            }
        }
        val y0 = (height * 0.08).toInt().coerceIn(0, height - 1)
        val y1 = (height * 0.94).toInt().coerceIn(y0 + 1, height)
        val spanH = (y1 - y0).coerceAtLeast(1)
        val cols = minOf(HASH_COLS, width)
        val rows = minOf(HASH_ROWS, spanH)
        var hash = FNV_OFFSET
        for (r in 0 until rows) {
            val y = y0 + ((r + 0.5) * spanH / rows).toInt().coerceIn(0, spanH - 1)
            for (c in 0 until cols) {
                val x = ((c + 0.5) * width / cols).toInt().coerceIn(0, width - 1)
                val argb = pixelAt(x, y)
                val q = (((argb ushr 20) and 0x0f) shl 8) or
                    (((argb ushr 12) and 0x0f) shl 4) or
                    ((argb ushr 4) and 0x0f)
                hash = (hash xor q.toLong()) * FNV_PRIME
            }
        }
        return Stats(black = black, fingerprint = "%016x".format(hash))
    }
}
