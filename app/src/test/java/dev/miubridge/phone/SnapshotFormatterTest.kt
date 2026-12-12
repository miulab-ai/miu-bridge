package dev.miubridge.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapshotFormatterTest {
    private fun box(l: Int, t: Int, r: Int, b: Int) = UiNode(left = l, top = t, right = r, bottom = b)

    private val tree = box(0, 0, 1080, 2340).copy(
        className = "android.widget.FrameLayout",
        children = listOf(
            box(0, 100, 1080, 300).copy(
                className = "android.widget.LinearLayout",
                clickable = true,
                viewId = "com.android.settings:id/wifi_row",
                children = listOf(
                    box(40, 120, 600, 180).copy(className = "android.widget.TextView", text = "Wi-Fi"),
                    box(40, 200, 600, 260).copy(className = "android.widget.TextView", text = "已连接\nHome"),
                    box(900, 150, 1040, 250).copy(className = "android.widget.Switch", checkable = true, checked = true, clickable = true),
                ),
            ),
            box(0, 400, 1080, 500).copy(className = "android.widget.EditText", editable = true, hint = "搜索", focused = true),
            box(0, 600, 1080, 700).copy(className = "android.widget.TextView", text = "secret", visible = false),
            box(0, 800, 1080, 2340).copy(
                className = "androidx.recyclerview.widget.RecyclerView",
                scrollable = true,
                children = listOf(box(0, 800, 1080, 900).copy(className = "android.widget.TextView", text = "Bluetooth")),
            ),
            box(0, 0, 0, 0).copy(className = "android.view.View", text = "zero-size"),
            box(0, 2200, 1080, 2400).copy(className = "android.widget.Button", text = "确定", enabled = false),
        ),
    )

    @Test
    fun formatsMeaningfulNodes() {
        val snap = SnapshotFormatter.format("display #2 1080x2340", "com.android.settings", listOf(UiWindow("Settings", tree)), 1080, 2340)
        val expected = """
            display #2 1080x2340
            [e1] button "Wi-Fi · 已连接 Home" @540,200 #wifi_row
              [e2] switch @970,200 (checked)
            [e3] input hint="搜索" @540,450 (focused)
            [e4] list @540,1570 (scrollable)
              [e5] text "Bluetooth" @540,850
            [e6] button "确定" @540,2270 (disabled)
        """.trimIndent()
        assertEquals(expected, snap.text)
        assertEquals(6, snap.refs.size)
        assertEquals(UiRef(540, 450, null, role = "input"), snap.refs["e3"])
        // the button is clipped to the display: (2200 + 2340) / 2
        assertEquals(2270, snap.refs["e6"]!!.y)
        assertFalse(snap.text.contains("secret"))
        assertFalse(snap.text.contains("zero-size"))
    }

    @Test
    fun masksPasswordsAndCapsLines() {
        val many = box(0, 0, 100, 100).copy(
            children = List(10) { box(0, it * 10, 100, it * 10 + 10).copy(text = "row $it") } +
                box(0, 0, 100, 10).copy(editable = true, password = true, text = "hunter2"),
        )
        val snap = SnapshotFormatter.format("h", null, listOf(UiWindow(null, many)), 100, 100, maxLines = 3)
        assertEquals(4, snap.text.lines().size - 1) // header + 3 lines + omitted note
        assertTrue(snap.text.endsWith("… 8 more elements omitted; scroll, or use phone_screenshot"))
        val all = SnapshotFormatter.format("h", null, listOf(UiWindow(null, many)), 100, 100)
        assertTrue(all.text.contains("[e11] input \"••••\""))
        assertFalse(all.text.contains("hunter2"))
    }

    @Test
    fun readingTextIsWholeAndButtonsStayShort() {
        val body = "正文".repeat(300) // 600 characters
        val page = box(0, 0, 1080, 2340).copy(
            children = listOf(
                box(0, 0, 1080, 800).copy(className = "android.widget.TextView", text = body),
                box(0, 800, 1080, 900).copy(className = "android.widget.Button", clickable = true, text = body),
                box(0, 900, 1080, 1000).copy(
                    clickable = true,
                    children = listOf(box(0, 900, 1080, 1000).copy(className = "android.widget.TextView", text = body)),
                ),
            ),
        )
        val lines = SnapshotFormatter.format("h", null, listOf(UiWindow(null, page)), 1080, 2340).text.lines()
        assertTrue(lines[1].contains(body))
        assertTrue(lines[2].contains("正文".repeat(39) + "正…\""))
        assertTrue(lines[3].contains("正文".repeat(39) + "正…\""))
        assertEquals(4, lines.size)

        // One screen gives at most about 12 000 characters of such text; past that, paragraphs are cut short again.
        val long = "字".repeat(3900)
        val wall = box(0, 0, 1080, 2340).copy(
            children = List(6) { box(0, it * 100, 1080, it * 100 + 100).copy(className = "android.widget.TextView", text = long + it) },
        )
        val text = SnapshotFormatter.format("h", null, listOf(UiWindow(null, wall)), 1080, 2340).text
        assertTrue(text.length in 11_000..13_500)
        assertTrue(text.lines().last().endsWith("…\" @540,550"))
    }

    @Test
    fun spinnerIsBusyButHorizontalSeekbarIsNot() {
        val seekbar = box(0, 0, 1220, 2712).copy(
            children = listOf(box(0, 2600, 1220, 2608).copy(className = "android.widget.ProgressBar")),
        )
        assertFalse(SnapshotFormatter.format("h", "com.video", listOf(UiWindow(null, seekbar)), 1220, 2712).busy)

        val spinner = box(0, 0, 1220, 2712).copy(
            children = listOf(box(560, 1300, 660, 1400).copy(className = "android.widget.ProgressBar")),
        )
        assertTrue(SnapshotFormatter.format("h", "com.app", listOf(UiWindow(null, spinner)), 1220, 2712).busy)
    }

    @Test
    fun verifyNodeAcceptsMatchingAndRejectsRecycledOrMovedDuplicates() {
        val snap = SnapshotFormatter.format("display #2 1080x2340", "com.android.settings", listOf(UiWindow("Settings", tree)), 1080, 2340)
        // e1 is a clickable container with borrowed text from children ("Wi-Fi · 已连接 Home")
        val e1 = snap.refs["e1"]!!
        assertTrue(e1.borrowed)
        val sameRow = tree.children[0].copy(top = 150, bottom = 350) // shifted down 50px
        val verified = SnapshotFormatter.verifyNode(sameRow, e1, 1080, 2340, unique = true)
        assertEquals(250, verified?.y)
        assertEquals("Wi-Fi · 已连接 Home", verified?.name)
        // Non-unique ref that moved must fall back (returns null)
        assertEquals(null, SnapshotFormatter.verifyNode(sameRow, e1, 1080, 2340, unique = false))
        // Recycled row showing another item must be rejected
        val recycled = tree.children[0].copy(
            children = listOf(box(40, 120, 600, 180).copy(className = "android.widget.TextView", text = "蓝牙")),
        )
        assertEquals(null, SnapshotFormatter.verifyNode(recycled, e1, 1080, 2340, unique = true))

        // e6 is a button with its own label ("确定")
        val e6 = snap.refs["e6"]!!
        assertFalse(e6.borrowed)
        val enabledNow = box(0, 2200, 1080, 2400).copy(className = "android.widget.Button", text = "确定", enabled = true)
        val v6 = SnapshotFormatter.verifyNode(enabledNow, e6, 1080, 2340, unique = true)
        assertEquals(true, v6?.enabled)
        assertEquals(2270, v6?.y)
    }

    @Test
    fun emptyDisplaySaysSo() {
        val snap = SnapshotFormatter.format("h", null, emptyList(), 100, 100)
        assertTrue(snap.text.contains("phone_launch"))
    }
}
