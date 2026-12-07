package dev.miubridge.server

import android.content.Context
import dev.miubridge.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Tells the owner when a newer release exists, and fetches it for them. At most once a day it asks
 * GitHub for the latest release of [BuildConfig.RELEASES_REPO] and compares its tag with this build's
 * version. When the release carries an APK with a SHA-256 digest, [download] fetches it and checks the
 * digest, and [Installer] asks Android to install it; Android shows its own confirmation and refuses an
 * APK signed by anyone else. A release without one falls back to its page. Nothing about the phone is
 * sent, and a build with an empty `releasesRepo` never asks.
 */
class Updates(context: Context) {
    /** [apk] and [sha256] are null when the release has no APK this app can check. */
    class Release(val version: String, val page: String, val apk: String? = null, val sha256: String? = null)

    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val http = OkHttpClient()
    private val cache = context.cacheDir

    /** The newer release, if there is one; null when up to date or when it could not be found out. */
    suspend fun newer(now: Long = System.currentTimeMillis()): Release? {
        if (BuildConfig.RELEASES_REPO.isEmpty()) return null
        if (now - prefs.getLong("checked_at", 0) >= CHECK_EVERY_MS) fetch()?.let {
            prefs.edit().putLong("checked_at", now).putString("version", it.version).putString("page", it.page)
                .putString("apk", it.apk).putString("sha256", it.sha256).apply()
        }
        val version = prefs.getString("version", null) ?: return null
        val page = prefs.getString("page", null) ?: return null
        val release = Release(version, page, prefs.getString("apk", null), prefs.getString("sha256", null))
        return if (isNewer(version, BuildConfig.VERSION_NAME)) release else null
    }

    /**
     * Downloads [release]'s APK into the cache, reporting progress from 0 to 1, and returns it once its
     * SHA-256 matches the release's digest. Throws when the download fails or the file does not match.
     */
    suspend fun download(release: Release, onProgress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        val url = release.apk ?: error("no APK")
        val expected = release.sha256 ?: error("no digest")
        val dir = File(cache, "update").apply { deleteRecursively(); mkdirs() }
        val file = File(dir, "miu-bridge-${release.version}.apk")
        val digest = MessageDigest.getInstance("SHA-256")
        val request = Request.Builder().url(url).header("User-Agent", "miu-bridge/${BuildConfig.VERSION_NAME}").build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("empty response")
            val total = body.contentLength()
            var done = 0L
            body.byteStream().use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        done += n
                        if (total > 0) onProgress(done.toFloat() / total)
                    }
                }
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(expected, ignoreCase = true)) {
            file.delete()
            throw IOException("checksum mismatch")
        }
        file
    }

    private suspend fun fetch(): Release? = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder()
                .url("https://api.github.com/repos/${BuildConfig.RELEASES_REPO}/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "miu-bridge/${BuildConfig.VERSION_NAME}")
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val json = JSONObject(response.body?.string().orEmpty())
                val page = json.optString("html_url")
                val version = json.optString("tag_name").removePrefix("v")
                // Only a page on GitHub is ever opened, whatever the answer says.
                if (version.isEmpty() || !page.startsWith("https://github.com/")) null
                else apkOf(json.optJSONArray("assets")).let { Release(version, page, it?.first, it?.second) }
            }
        }.getOrNull()
    }

    companion object {
        private const val CHECK_EVERY_MS = 24 * 60 * 60 * 1000L

        /** The (URL, SHA-256) of the release's APK, when one is on GitHub with a SHA-256 digest. */
        fun apkOf(assets: JSONArray?): Pair<String, String>? {
            if (assets == null) return null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val url = asset.optString("browser_download_url")
                val sha = asset.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")
                if (asset.optString("name").endsWith(".apk") && url.startsWith("https://github.com/") &&
                    sha != null && sha.matches(Regex("[0-9a-fA-F]{64}"))
                ) return url to sha.lowercase()
            }
            return null
        }

        /** Whether [latest] is a later version than [current]; both are dotted numbers, "v" allowed. */
        fun isNewer(latest: String, current: String): Boolean {
            val a = parts(latest) ?: return false
            val b = parts(current) ?: return false
            for (i in 0 until maxOf(a.size, b.size)) {
                val x = a.getOrElse(i) { 0 }
                val y = b.getOrElse(i) { 0 }
                if (x != y) return x > y
            }
            return false
        }

        private fun parts(version: String): List<Int>? {
            val numbers = version.trim().removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() }
            return if (numbers.any { it == null }) null else numbers.filterNotNull()
        }
    }
}
