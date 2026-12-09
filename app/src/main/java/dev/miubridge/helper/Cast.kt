package dev.miubridge.helper

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStreamReader

/**
 * The background display as live video, for someone operating it from the computer the phone is
 * plugged into: a hardware H.264 encoder draws the display, and its frames go out on the local
 * socket "miubridge-cast". Only the shell user (adb) and root may open it, so it is reached only
 * through the phone's USB debugging: `adb forward tcp:<port> localabstract:miubridge-cast`.
 *
 * Out, repeatedly: 4 bytes of length (big-endian, counting what follows), 1 byte of kind, the payload.
 *   M  JSON { w, h (the display's pixels, which touches are given in), pixelW, pixelH (the video's), touch: true,
 *      audio (whether the apps' sound is taken, see AppAudio), protected: [windows] }, again whenever the protected windows change: windows in front that
 *      are protected from capture (FLAG_SECURE) are black in the video (see SecureWindows)
 *   V  1 byte (1 = key frame), 8 bytes of time in microseconds, one frame as Annex-B H.264
 *   A  1 byte (0), 8 bytes of time in microseconds (the video's clock), one Opus packet of 20 ms, 48 kHz
 *      stereo: the sound of the apps on the display, only when { audio: true } was asked and only while they play
 *   S  JSON { agent: true }: the agent has just tapped, typed or launched something on the display
 *   E  JSON { error }, then the connection closes
 * In, one JSON object per line: first the settings { fps, bitrate, maxSide, audio }, then any of
 *   { t: "k" }                                  a key frame, please
 *   { t: "touch", phase: down|move|up, x, y }    a finger, in display pixels
 *   { t: "scroll", x, y, dx, dy }                as a wheel would (dy > 0: further down): a short drag from (x, y) to (x - dx, y - dy)
 *   { t: "text", text }                          typed, through the clipboard and a paste
 *   { t: "key", combo }                          return, delete, tab, back (or escape), arrows, ctrl+a …
 * One viewer at a time: a new one ends the one before. Closing the connection ends the video.
 * Every touch or key from the viewer counts as the owner operating the display: for a while the
 * agent's own input is refused (see HelperHost.ownerBusy), so the two never fight over it.
 * The frames are the ones the display draws for screenshots, scaled onto the encoder's surface
 * (see VirtualScreen.startCast): no second display, nothing else woken, screenshots go on as before.
 */
