package dev.miubridge.server

import android.content.Context
import dev.miubridge.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Tells the owner when a newer release exists, and fetches it for them. At most once a day it checks
 * the direct mirror ([BuildConfig.UPDATES_MIRROR_URL]) and falls back to GitHub Releases for
 * [BuildConfig.RELEASES_REPO]. Downloads support HTTP Range resume + automatic retries and verify
 * the SHA-256 digest before handing the APK to Android's [Installer].
 */
class Updates(context: Context) {
    /** [apk] and [sha256] are null when the release has no APK this app can check. */
    class Release(val version: String, val page: String, val apk: String? = null, val sha256: String? = null)

    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    private val cache = context.cacheDir

    /** The newer release, if there is one; null when up to date or when it could not be found out. */
    suspend fun newer(now: Long = System.currentTimeMillis()): Release? {
        if (BuildConfig.RELEASES_REPO.isEmpty() && BuildConfig.UPDATES_MIRROR_URL.isEmpty()) return null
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
     * Downloads [release]'s APK into the cache with HTTP Range resume and automatic retries,
     * reporting progress from 0 to 1, and returns it once its SHA-256 matches the release's digest.
     */
    suspend fun download(release: Release, onProgress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        val url = release.apk ?: error("no APK")
        val expected = release.sha256 ?: error("no digest")
        val dir = File(cache, "update").apply { mkdirs() }
        val finalFile = File(dir, "miu-bridge-${release.version}.apk")
        val partFile = File(dir, "miu-bridge-${release.version}.apk.part")
        // Clean up unrelated stale files, but keep this version's .part so retries can resume.
        dir.listFiles()?.forEach { f -> if (f != partFile && f != finalFile) f.deleteRecursively() }
        if (finalFile.isFile && sha256Of(finalFile).equals(expected, ignoreCase = true)) {
            onProgress(1f)
            return@withContext finalFile
        }
        finalFile.delete()

        var lastError: IOException? = null
        for (attempt in 1..MAX_DOWNLOAD_ATTEMPTS) {
            try {
                downloadOnce(url, partFile, onProgress)
                lastError = null
                break
            } catch (e: IOException) {
                lastError = e
                if (attempt < MAX_DOWNLOAD_ATTEMPTS) delay(1_500L * attempt)
            }
        }
        if (lastError != null) throw lastError

        val actual = sha256Of(partFile)
        if (!actual.equals(expected, ignoreCase = true)) {
            partFile.delete()
            throw IOException("checksum mismatch")
        }
        if (!partFile.renameTo(finalFile)) {
            partFile.copyTo(finalFile, overwrite = true)
            partFile.delete()
        }
        finalFile
    }

    private fun downloadOnce(url: String, partFile: File, onProgress: (Float) -> Unit) {
        val existing = if (partFile.isFile) partFile.length() else 0L
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", "miu-bridge/${BuildConfig.VERSION_NAME}")
        if (existing > 0L) builder.header("Range", "bytes=$existing-")
        http.newCall(builder.build()).execute().use { response ->
            if (response.code == 416 && existing > 0L) {
                // Local .part is larger than or past the remote file; reset and let retry fetch fresh.
                partFile.delete()
                throw IOException("HTTP 416 range reset")
            }
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("empty response")
            val resuming = response.code == 206 && existing > 0L
            val offset = if (resuming) existing else 0L
            val contentLen = body.contentLength()
            val total = if (contentLen > 0) offset + contentLen else -1L
            var done = offset
            if (total > 0 && done > 0) onProgress((done.toFloat() / total).coerceIn(0f, 1f))
            body.byteStream().use { input ->
                FileOutputStream(partFile, resuming).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        done += n
                        if (total > 0) onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
            if (total > 0 && done < total) throw IOException("truncated ($done/$total bytes)")
        }
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private suspend fun fetch(): Release? = withContext(Dispatchers.IO) {
        fetchMirror() ?: fetchGithub()
    }

    private fun fetchMirror(): Release? {
        val mirror = BuildConfig.UPDATES_MIRROR_URL
        if (mirror.isEmpty()) return null
        return runCatching {
            val request = Request.Builder()
                .url(mirror)
                .header("Accept", "application/json")
                .header("User-Agent", "miu-bridge/${BuildConfig.VERSION_NAME}")
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                parseMirror(JSONObject(response.body?.string().orEmpty()))
            }
        }.getOrNull()
    }

    private fun fetchGithub(): Release? {
        if (BuildConfig.RELEASES_REPO.isEmpty()) return null
        return runCatching {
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
        private const val MAX_DOWNLOAD_ATTEMPTS = 3
        private val TRUSTED_DOWNLOAD_PREFIXES = listOf(
            "https://api.miulab.ai/",
            "https://phone.jinshang.ai/",
            "https://hk.jinshang.ai/",
            "https://github.com/",
        )
        private val TRUSTED_PAGE_PREFIXES = listOf(
            "https://miulab.ai/",
            "https://github.com/",
        )

        /** Parses a mirror manifest `{ version, apk, sha256, page? }`, accepting only trusted HTTPS hosts. */
        fun parseMirror(json: JSONObject?): Release? {
            if (json == null) return null
            val version = json.optString("version").trim().removePrefix("v")
            val apk = json.optString("apk").trim()
            val sha = json.optString("sha256").trim().removePrefix("sha256:").lowercase()
            val page = json.optString("page").trim().ifEmpty { "https://miulab.ai/download/" }
            if (version.isEmpty() || parts(version) == null) return null
            if (!TRUSTED_PAGE_PREFIXES.any { page.startsWith(it) }) return null
            val validApk = apk.endsWith(".apk") &&
                TRUSTED_DOWNLOAD_PREFIXES.any { apk.startsWith(it) } &&
                sha.matches(Regex("[0-9a-f]{64}"))
            return if (validApk) Release(version, page, apk, sha) else null
        }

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
