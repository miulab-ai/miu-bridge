package dev.miubridge.helper

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The sound of the apps on the background display, taken away from the phone's speaker and given to
 * whoever listens here (the hand-off video, a recording).
 *
 * An audio policy (the mechanism behind Android's playback capture, which the shell user may
 * register) loops back everything those apps play, matched by their uid, and renders none of it:
 * so an app the agent uses is silent on the phone whatever its volume, and its sound can still be
 * heard over a hand-off link or recorded. What one consumer misses the others still get; when
 * nobody listens the sound is read and dropped, so the apps never stall on a full pipe.
 *
 * Matched by uid, not by display: an app that is also open on the owner's own screen is left out,
 * or the owner would lose its sound. Apps that refuse capture (android:allowAudioPlaybackCapture
 * false) stay silent and are not heard here either; only privileged capture (16 kHz at most)
 * would take them.
 */
internal class AppAudio {
    /** PCM, 16-bit little-endian, [RATE] Hz, [CHANNELS] channels interleaved; [timeUs] of the first frame. */
    fun interface Listener {
        fun pcm(data: ByteArray, size: Int, timeUs: Long)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    private var uids: Set<Int> = emptySet()
    private var policy: Any? = null
    private var manager: AudioManager? = null
    private var reader: Thread? = null
    @Volatile private var record: AudioRecord? = null

    /** Whether sound is being taken at all (false on a phone that refuses the policy). */
    val taking: Boolean get() = record != null

    /** Takes the sound of [packages] (and only theirs) from now on. */
    @Synchronized
    fun follow(packages: Collection<String>) {
        val next = packages.mapNotNull { uidOf(it) }.filter { it >= FIRST_APP_UID }.toSet()
        if (next == uids) return
        stop()
        uids = next
        if (next.isEmpty()) return
        runCatching { start(next) }
            .onSuccess { Log.i(HelperMain.TAG, "audio: taking the sound of uids $next off the speaker") }
            .onFailure {
                Log.w(HelperMain.TAG, "audio: cannot take the apps' sound: ${(it as? java.lang.reflect.InvocationTargetException)?.targetException ?: it}")
                stop()
            }
    }

    /** Adds [l] until the returned function is called. */
    fun listen(l: Listener): () -> Unit {
        listeners.add(l)
        return { listeners.remove(l) }
    }

    @Synchronized
    fun release() {
        stop()
        uids = emptySet()
    }

    private fun start(uids: Set<Int>) {
        val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
        val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val ruleBuilder = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder").getConstructor().newInstance()
        val addRule = ruleBuilder.javaClass.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
        for (uid in uids) addRule.invoke(ruleBuilder, RULE_MATCH_UID, Integer.valueOf(uid))
        val rule = ruleBuilder.javaClass.getMethod("build").invoke(ruleBuilder)
        val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
        val mixBuilder = Class.forName("android.media.audiopolicy.AudioMix\$Builder").getConstructor(ruleClass).newInstance(rule)
        mixBuilder.javaClass.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, format)
        mixBuilder.javaClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mixBuilder, ROUTE_FLAG_LOOP_BACK)
        val mix = mixBuilder.javaClass.getMethod("build").invoke(mixBuilder)
        val context = AudioContext()
        val policyBuilder = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder").getConstructor(Context::class.java).newInstance(context)
        policyBuilder.javaClass.getMethod("addMix", mixClass).invoke(policyBuilder, mix)
        val p = policyBuilder.javaClass.getMethod("build").invoke(policyBuilder)
        val am = AudioManager::class.java.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }.newInstance(context)
        val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
        val res = AudioManager::class.java.getMethod("registerAudioPolicy", policyClass).invoke(am, p) as Int
        if (res != 0) throw IllegalStateException("registerAudioPolicy returned $res")
        policy = p
        manager = am
        val r = p.javaClass.getMethod("createAudioRecordSink", mixClass).invoke(p, mix) as AudioRecord
        r.startRecording()
        record = r
        reader = Thread({ drain(r) }, "pb-audio").apply { start() }
    }

    private fun drain(r: AudioRecord) {
        val buf = ByteArray(CHUNK_BYTES)
        var frames = 0L
        val startUs = System.nanoTime() / 1000 // the clock video frames from a Surface carry
        while (record === r) {
            val n = r.read(buf, 0, buf.size)
            if (n <= 0) {
                if (n < 0) break
                continue
            }
            val timeUs = startUs + frames * 1_000_000 / RATE
            frames += n / (2 * CHANNELS)
            for (l in listeners) runCatching { l.pcm(buf, n, timeUs) }
        }
    }

    private fun stop() {
        val r = record
        record = null
        r?.let { runCatching { it.stop() }; runCatching { it.release() } }
        reader?.let { runCatching { it.join(500) } }
        reader = null
        val p = policy
        val am = manager
        policy = null
        manager = null
        if (p != null && am != null) runCatching {
            AudioManager::class.java.getMethod("unregisterAudioPolicy", Class.forName("android.media.audiopolicy.AudioPolicy")).invoke(am, p)
        }
    }

    /** What AudioManager and AudioPolicy ask of a context, beyond [ShellContext]. */
    private class AudioContext : ShellContext() {
        override fun getDeviceId(): Int = 0
        override fun createDeviceContext(deviceId: Int): Context = this
        override fun getSystemService(name: String): Any? = null
        // AudioPolicy checks MODIFY_AUDIO_ROUTING on its context; the shell user holds it, and the
        // audio service checks again when the policy is registered.
        override fun checkCallingOrSelfPermission(permission: String): Int = PackageManager.PERMISSION_GRANTED
    }

    companion object {
        const val RATE = 48_000
        const val CHANNELS = 2
        /** 20 ms: one Opus frame. */
        const val CHUNK_BYTES = RATE / 50 * CHANNELS * 2
        private const val RULE_MATCH_UID = 4
        private const val ROUTE_FLAG_LOOP_BACK = 2
        private const val FIRST_APP_UID = 10_000
    }
}