internal class Cast(
    private val screen: VirtualScreen,
    private val input: () -> InputInjector,
    private val wake: (Int) -> Unit,
    private val audio: AppAudio,
    /** Called on each touch or key the viewer sends: the owner is operating the display. */
    private val ownerActs: () -> Unit,
) {
    @Volatile private var current: Session? = null

    /** Whether a viewer is connected now. */
    val watched: Boolean get() = current != null

    /** Tells the viewer, if any, that the agent has just acted on the display. */
    fun agentActed() {
        current?.status(org.json.JSONObject().put("agent", true))
    }

    fun listen() {
        val server = try {
            LocalServerSocket(NAME)
        } catch (e: IOException) {
            Log.w(HelperMain.TAG, "cast: cannot listen on @$NAME")
            return
        }
        Thread({
            while (true) {
                val socket = try { server.accept() } catch (e: IOException) { return@Thread }
                val uid = try { socket.peerCredentials.uid } catch (e: IOException) { -1 }
                if (uid != 0 && uid != SHELL_UID) {
                    Log.w(HelperMain.TAG, "cast: refused a connection from uid $uid")
                    runCatching { socket.close() }
                    continue
                }
                current?.stop()
                val session = Session(socket)
                current = session
                Thread({ session.run() }, "pb-cast").start()
            }
        }, "pb-cast-accept").start()
    }

    private inner class Session(private val socket: LocalSocket) {
        private val out = DataOutputStream(BufferedOutputStream(socket.outputStream, 1 shl 16))
        @Volatile private var codec: MediaCodec? = null
        private var casting: ((android.media.Image) -> Unit)? = null
        private var meta: JSONObject? = null
        private var shielded: List<String> = emptyList()
        private var checked = 0L

        private fun secureNow(): List<String> = screen.displayId.takeIf { it > 0 }?.let { runCatching { SecureWindows.on(it) }.getOrNull() } ?: shielded

        private fun sendMeta() {
            val m = meta ?: return
            send('M', JSONObject(m.toString()).put("protected", org.json.JSONArray(shielded)).toString().toByteArray())
        }
        @Volatile private var stopped = false

        fun stop() {
            stopped = true
            runCatching { socket.shutdownInput() }
            runCatching { socket.close() }
        }

        private fun send(kind: Char, payload: ByteArray) = synchronized(out) {
            out.writeInt(payload.size + 1)
            out.writeByte(kind.code)
            out.write(payload)
            out.flush()
        }

        fun status(o: JSONObject) {
            if (!stopped && meta != null) runCatching { send('S', o.toString().toByteArray()) }
        }

        private fun fail(message: String) {
            runCatching { send('E', JSONObject().put("error", message).toString().toByteArray()) }
        }

        fun run() {
            val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
            try {
                val settings = JSONObject(reader.readLine() ?: return)
                if (screen.displayId <= 0) {
                    fail("the background display has not been made yet: use the phone through the bridge once first")
                    return
                }
                runCatching { wake(screen.displayId) }
                val dw = screen.width
                val dh = screen.height
                val maxSide = settings.optInt("maxSide", 1600).coerceIn(480, 2560)
                val scale = minOf(1.0, maxSide.toDouble() / maxOf(dw, dh))
                // Sides the encoder takes (multiples of 16), as close to the display's shape as they come.
                val vw = maxOf(16, Math.round(dw * scale / 16).toInt() * 16)
                val vh = maxOf(16, Math.round(dh * scale / 16).toInt() * 16)
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, vw, vh).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, settings.optInt("bitrate", 4_000_000).coerceIn(300_000, 20_000_000))
                    setInteger(MediaFormat.KEY_FRAME_RATE, settings.optInt("fps", 30).coerceIn(5, 60))
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3)
                    setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 200_000) // a still screen still sends a frame now and then
                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                }
                val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surface = c.createInputSurface()
                c.start()
                codec = c
                val fps = settings.optInt("fps", 30).coerceIn(5, 60)
                val painter = Painter(surface, vw, vh)
                val hook: (android.media.Image) -> Unit = { painter.draw(it) }
                screen.startCast(fps, hook)
                casting = hook
                Log.i(HelperMain.TAG, "cast: display ${screen.displayId} ${dw}x$dh as ${vw}x$vh")
                meta = JSONObject().put("w", dw).put("h", dh).put("pixelW", vw).put("pixelH", vh).put("touch", true).put("audio", audio.taking)
                shielded = secureNow()
                sendMeta()
                Thread({ commands(reader) }, "pb-cast-in").start()
                if (settings.optBoolean("audio", false)) Thread({ sound() }, "pb-cast-audio").start()
                drain(c)
            } catch (e: Throwable) {
                if (!stopped) {
                    Log.w(HelperMain.TAG, "cast failed", e)
                    fail("the video stopped: ${e.javaClass.simpleName}")
                }
            } finally {
                stopped = true
                casting?.let { runCatching { screen.endCast(it) } }
                if (current === this) current = null
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                runCatching { socket.close() }
                Log.i(HelperMain.TAG, "cast: ended")
            }
        }

        private fun drain(c: MediaCodec) {
            val info = MediaCodec.BufferInfo()
            var config: ByteArray? = null
            while (!stopped) {
                val now = android.os.SystemClock.uptimeMillis()
                if (now - checked > 1_500) {
                    checked = now
                    val s = secureNow()
                    if (s != shielded) {
                        shielded = s
                        sendMeta()
                    }
                }
                val i = c.dequeueOutputBuffer(info, 100_000)
                if (i < 0) continue
                val buf = c.getOutputBuffer(i)
                if (buf != null && info.size > 0) {
                    val bytes = ByteArray(info.size)
                    buf.position(info.offset)
                    buf.get(bytes)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        config = bytes
                    } else {
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        val frame = ByteArrayOutputStream(bytes.size + 64)
                        val head = DataOutputStream(frame)
                        head.writeByte(if (key) 1 else 0)
                        head.writeLong(info.presentationTimeUs)
                        if (key && config != null && !startsWithSps(bytes)) frame.write(config)
                        frame.write(bytes)
                        send('V', frame.toByteArray())
                    }
                }
                c.releaseOutputBuffer(i, false)
            }
        }

        /**
         * The apps' sound (see AppAudio) as Opus, 20 ms a packet: 'A', 8 bytes of time in
         * microseconds (the same clock as the video's), then the packet. Nothing while nothing plays.
         */
        private fun sound() {
            val queue = java.util.concurrent.ArrayBlockingQueue<Pair<ByteArray, Long>>(50)
            val unlisten = audio.listen { data, size, timeUs -> queue.offer(data.copyOf(size) to timeUs) }
            var enc: MediaCodec? = null
            try {
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, AppAudio.RATE, AppAudio.CHANNELS).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
                }
                val e = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
                enc = e
                e.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                e.start()
                val info = MediaCodec.BufferInfo()
                while (!stopped) {
                    val (pcm, timeUs) = queue.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                    val i = e.dequeueInputBuffer(50_000)
                    if (i >= 0) {
                        val b = e.getInputBuffer(i)!!
                        b.clear()
                        val n = minOf(b.remaining(), pcm.size)
                        b.put(pcm, 0, n)
                        e.queueInputBuffer(i, 0, n, timeUs, 0)
                    }
                    while (true) {
                        val o = e.dequeueOutputBuffer(info, 0)
                        if (o < 0) break
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val out = e.getOutputBuffer(o)!!
                            val packet = ByteArray(9 + info.size)
                            java.nio.ByteBuffer.wrap(packet).put(0).putLong(info.presentationTimeUs)
                            out.position(info.offset)
                            out.get(packet, 9, info.size)
                            send('A', packet)
                        }
                        e.releaseOutputBuffer(o, false)
                    }
                }
            } catch (e: Throwable) {
                if (!stopped) Log.w(HelperMain.TAG, "cast: no sound (${e.javaClass.simpleName}: ${e.message})")
            } finally {
                unlisten()
                runCatching { enc?.stop() }
                runCatching { enc?.release() }
            }
        }

        private fun commands(reader: BufferedReader) {
            try {
                while (!stopped) {
                    val line = reader.readLine() ?: break
                    val m = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    val d = screen.displayId.takeIf { it > 0 } ?: continue
                    try {
                        command(d, m)
                    } catch (e: Throwable) {
                        Log.w(HelperMain.TAG, "cast input: ${e.javaClass.simpleName}")
                    }
                }
            } catch (e: IOException) {
                // the viewer went away
            }
            stop()
        }

        private fun command(d: Int, m: JSONObject) {
            val x = m.optDouble("x", 0.0).toFloat()
            val y = m.optDouble("y", 0.0).toFloat()
            if (m.optString("t") != "k") ownerActs()
            when (m.optString("t")) {
                "k" -> codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                "touch" -> when (m.optString("phase")) {
                    "down" -> input().fingerDown(d, x, y)
                    "move" -> input().fingerMove(d, x, y)
                    "up" -> input().fingerUp(d, x, y)
                }
                "scroll" -> {
                    // The content moves by (dx, dy): a finger drags the other way.
                    val dx = m.optDouble("dx", 0.0).toFloat()
                    val dy = m.optDouble("dy", 0.0).toFloat()
                    val inj = input()
                    inj.fingerDown(d, x, y)
                    for (k in 1..4) {
                        Thread.sleep(8)
                        inj.fingerMove(d, x - dx * k / 4, y - dy * k / 4)
                    }
                    inj.fingerUp(d, x - dx, y - dy)
                }
                "text" -> {
                    ShellClipboard.set(m.optString("text"))
                    input().key(d, KeyEvent.KEYCODE_PASTE)
                }
                "key" -> keyCombo(d, m.optString("combo"))
            }
        }

        private fun keyCombo(d: Int, combo: String) {
            val parts = combo.lowercase().split("+").map { it.trim() }
            var meta = 0
            for (p in parts.dropLast(1)) meta = meta or when (p) {
                "cmd", "ctrl", "control", "meta" -> KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
                "shift" -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
                "alt", "option" -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
                else -> 0
            }
            val name = parts.last()
            val code = KEYS[name] ?: when {
                name.length == 1 && name[0] in 'a'..'z' -> KeyEvent.KEYCODE_A + (name[0] - 'a')
                name.length == 1 && name[0] in '0'..'9' -> KeyEvent.KEYCODE_0 + (name[0] - '0')
                else -> return
            }
            input().key(d, code, meta)
        }
    }

    /** Draws a frame of the display, scaled, onto the encoder's input surface. Frames thread only. */
    internal class Painter(private val surface: android.view.Surface, private val vw: Int, private val vh: Int) {
        private var bitmap: android.graphics.Bitmap? = null
        private var tight: java.nio.ByteBuffer? = null
        private val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
        private val to = android.graphics.Rect(0, 0, vw, vh)

        fun draw(image: android.media.Image) {
            val plane = image.planes[0]
            val stride = plane.rowStride / plane.pixelStride
            val h = image.height
            var b = bitmap
            if (b == null || b.width != stride || b.height != h) {
                b = android.graphics.Bitmap.createBitmap(stride, h, android.graphics.Bitmap.Config.ARGB_8888)
                bitmap = b
                tight = java.nio.ByteBuffer.allocateDirect(b.byteCount)
            }
            // The last row may be short of the stride: copy into a buffer of the bitmap's whole size.
            val t = tight!!
            t.clear()
            t.put(plane.buffer.duplicate().apply { rewind() })
            t.rewind()
            b.copyPixelsFromBuffer(t)
            val canvas = surface.lockHardwareCanvas()
            try {
                canvas.drawBitmap(b, android.graphics.Rect(0, 0, image.width, h), to, paint)
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
        }
    }

    private fun startsWithSps(b: ByteArray): Boolean {
        val at = when {
            b.size > 4 && b[0].toInt() == 0 && b[1].toInt() == 0 && b[2].toInt() == 0 && b[3].toInt() == 1 -> 4
            b.size > 3 && b[0].toInt() == 0 && b[1].toInt() == 0 && b[2].toInt() == 1 -> 3
            else -> return false
        }
        return (b[at].toInt() and 0x1f) == 7
    }

    private companion object {
        const val NAME = "miubridge-cast"
        const val SHELL_UID = 2000
        val KEYS = mapOf(
            "return" to KeyEvent.KEYCODE_ENTER, "enter" to KeyEvent.KEYCODE_ENTER,
            "delete" to KeyEvent.KEYCODE_DEL, "backspace" to KeyEvent.KEYCODE_DEL, "forwarddelete" to KeyEvent.KEYCODE_FORWARD_DEL,
            "tab" to KeyEvent.KEYCODE_TAB, "escape" to KeyEvent.KEYCODE_BACK, "back" to KeyEvent.KEYCODE_BACK,
            "space" to KeyEvent.KEYCODE_SPACE, "home" to KeyEvent.KEYCODE_MOVE_HOME, "end" to KeyEvent.KEYCODE_MOVE_END,
            "up" to KeyEvent.KEYCODE_DPAD_UP, "down" to KeyEvent.KEYCODE_DPAD_DOWN,
            "left" to KeyEvent.KEYCODE_DPAD_LEFT, "right" to KeyEvent.KEYCODE_DPAD_RIGHT,
            "pageup" to KeyEvent.KEYCODE_PAGE_UP, "pagedown" to KeyEvent.KEYCODE_PAGE_DOWN,
        )
    }
}
