package dev.miubridge.helper

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A recording of the background display for the agent: its picture (H.264) with the sound of the
 * apps on it (AAC, see AppAudio), or the sound alone, as an .mp4 / .m4a file, returned whole. It
 * runs beside a hand-off video, which goes on as before.
 */
internal class Recorder(private val screen: VirtualScreen, private val audio: AppAudio) {
    class Take(val bytes: ByteArray, val mime: String, val seconds: Double, val sound: Boolean)

    fun record(seconds: Int, video: Boolean): Take {
        val withSound = audio.taking
        if (!video && !withSound) {
            throw HelperFailure(
                "no sound can be taken from the background display: no app is open on it, or the app is also open on the " +
                    "owner's own screen, or this phone refused to take apps' sound. Open the app on the background display first.",
            )
        }
        val file = File("/data/local/tmp/miubridge-take-${android.os.Process.myPid()}.${if (video) "mp4" else "m4a"}")
        file.delete()
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val pcm = ArrayBlockingQueue<Pair<ByteArray, Long>>(200)
        var unlisten: () -> Unit = {}
        var sound: MediaCodec? = null
        var picture: MediaCodec? = null
        var hook: ((android.media.Image) -> Unit)? = null
        var started = false
        try {
            if (withSound) {
                val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AppAudio.RATE, AppAudio.CHANNELS).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AppAudio.CHUNK_BYTES * 4)
                }
                sound = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                    configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
                unlisten = audio.listen { data, size, timeUs -> pcm.offer(data.copyOf(size) to timeUs) }
            }
            if (video) {
                if (screen.displayId <= 0) throw HelperFailure("background display not created")
                val scale = minOf(1.0, MAX_SIDE.toDouble() / maxOf(screen.width, screen.height))
                val vw = maxOf(16, Math.round(screen.width * scale / 16).toInt() * 16)
                val vh = maxOf(16, Math.round(screen.height * scale / 16).toInt() * 16)
                val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, vw, vh).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, 1_500_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                    setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
                }
                val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surface = c.createInputSurface()
                c.start()
                picture = c
                val painter = Cast.Painter(surface, vw, vh)
                val h: (android.media.Image) -> Unit = { painter.draw(it) }
                hook = h
                screen.startCast(FPS, h)
            }

            // Muxing starts once every track has said its format; what comes before waits here.
            val base = System.nanoTime() / 1000
            val end = base + seconds * 1_000_000L
            var videoTrack = -1
            var soundTrack = -1
            val waiting = ArrayList<Triple<Boolean, ByteArray, MediaCodec.BufferInfo>>()
            val info = MediaCodec.BufferInfo()
            fun ready() = (picture == null || videoTrack >= 0) && (sound == null || soundTrack >= 0)
            fun write(isVideo: Boolean, data: ByteBuffer, i: MediaCodec.BufferInfo) {
                val at = i.presentationTimeUs - base
                if (at < 0) return
                val copy = MediaCodec.BufferInfo().apply { set(0, i.size, at, i.flags) }
                val bytes = ByteArray(i.size).also { data.position(i.offset); data.get(it) }
                if (!started) {
                    waiting.add(Triple(isVideo, bytes, copy))
                    return
                }
                muxer.writeSampleData(if (isVideo) videoTrack else soundTrack, ByteBuffer.wrap(bytes), copy)
            }
            fun drain(c: MediaCodec, isVideo: Boolean) {
                while (true) {
                    val o = c.dequeueOutputBuffer(info, 0)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val t = muxer.addTrack(c.outputFormat)
                        if (isVideo) videoTrack = t else soundTrack = t
                        if (ready() && !started) {
                            muxer.start()
                            started = true
                            for ((v, b, i) in waiting) muxer.writeSampleData(if (v) videoTrack else soundTrack, ByteBuffer.wrap(b), i)
                            waiting.clear()
                        }
                        continue
                    }
                    if (o < 0) return
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) write(isVideo, c.getOutputBuffer(o)!!, info)
                    c.releaseOutputBuffer(o, false)
                }
            }
            while (System.nanoTime() / 1000 < end) {
                val s = sound
                if (s != null) {
                    val next = pcm.poll(10, TimeUnit.MILLISECONDS)
                    if (next != null && next.second >= base) {
                        val i = s.dequeueInputBuffer(20_000)
                        if (i >= 0) {
                            val b = s.getInputBuffer(i)!!
                            b.clear()
                            val n = minOf(b.remaining(), next.first.size)
                            b.put(next.first, 0, n)
                            s.queueInputBuffer(i, 0, n, next.second, 0)
                        }
                    }
                    drain(s, false)
                } else {
                    Thread.sleep(10)
                }
                picture?.let { drain(it, true) }
            }
            if (!started) throw HelperFailure("nothing was recorded (the encoders gave nothing in $seconds s)")
            muxer.stop()
            started = false
            val bytes = file.readBytes()
            Log.i(HelperMain.TAG, "recorded ${seconds}s (${if (video) "video" else "sound"}${if (withSound) " with sound" else ""}): ${bytes.size} bytes")
            return Take(bytes, if (video) "video/mp4" else "audio/mp4", seconds.toDouble(), withSound)
        } finally {
            unlisten()
            hook?.let { runCatching { screen.endCast(it) } }
            for (c in listOfNotNull(picture, sound)) {
                runCatching { c.stop() }
                runCatching { c.release() }
            }
            if (started) runCatching { muxer.stop() }
            runCatching { muxer.release() }
            file.delete()
        }
    }

    private companion object {
        const val FPS = 30
        const val MAX_SIDE = 1280
    }
}
