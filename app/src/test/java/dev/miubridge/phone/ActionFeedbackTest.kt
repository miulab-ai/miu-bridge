package dev.miubridge.phone

import dev.miubridge.helper.FrameCheck
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionFeedbackTest {
    @Test
    fun frameCheckDetectsAllBlackAndIgnoresDarkModeUi() {
        val solidBlack = FrameCheck.inspect(720, 1600) { _, _ -> 0xff000000.toInt() }
        assertTrue(solidBlack.black)

        val nearBlack = FrameCheck.inspect(720, 1600) { _, _ -> 0xff080808.toInt() }
        assertTrue(nearBlack.black)

        // Dark-mode app with a single visible bright icon/button is NOT black.
        val darkMode = FrameCheck.inspect(720, 1600) { x, y ->
            if (x in 300..420 && y in 700..820) 0xffdddddd.toInt() else 0xff050505.toInt()
        }
        assertFalse(darkMode.black)
    }

    @Test
    fun frameCheckFingerprintIgnoresStatusBarAndDetectsBodyChanges() {
        val base = FrameCheck.inspect(720, 1600) { _, y ->
            if (y < 90) 0xff111111.toInt() else 0xffffffff.toInt()
        }
        // Status-bar clock tick (top 8% = y < 128) does not alter the app-body fingerprint.
        val statusBarChanged = FrameCheck.inspect(720, 1600) { _, y ->
            if (y < 90) 0xffcccccc.toInt() else 0xffffffff.toInt()
        }
        assertEquals(base.fingerprint, statusBarChanged.fingerprint)

        // Small UI change inside the app body (e.g. text typed in a search box) changes fingerprint.
        val bodyChanged = FrameCheck.inspect(720, 1600) { x, y ->
            if (x in 120..260 && y in 200..260) 0xff222222.toInt() else 0xffffffff.toInt()
        }
        assertNotEquals(base.fingerprint, bodyChanged.fingerprint)
    }

    @Test
    fun actionNoticeDistinguishesLockedPermissionDialogFromOrdinaryNoChange() {
        // Changed screen -> no notice.
        assertNull(PhoneController.evaluateActionNotice(true, displayId = 5, locked = true, afterPackage = "com.android.permissioncontroller"))
        assertNull(PhoneController.evaluateActionNotice(null, displayId = 5, locked = true, afterPackage = "com.android.permissioncontroller"))

        // Locked background tap on OS permission dialog -> specific unlock notice.
        val perm = PhoneController.evaluateActionNotice(false, displayId = 5, locked = true, afterPackage = "com.android.permissioncontroller")
        assertTrue("expected permission/unlock notice, got: $perm", perm != null && "permission dialog" in perm && "unlocked" in perm)

        // Same dialog on MIUI permission package.
        val miuiPerm = PhoneController.evaluateActionNotice(false, displayId = 5, locked = true, afterPackage = "com.lbe.security.miui")
        assertTrue(miuiPerm != null && "permission dialog" in miuiPerm)

        // Unlocked or regular app -> plain no-change notice.
        val unlockedPerm = PhoneController.evaluateActionNotice(false, displayId = 5, locked = false, afterPackage = "com.android.permissioncontroller")
        assertEquals("The screen did not change after this action.", unlockedPerm)

        val regularApp = PhoneController.evaluateActionNotice(false, displayId = 5, locked = true, afterPackage = "com.xingin.xhs")
        assertEquals("The screen did not change after this action.", regularApp)
    }

    @Test
    fun typeEffectVerifiesReadbackAndReportsSilentFailure() {
        val ok = PhoneController.evaluateTypeEffect(
            requested = "湘菜",
            beforeText = "",
            afterText = "湘菜",
            isPassword = false,
            beforeTree = "a",
            beforeUnreadable = false,
            afterTree = "b",
            afterUnreadable = false,
        )
        assertEquals(true, ok.verified)
        assertEquals(true, ok.changed)
        assertNull(ok.notice)

        val silentlyDropped = PhoneController.evaluateTypeEffect(
            requested = "湘菜",
            beforeText = "",
            afterText = "",
            isPassword = false,
            beforeTree = "same",
            beforeUnreadable = false,
            afterTree = "same",
            afterUnreadable = false,
        )
        assertEquals(false, silentlyDropped.verified)
        assertEquals(false, silentlyDropped.changed)
        assertTrue(silentlyDropped.notice != null && "still empty" in silentlyDropped.notice!!)

        val truncated = PhoneController.evaluateTypeEffect(
            requested = "1234567890",
            beforeText = "",
            afterText = "123456",
            isPassword = false,
            beforeTree = "a",
            beforeUnreadable = false,
            afterTree = "b",
            afterUnreadable = false,
        )
        assertEquals(false, truncated.verified)
        assertEquals(true, truncated.changed)
        assertTrue(truncated.notice != null && "123456" in truncated.notice!!)

        // Password fields are never read back.
        val pwd = PhoneController.evaluateTypeEffect(
            requested = "secret",
            beforeText = null,
            afterText = null,
            isPassword = true,
            beforeTree = "a",
            beforeUnreadable = false,
            afterTree = "b",
            afterUnreadable = false,
        )
        assertNull(pwd.verified)
        assertEquals(true, pwd.changed)
        assertNull(pwd.notice)

        // Detached node when screen navigated (e.g. auto-submit) is not flagged as failed.
        val navigated = PhoneController.evaluateTypeEffect(
            requested = "query",
            beforeText = "",
            afterText = null,
            isPassword = false,
            beforeTree = "search_page",
            beforeUnreadable = false,
            afterTree = "results_page",
            afterUnreadable = false,
        )
        assertNull(navigated.verified)
        assertEquals(true, navigated.changed)
        assertNull(navigated.notice)
    }

    @Test
    fun compareTreesDefersEmptyCanvasScreensToFrameHash() {
        val empty1 = UiSnapshot("display #1 · app me.ele", "me.ele", emptyMap(), unreadable = false)
        val empty2 = UiSnapshot("display #1 · app me.ele", "me.ele", emptyMap(), unreadable = false)
        assertNull(PhoneController.compareTrees(empty1, empty2))

        val rich = UiSnapshot("display #1 · app me.ele\n[e1] button \"外卖\" @100,100", "me.ele", mapOf("e1" to UiRef(100, 100, null)))
        assertEquals(true, PhoneController.compareTrees(rich, empty2))
        assertEquals(true, PhoneController.compareTrees(empty1, rich))
        assertEquals(false, PhoneController.compareTrees(rich, rich))
    }

    @Test
    fun appendNoticeDeduplicatesAndConcatenates() {
        val payload = JSONObject()
        PhoneController.appendNotice(payload, "first")
        PhoneController.appendNotice(payload, "first")
        PhoneController.appendNotice(payload, "second")
        assertEquals("first\nsecond", payload.getString("notice"))
    }
}
