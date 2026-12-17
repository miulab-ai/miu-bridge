package dev.miubridge.server

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatesTest {
    @Test fun laterVersionsAreNewer() {
        assertTrue(Updates.isNewer("0.2.0", "0.1.0"))
        assertTrue(Updates.isNewer("v0.1.1", "0.1.0"))
        assertTrue(Updates.isNewer("0.10.0", "0.9.5"))
        assertTrue(Updates.isNewer("1.0", "0.9.9"))
        assertTrue(Updates.isNewer("0.1.0.1", "0.1.0"))
    }

    @Test fun sameOrEarlierVersionsAreNot() {
        assertFalse(Updates.isNewer("0.1.0", "0.1.0"))
        assertFalse(Updates.isNewer("0.1", "0.1.0"))
        assertFalse(Updates.isNewer("0.0.9", "0.1.0"))
        assertFalse(Updates.isNewer("0.1.0-beta", "0.1.0"))
    }

    @Test fun unreadableVersionsAreNot() {
        assertFalse(Updates.isNewer("", "0.1.0"))
        assertFalse(Updates.isNewer("latest", "0.1.0"))
        assertFalse(Updates.isNewer("1.x", "0.1.0"))
    }

    private val sha = "ec32ae2495a3a4ca7ab8f499432ffb75439c47c5d0a8c0a3ee78281c8c8c6218"

    @Test fun theApkOnGithubWithADigestIsPicked() {
        val assets = JSONArray("""[
            {"name":"notes.txt","browser_download_url":"https://github.com/o/r/releases/download/v1/notes.txt","digest":"sha256:$sha"},
            {"name":"app.apk","browser_download_url":"https://github.com/o/r/releases/download/v1/app.apk","digest":"sha256:${sha.uppercase()}"}
        ]""")
        assertEquals("https://github.com/o/r/releases/download/v1/app.apk" to sha, Updates.apkOf(assets))
    }

    @Test fun anApkWithoutADigestOrOffGithubIsNot() {
        assertNull(Updates.apkOf(JSONArray("""[{"name":"app.apk","browser_download_url":"https://github.com/o/r/app.apk"}]""")))
        assertNull(Updates.apkOf(JSONArray("""[{"name":"app.apk","browser_download_url":"https://example.com/app.apk","digest":"sha256:$sha"}]""")))
        assertNull(Updates.apkOf(JSONArray("""[{"name":"app.apk","browser_download_url":"https://github.com/o/r/app.apk","digest":"md5:abc"}]""")))
        assertNull(Updates.apkOf(null))
    }

    @Test fun trustedMirrorManifestIsParsedAndUntrustedIsRejected() {
        val ok = Updates.parseMirror(
            org.json.JSONObject("""{"version":"v0.2.27","apk":"https://api.miulab.ai/dl/miu-bridge/miu-bridge-0.2.27.apk","sha256":"sha256:${sha.uppercase()}"}""")
        )
        assertEquals("0.2.27", ok?.version)
        assertEquals("https://api.miulab.ai/dl/miu-bridge/miu-bridge-0.2.27.apk", ok?.apk)
        assertEquals(sha, ok?.sha256)
        assertEquals("https://miulab.ai/download/", ok?.page)

        assertNull(Updates.parseMirror(org.json.JSONObject("""{"version":"0.2.27","apk":"https://evil.example/a.apk","sha256":"$sha"}""")))
        assertNull(Updates.parseMirror(org.json.JSONObject("""{"version":"0.2.27","apk":"https://api.miulab.ai/dl/a.apk","sha256":"bad"}""")))
        assertNull(Updates.parseMirror(org.json.JSONObject("""{"version":"0.2.27","apk":"https://api.miulab.ai/dl/a.apk","sha256":"$sha","page":"https://evil.example/"}""")))
    }
}
