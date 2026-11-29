package app.tapir.agent.direct.core

import app.tapir.agent.direct.model.ElementRole
import app.tapir.agent.direct.model.FieldInput
import app.tapir.agent.direct.model.IntRect
import app.tapir.agent.direct.model.ScreenSize
import app.tapir.agent.direct.model.ScreenSnapshot
import app.tapir.agent.direct.model.SnapshotId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ElementListBuilderTest {
    private val screen = IntRect(0, 0, 1080, 2340)

    private fun node(
        i: Int,
        cls: String,
        bounds: IntRect,
        text: String? = null,
        desc: String? = null,
        hint: String? = null,
        clickable: Boolean = false,
        editable: Boolean = false,
        scrollable: Boolean = false,
        checkable: Boolean = false,
        checked: Boolean = false,
        password: Boolean = false,
        visible: Boolean = true,
        showingHint: Boolean = false,
        multiLine: Boolean = false,
        inputType: Int = 0,
        children: List<RawNode> = emptyList(),
    ) = RawNode(i, cls, text, desc, hint, bounds, visible = visible, clickable = clickable, editable = editable,
        scrollable = scrollable, checkable = checkable, checked = checked, password = password,
        showingHint = showingHint, multiLine = multiLine, inputType = inputType, children = children)

    private fun app(id: Int = 1, layer: Int = 1, pkg: String = "com.example", bounds: IntRect = screen, active: Boolean = true) =
        WindowFacts(id, WindowKind.APPLICATION, layer, bounds, active, active, pkg)

    /** Login form: title, two fields, a button with an inner label, a checkbox, a list with rows. */
    private fun loginTree() = node(0, "android.widget.FrameLayout", screen, children = listOf(
        node(0, "android.widget.TextView", IntRect(0, 100, 1080, 200), text = "  Welcome\n back "),
        node(1, "android.widget.EditText", IntRect(40, 300, 1040, 420), text = "kim@example.com", hint = "Email", editable = true, clickable = true),
        node(2, "android.widget.EditText", IntRect(40, 460, 1040, 580), text = "hunter2", hint = "Password", editable = true, password = true),
        node(3, "android.widget.LinearLayout", IntRect(40, 640, 1040, 760), clickable = true, children = listOf(
            node(0, "android.widget.ImageView", IntRect(60, 660, 140, 740)),
            node(1, "android.widget.TextView", IntRect(160, 660, 600, 740), text = "Sign in"),
        )),
        node(4, "android.widget.CheckBox", IntRect(40, 800, 600, 880), text = "Remember me", checkable = true, checked = true, clickable = true),
        node(5, "androidx.recyclerview.widget.RecyclerView", IntRect(0, 900, 1080, 2300), scrollable = true, children = listOf(
            node(0, "android.widget.TextView", IntRect(0, 900, 1080, 1000), text = "Row A"),
            node(1, "android.widget.TextView", IntRect(0, 1000, 1080, 1100), text = "Row B"),
        )),
        node(6, "android.widget.TextView", IntRect(0, 0, 0, 0), text = "zero size"),
        node(7, "android.widget.TextView", IntRect(0, 2300, 1080, 2340), text = "hidden", visible = false),
    ))

    private fun build(tree: RawNode = loginTree(), windows: List<WindowFacts> = listOf(app())) =
        ElementListBuilder.build(listOf(CapturedWindow(windows.first(), tree)), windows, screen)

    @Test
    fun numbersMeaningfulElementsInPreOrder() {
        val list = build()
        val summary = list.elements.map { "${it.number}:${it.role.label}:${it.text}" }
        assertEquals(
            listOf(
                "1:text:Welcome back",
                "2:field:kim@example.com",
                "3:field:null",
                "4:button:Sign in",
                "5:checkbox:Remember me",
                "6:list:null",
                "7:text:Row A",
                "8:text:Row B",
            ),
            summary,
        )
        assertEquals(list.elements.size, list.sources.size)
        assertEquals(listOf(3), list.sources[3].path)
        assertEquals(listOf(5, 0), list.sources[6].path)
    }

    @Test
    fun passwordTextNeverAppearsButHintDoes() {
        val pw = build().elements[2]
        assertTrue(pw.password)
        assertNull(pw.text)
        assertEquals("Password", pw.hint)
        val prompt = snapshotOf(build()).toPromptText()
        assertFalse(prompt.contains("hunter2"))
        assertTrue(prompt.contains("3 field password hint=\"Password\""))
    }

    @Test
    fun fieldsSayWhetherTheyAreMultiLineExceptInWebContent() {
        val tree = node(0, "android.widget.FrameLayout", screen, children = listOf(
            node(0, "android.widget.EditText", IntRect(0, 0, 1080, 100), text = "q", editable = true),
            node(1, "android.widget.EditText", IntRect(0, 100, 1080, 300), text = "note", editable = true, multiLine = true),
            node(2, "android.widget.TextView", IntRect(0, 300, 1080, 400), text = "label"),
            node(3, "android.webkit.WebView", IntRect(0, 400, 1080, 2340), children = listOf(
                node(0, "android.widget.EditText", IntRect(0, 400, 1080, 500), text = "web", editable = true),
                node(1, "android.widget.EditText", IntRect(0, 500, 1080, 700), text = "area", editable = true, multiLine = true),
            )),
        ))
        val kinds = build(tree).elements.associate { it.text to it.multiLine }
        assertEquals(false, kinds["q"])
        assertEquals(true, kinds["note"])
        assertNull(kinds.getValue("label"), "not a field")
        assertNull(kinds.getValue("web"), "web content may not say: unknown, not single-line")
        assertEquals(true, kinds["area"])
    }

    @Test
    fun fieldsSayWhatTheirInputTypeIsFor() {
        val tree = node(0, "android.widget.FrameLayout", screen, children = listOf(
            // Chrome's address bar: text, URI variation (textUri), plus no-suggestions.
            node(0, "android.widget.EditText", IntRect(0, 0, 1080, 100), text = "url", editable = true, inputType = 0x80011),
            node(1, "android.widget.EditText", IntRect(0, 100, 1080, 200), text = "mail", editable = true, inputType = 0x21),
            node(2, "android.widget.EditText", IntRect(0, 200, 1080, 300), text = "plain", editable = true, inputType = 0x1),
            node(3, "android.widget.EditText", IntRect(0, 300, 1080, 400), text = "none", editable = true),
            node(4, "android.widget.TextView", IntRect(0, 400, 1080, 500), text = "label", inputType = 0x11),
            node(5, "android.webkit.WebView", IntRect(0, 500, 1080, 2340), children = listOf(
                node(0, "android.widget.EditText", IntRect(0, 500, 1080, 600), text = "web", editable = true, inputType = 0xa1),
                node(1, "android.widget.EditText", IntRect(0, 600, 1080, 700), text = "webmail", editable = true, inputType = 0xd1),
            )),
        ))
        val kinds = build(tree).elements.associate { it.text to it.input }
        assertEquals(FieldInput.ADDRESS, kinds["url"])
        assertEquals(FieldInput.EMAIL, kinds["mail"])
        assertEquals(FieldInput.OTHER, kinds["plain"])
        assertNull(kinds.getValue("none"), "no input type: unknown")
        assertNull(kinds.getValue("label"), "not a field")
        assertNull(kinds.getValue("web"), "a web page's text field says nothing about what it is for")
        assertEquals(FieldInput.EMAIL, kinds["webmail"])
    }

    @Test
    fun theInputTypeBitsAreReadAsAndroidDefinesThem() {
        val f = ElementListBuilder::fieldInput
        assertEquals(FieldInput.ADDRESS, f(true, 0x11))
        assertEquals(FieldInput.EMAIL, f(true, 0x21))
        assertEquals(FieldInput.EMAIL, f(true, 0xd1))
        assertNull(f(true, 0xa1))
        assertEquals(FieldInput.OTHER, f(true, 0x81)) // a password
        assertEquals(FieldInput.OTHER, f(true, 0x3)) // a phone number
        assertEquals(FieldInput.OTHER, f(true, 0x12), "the URI variation means it only on a text field")
        assertNull(f(true, 0))
        assertNull(f(false, 0x11))
    }

    @Test
    fun clickableContainerAbsorbsChildLabelsOnly() {
        val e = build().elements
        assertEquals("Sign in", e[3].text)
        assertTrue(e[3].clickable)
        // The inner TextView is not listed separately.
        assertEquals(1, e.count { it.text == "Sign in" })
        // Scrollable list does not absorb its rows.
        assertNull(e[5].text)
        assertTrue(e[5].scrollable)
    }

    @Test
    fun checkboxStateAndRoles() {
        val e = build().elements
        assertEquals(true, e[4].checked)
        assertNull(e[0].checked)
        assertEquals(ElementRole.CHECKBOX, e[4].role)
    }

    @Test
    fun deterministicAcrossBuilds() {
        assertEquals(snapshotOf(build()).toPromptText(), snapshotOf(build()).toPromptText())
        assertEquals(build().elements, build().elements)
    }

    @Test
    fun promptTextFormat() {
        val text = snapshotOf(build()).toPromptText()
        val lines = text.lines()
        assertEquals("screen 1080x2340 app=com.example elements=8", lines[0])
        assertEquals("1 text \"Welcome back\" [0,100,1080,200]", lines[1])
        assertEquals("2 field \"kim@example.com\" hint=\"Email\" [40,300,1040,420] click", lines[2])
        assertEquals("5 checkbox \"Remember me\" [40,800,600,880] click checked", lines[5])
        assertEquals("6 list [0,900,1080,2300] scroll", lines[6])
    }

    @Test
    fun higherWindowsOccludeAndAreListedFirst() {
        val dialog = WindowFacts(2, WindowKind.APPLICATION, 5, IntRect(100, 1000, 980, 1400), true, true, "com.example")
        val base = app(active = false)
        val dialogTree = node(0, "android.widget.Button", IntRect(200, 1100, 880, 1300), text = "OK", clickable = true)
        val baseTree = node(0, "android.widget.FrameLayout", screen, children = listOf(
            node(0, "android.widget.Button", IntRect(300, 1150, 700, 1250), text = "Under dialog", clickable = true),
            node(1, "android.widget.Button", IntRect(300, 300, 700, 400), text = "Visible", clickable = true),
        ))
        val list = ElementListBuilder.build(
            listOf(CapturedWindow(base, baseTree), CapturedWindow(dialog, dialogTree)), listOf(base, dialog), screen,
        )
        assertEquals(listOf("OK", "Visible"), list.elements.map { it.text })
        assertEquals(listOf(2, 1), list.sources.map { it.windowId })
    }

    @Test
    fun tapirOverlayNeverOccludesOrAppears() {
        // Tapir's panel is an accessibility overlay above the app; elements under it stay listed
        // (gestures pass through the panel), and the overlay itself is never read.
        val overlay = WindowFacts(9, WindowKind.ACCESSIBILITY_OVERLAY, 99, IntRect(0, 1800, 1080, 2340), false, false, "app.tapir.agent")
        val base = app()
        val tree = node(0, "android.widget.Button", IntRect(300, 1900, 700, 2000), text = "Send", clickable = true)
        val policy = ForegroundPolicy(DenyList.standard(setOf("app.tapir.agent")))
        val all = listOf(base, overlay)
        val readable = policy.readableWindows(all, OverlayGeometry(IntRect(0, 1800, 1080, 2340), false))
        assertEquals(listOf(1), readable.map { it.id })
        val list = ElementListBuilder.build(listOf(CapturedWindow(base, tree)), all, screen)
        assertEquals(listOf("Send"), list.elements.map { it.text })
        assertTrue(list.elements.none { it.packageName.startsWith("app.tapir") })
    }

    @Test
    fun clipsToWindowAndScreenAndTruncates() {
        val tree = node(0, "android.widget.FrameLayout", screen, children = (0 until 10).map {
            node(it, "android.widget.Button", IntRect(-50, it * 100, 2000, it * 100 + 90), text = "B$it", clickable = true)
        })
        val list = ElementListBuilder.build(listOf(CapturedWindow(app(), tree)), listOf(app()), screen, limits = ElementListBuilder.Limits(maxElements = 4))
        assertEquals(4, list.elements.size)
        assertTrue(list.truncated)
        assertEquals(IntRect(0, 0, 1080, 90), list.elements[0].bounds)
    }

    @Test
    fun cleanCollapsesAndTruncatesSafely() {
        assertEquals("a b c", ElementListBuilder.clean(" a \n\t b  c ", 100))
        assertNull(ElementListBuilder.clean("  \n ", 100))
        assertEquals("안녕…", ElementListBuilder.clean("안녕하세요", 3))
        // An emoji (surrogate pair) at the cut is not split.
        assertEquals("a…", ElementListBuilder.clean("a😀bc", 3))
    }

    @Test
    fun hintShownAsTextIsTreatedAsHint() {
        val tree = node(0, "android.widget.EditText", IntRect(0, 0, 500, 100), text = "Search", editable = true, showingHint = true)
        val e = ElementListBuilder.build(listOf(CapturedWindow(app(), tree)), listOf(app()), screen).elements.single()
        assertNull(e.text)
        assertEquals("Search", e.hint)
    }

    @Test
    fun toStringNeverContainsScreenText() {
        val list = build()
        val snap = snapshotOf(list)
        assertFalse(snap.toString().contains("Welcome"))
        assertFalse(list.elements.joinToString().contains("kim@example.com"))
        assertFalse(loginTree().toString().contains("Welcome"))
    }

    private fun snapshotOf(list: ElementList) =
        ScreenSnapshot(SnapshotId(1, 1), ScreenSize(1080, 2340), list.foregroundPackage, list.elements, list.truncated, 0)
}
