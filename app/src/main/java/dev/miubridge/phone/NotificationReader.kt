package dev.miubridge.phone

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * The notifications the phone shows, as the owner granted (Settings → notification access). Each one
 * posted goes into [NotificationQueue], kept on disk until an agent has read it with phone_notifications.
 * Removals are not recorded.
 */
class NotificationReader : NotificationListenerService() {
    override fun onListenerConnected() {
        // Posted while we were not listening (the app was restarted or updated): the ones still showing.
        runCatching { NotificationQueue.get(this).caughtUp(this, activeNotifications.orEmpty().toList()) }
            .onFailure { Log.w(TAG, "catching up failed: ${it.javaClass.simpleName}") }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        runCatching { NotificationQueue.get(this).posted(this, sbn) }
            .onFailure { Log.w(TAG, "a notification was not recorded: ${it.javaClass.simpleName}") }
    }

    companion object {
        private const val TAG = "MiuNotifications"

        fun granted(context: Context): Boolean {
            val me = ComponentName(context, NotificationReader::class.java).flattenToString()
            return Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty().split(":").any { it == me }
        }
    }
}

/**
 * Notifications waiting to be read, in the order they were posted, numbered by `seq`. The reader says
 * how far it has read (`after`); what it has read is then dropped. Kept in a file, so nothing waiting is
 * lost when the phone restarts or the reader is away.
 *
 * Rules (facts about the notification, never about what it says or which app posted it):
 *  - Our own notifications are left out (they are about this bridge itself).
 *  - A group summary is left out: it repeats the notifications it groups, which come on their own.
 *  - One with neither title nor text has nothing to read.
 *  - The same notification (same key) posted again with the same title and text is left out: a progress
 *    bar moving, a re-alert, or a re-post after the app restarts.
 *  - The same notification posted again with new words replaces the one still waiting, so the reader gets
 *    its latest words once; it is marked `update`.
 *  - One notification is given at most once a minute: what is updated faster than that (a download, a ride,
 *    a timer) is held until its minute is up, and its latest words are given then.
 *  - At most [CAP] wait; past that the oldest go, counted in `dropped`.
 */
class NotificationQueue private constructor(private val file: File) {
    data class Item(
        val seq: Long, val key: String, val pkg: String, val app: String, val title: String, val text: String,
        val postedAt: Long, val update: Boolean, val ongoing: Boolean, val readyAt: Long,
    )

