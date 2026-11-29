package app.tapir.agent.hand.elements

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScreenElementsTest {
    private fun node(
        cls: String, text: String? = null, desc: String? = null, b: Bounds = Bounds(0, 0, 100, 100),
        clickable: Boolean = false, editable: Boolean = false, password: Boolean = false, hint: String? = null,
        showingHint: Boolean = false, visible: Boolean = true, checkable: Boolean = false, checked: Boolean = false,
        focused: Boolean = false, scrollable: Boolean = false, enabled: Boolean = true,
    ) = RawNode(
        className = cls, text = text, contentDescription = desc, hint = hint, bounds = b, visible = visible,
        isPassword = password, showingHint = showingHint, clickable = clickable, editable = editable,
        scrollable = scrollable, focused = focused, checkable = checkable, checked = checked, enabled = enabled,
    )

    @Test
    fun numbersInReadingOrderAndRenders() {
        val nodes = listOf(
            node("android.widget.Button", "확인", b = Bounds(600, 1000, 900, 1100), clickable = true),
            node("android.widget.EditText", "", hint = "검색", showingHint = true, b = Bounds(0, 200, 1080, 300), editable = true, focused = true),
            node("android.widget.TextView", "Hello   world", b = Bounds(0, 500, 500, 560)),
            node("android.widget.Switch", "Wi-Fi", b = Bounds(0, 700, 1080, 800), clickable = true, checkable = true, checked = true),
        )
        val list = ScreenElementCollector.collect(9, 1080, 2340, nodes)
        assertEquals(
            "screen 1080x2340, 4 elements\n" +
                "1. input \"검색\" (540,250) focused\n" +
                "2. text \"Hello world\" (250,530)\n" +
                "3. switch \"Wi-Fi\" (540,750) checked\n" +
                "4. button \"확인\" (750,1050)",
            list.render(),
        )
        assertEquals("확인", list[4]?.label)
        assertNull(list[5])
    }

    @Test
    fun dropsInvisibleOffscreenUnlabelledAndDuplicates() {
        val nodes = listOf(
            node("android.widget.TextView", "hidden", visible = false),
            node("android.widget.TextView", "off", b = Bounds(2000, 3000, 2100, 3100)),
            node("android.widget.FrameLayout"),
            node("android.widget.Button", "OK", clickable = true),
            node("android.widget.Button", "OK", clickable = true),
        )
        val list = ScreenElementCollector.collect(9, 1080, 2340, nodes)
        assertEquals(1, list.elements.size)
        assertEquals("OK", list.elements[0].label)
    }

    @Test
    fun clipsToDisplayAndLimits() {
        val nodes = (0 until 5).map { node("android.widget.TextView", "row $it", b = Bounds(-50, it * 100, 2000, it * 100 + 50)) }
        val list = ScreenElementCollector.collect(9, 1080, 2340, nodes, maxElements = 3)
        assertEquals(3, list.elements.size)
        assertTrue(list.truncated)
        assertEquals(Bounds(0, 0, 1080, 50), list.elements[0].bounds)
        assertTrue(list.render().contains("(more not shown)"))
    }

    @Test
    fun passwordTextIsNeverExposed() {
        val n = node("android.widget.EditText", "hunter2", editable = true, password = true)
        val list = ScreenElementCollector.collect(9, 1080, 2340, listOf(n))
        assertEquals(ScreenElementCollector.PASSWORD_LABEL, list.elements[0].label)
        assertTrue("hunter2" !in list.render())
    }

    @Test
    fun shortenDoesNotSplitSurrogates() {
        assertEquals("ab…", ScreenElementCollector.shorten("abcdef", 3))
        val emoji = "a😀bc" // a😀bc
        assertEquals("a…", ScreenElementCollector.shorten(emoji, 3))
        assertEquals("abc", ScreenElementCollector.shorten("abc", 3))
    }

    @Test
    fun roles() {
        fun role(cls: String, clickable: Boolean = false) =
            ScreenElementCollector.roleOf(node(cls, clickable = clickable), "x")
        assertEquals(ElementRole.BUTTON, role("android.widget.ImageButton"))
        assertEquals(ElementRole.IMAGE, role("android.widget.ImageView"))
        assertEquals(ElementRole.BUTTON, role("android.widget.ImageView", clickable = true))
        assertEquals(ElementRole.BUTTON, role("android.view.View", clickable = true))
        assertEquals(ElementRole.TEXT, role("android.widget.TextView"))
    }
}

class TextEditTest {
    @Test
    fun insertsAtCursorAndReplacesSelection() {
        assertEquals(TextEdit.Result("안녕 세상", 5, false), TextEdit.insert("안녕", 2, 2, " 세상"))
        assertEquals(TextEdit.Result("a한c", 2, false), TextEdit.insert("abc", 1, 2, "한"))
        assertEquals(TextEdit.Result("a한c", 2, false), TextEdit.insert("abc", 2, 1, "한"))
    }

    @Test
    fun unknownCursorAppendsAndHintIsEmpty() {
        assertEquals(TextEdit.Result("abc한", 4, false), TextEdit.insert("abc", -1, -1, "한"))
        assertEquals(TextEdit.Result("abc한", 4, false), TextEdit.insert("abc", 9, 9, "한"))
        assertEquals(TextEdit.Result("한글", 2, false), TextEdit.insert("검색", 0, 0, "한글", showingHint = true))
        assertEquals(TextEdit.Result("x", 1, false), TextEdit.insert(null, 0, 0, "x"))
    }

    @Test
    fun surrogatePairsStayWhole() {
        val s = "a😀b" // a😀b; index 2 is inside the pair
        assertEquals(TextEdit.Result("a😀Xb", 4, false), TextEdit.insert(s, 2, 2, "X"))
        assertEquals(TextEdit.Result("aXb", 2, false), TextEdit.insert(s, 2, 3, "X"))
    }

    @Test
    fun reportsMaxLength() {
        assertTrue(TextEdit.insert("abc", 3, 3, "de", maxLength = 4).exceedsMaxLength)
        assertEquals(false, TextEdit.insert("abc", 3, 3, "d", maxLength = 4).exceedsMaxLength)
    }
}