    private var boot = ""
    private var seq = 0L
    private var lastPost = 0L
    private var dropped = 0L
    private val items = ArrayList<Item>()
    /** key → [hash of title and text, when it was last given a turn]. */
    private val seen = object : LinkedHashMap<String, Pair<Int, Long>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Int, Long>>) = size > SEEN
    }
    private val changed = MutableStateFlow(0L)

    init { load() }

    @Synchronized
    fun caughtUp(context: Context, active: List<StatusBarNotification>) {
        if (lastPost == 0L) { lastPost = System.currentTimeMillis(); save(); return } // first time: what is already showing is old
        active.filter { it.postTime > lastPost }.sortedBy { it.postTime }.forEach { posted(context, it) }
    }

    @Synchronized
    fun posted(context: Context, sbn: StatusBarNotification) {
        val n = sbn.notification ?: return
        if (sbn.postTime > lastPost) lastPost = sbn.postTime
        if (sbn.packageName == context.packageName || n.flags and Notification.FLAG_GROUP_SUMMARY != 0) { save(); return }
        val ex = n.extras
        val title = (ex.getCharSequence(Notification.EXTRA_TITLE_BIG) ?: ex.getCharSequence(Notification.EXTRA_TITLE))?.toString().orEmpty().trim()
        val text = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString("\n") { it.toString() }?.trim().orEmpty()
        if (title.isEmpty() && text.isEmpty()) { save(); return }
        val hash = (title + "\n" + text).hashCode()
        val prior = seen[sbn.key]
        if (prior?.first == hash) { save(); return }
        val now = System.currentTimeMillis()
        val readyAt = if (prior != null && now - prior.second < MIN_GAP_MS) prior.second + MIN_GAP_MS else now
        items.removeAll { it.key == sbn.key }
        val app = runCatching { context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(sbn.packageName, 0)).toString() }
            .getOrDefault(sbn.packageName)
        items += Item(++seq, sbn.key, sbn.packageName, app, title.take(MAX_CHARS), text.take(MAX_CHARS), sbn.postTime,
            update = prior != null, ongoing = n.flags and Notification.FLAG_ONGOING_EVENT != 0, readyAt = readyAt)
        seen[sbn.key] = hash to readyAt
        while (items.size > CAP) { items.removeAt(0); dropped++ }
        save()
        changed.value = seq
    }

    /**
     * What is waiting after [after], waiting up to [waitMs] for something if nothing is. A reader whose
     * [readerBoot] is not this queue's (the app's data was cleared) starts again from the beginning.
     */
    suspend fun take(context: Context, after: Long, readerBoot: String, waitMs: Long): JSONObject {
        val deadline = System.currentTimeMillis() + waitMs
        while (true) {
            val (out, nextReady) = synchronized(this) {
                val from = if (readerBoot == boot) after else 0L
                if (items.removeAll { it.seq <= from }) save()
                val now = System.currentTimeMillis()
                items.filter { it.readyAt <= now }.take(BATCH) to items.filter { it.readyAt > now }.minOfOrNull { it.readyAt }
            }
            val left = deadline - System.currentTimeMillis()
            if (out.isNotEmpty() || left <= 0) return synchronized(this) {
                JSONObject().put("boot", boot).put("access", NotificationReader.granted(context)).put("dropped", dropped)
                    .put("held", items.count { it.readyAt > System.currentTimeMillis() })
                    .put("notifications", JSONArray().apply {
                        out.forEach {
                            put(JSONObject().put("seq", it.seq).put("package", it.pkg).put("app", it.app).put("title", it.title).put("text", it.text)
                                .put("posted_at", it.postedAt).put("update", it.update).put("ongoing", it.ongoing))
                        }
                    })
            }
            val seen = changed.value
            val wake = minOf(left, (nextReady ?: Long.MAX_VALUE) - System.currentTimeMillis()).coerceAtLeast(50)
            withTimeoutOrNull(wake) { changed.first { it != seen } }
        }
    }

    private fun load() {
        val j = runCatching { JSONObject(file.readText()) }.getOrNull()
        if (j == null) { boot = UUID.randomUUID().toString().take(8); return }
        boot = j.optString("boot").ifEmpty { UUID.randomUUID().toString().take(8) }
        seq = j.optLong("seq"); lastPost = j.optLong("last_post"); dropped = j.optLong("dropped")
        j.optJSONArray("items")?.let { a ->
            for (i in 0 until a.length()) a.getJSONObject(i).run {
                items += Item(getLong("seq"), getString("key"), getString("package"), getString("app"), getString("title"), getString("text"),
                    getLong("posted_at"), getBoolean("update"), getBoolean("ongoing"), getLong("ready_at"))
            }
        }
        j.optJSONObject("seen")?.let { s -> s.keys().forEach { k -> s.getJSONArray(k).let { seen[k] = it.getInt(0) to it.getLong(1) } } }
    }

    private fun save() {
        val j = JSONObject().put("boot", boot).put("seq", seq).put("last_post", lastPost).put("dropped", dropped)
            .put("items", JSONArray().apply {
                items.forEach {
                    put(JSONObject().put("seq", it.seq).put("key", it.key).put("package", it.pkg).put("app", it.app).put("title", it.title)
                        .put("text", it.text).put("posted_at", it.postedAt).put("update", it.update).put("ongoing", it.ongoing).put("ready_at", it.readyAt))
                }
            })
            .put("seen", JSONObject().apply { seen.forEach { (k, v) -> put(k, JSONArray().put(v.first).put(v.second)) } })
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(j.toString())
        tmp.renameTo(file)
    }

    companion object {
        const val CAP = 500
        const val BATCH = 50
        const val MAX_CHARS = 1000
        const val MIN_GAP_MS = 60_000L
        const val SEEN = 2000
        @Volatile private var instance: NotificationQueue? = null
        fun get(context: Context): NotificationQueue = instance ?: synchronized(this) {
            instance ?: NotificationQueue(File(context.applicationContext.filesDir, "notifications.json")).also { instance = it }
        }
    }
}
