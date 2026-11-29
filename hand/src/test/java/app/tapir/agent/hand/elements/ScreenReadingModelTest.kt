package app.tapir.agent.hand.elements

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun win(id: Int, pkg: String?, layer: Int = 1, kind: WindowKind = WindowKind.APPLICATION, title: String? = null,
                bounds: Bounds = Bounds(0, 0, 1080, 2340), active: Boolean = false) =
    WindowFacts(id, kind, layer, bounds, active = active, focused = false, packageName = pkg, title = title)

class ScreenPolicyTest {
    private val host = "app.tapir.agent.lab.hand"
    private fun policy(debuggable: Boolean = true, titles: Set<String> = emptySet()) =
        ScreenPolicy(DenyList.standard(host), host, debuggable, titles)

    /** The same mechanism over the catalog of sensitive packages (what the app's policy starts as Forbidden). */
    private fun catalogPolicy() = ScreenPolicy(
        DenyList(DenyList.SYSTEM_RULES + DenyList.standard(host).rules + DenyRule("com.vendor.settingsui", DenyCategory.SENSITIVE_HANDLER)),
        host, hostDebuggable = true,
    )

    @Test
    fun theStandardListHoldsOnlyTapirsOwnPackages() {
        val p = policy()
        for (pkg in listOf("com.android.settings", "com.android.permissioncontroller", "com.android.packageinstaller",
            "com.android.vending", "com.android.managedprovisioning", "viva.republica.toss")) {
            assertNull(p.checkWindows(listOf(win(1, pkg))), pkg)
            assertNull(p.checkTaskPackages(listOf(pkg)), pkg)
        }
        assertEquals(DenyCategory.TAPIR_OWN, (p.checkWindows(listOf(win(1, "app.tapir.agent"))) as ScreenDenial.Denied).category)
        assertEquals(DenyCategory.TAPIR_OWN, (p.checkWindows(listOf(win(1, "app.tapir.agent.lab.direct"))) as ScreenDenial.Denied).category)
        assertEquals(DenyCategory.TAPIR_OWN, (p.checkWindows(listOf(win(1, host))) as ScreenDenial.Denied).category)
        assertTrue(DenyList.standard(host).rules.all { it.category == DenyCategory.TAPIR_OWN })
    }

    @Test
    fun theCatalogStillMatchesSensitivePackages() {
        val p = catalogPolicy()
        assertEquals(ScreenDenial.Denied("com.android.permissioncontroller", DenyCategory.PERMISSIONS),
            p.checkWindows(listOf(win(1, "com.example.app"), win(2, "com.android.permissioncontroller", layer = 2))))
        assertEquals(DenyCategory.SETTINGS, (p.checkWindows(listOf(win(1, "com.android.settings.intelligence"))) as ScreenDenial.Denied).category)
        assertNull(p.checkWindows(listOf(win(1, "com.android.settingsx"))))
        assertEquals(DenyCategory.TAPIR_OWN, (p.checkWindows(listOf(win(1, "app.tapir.agent"))) as ScreenDenial.Denied).category)
        assertEquals(DenyCategory.TAPIR_OWN, (p.checkWindows(listOf(win(1, host))) as ScreenDenial.Denied).category)
        assertEquals(DenyCategory.SENSITIVE_HANDLER, (p.checkWindows(listOf(win(1, "com.vendor.settingsui"))) as ScreenDenial.Denied).category)
        assertNull(p.checkWindows(listOf(win(1, "com.example.app"))))
    }

    @Test
    fun unknownAppWindowFailsClosedAndOverlaysAreIgnored() {
        val p = catalogPolicy()
        assertEquals(ScreenDenial.UnknownWindow, p.checkWindows(listOf(win(1, null))))
        assertNull(p.checkWindows(listOf(win(1, null, kind = WindowKind.SYSTEM))))
        assertNull(p.checkWindows(listOf(win(1, "com.android.settings", kind = WindowKind.ACCESSIBILITY_OVERLAY))))
        assertNull(p.checkWindows(listOf(win(1, "com.android.systemui", kind = WindowKind.SYSTEM))))
        assertIs<ScreenDenial.Denied>(p.checkWindows(listOf(win(1, "com.android.systemui", kind = WindowKind.SYSTEM, active = true))))
    }

    @Test
    fun testWindowsOnlyForDebuggableHostAndExactTitle() {
        val titles = setOf("TAPIR TEST DUMMY")
        assertNull(policy(titles = titles).checkWindows(listOf(win(1, host, title = "TAPIR TEST DUMMY"))))
        assertIs<ScreenDenial.Denied>(policy(titles = titles).checkWindows(listOf(win(1, host, title = "TAPIR DENY STAND-IN"))))
        assertIs<ScreenDenial.Denied>(policy(debuggable = false, titles = titles).checkWindows(listOf(win(1, host, title = "TAPIR TEST DUMMY"))))
        // Another Tapir build is never a test window of this host.
        assertIs<ScreenDenial.Denied>(policy(titles = titles).checkWindows(listOf(win(1, "app.tapir.agent", title = "TAPIR TEST DUMMY"))))
    }

    @Test
    fun taskPackages() {
        assertIs<ScreenDenial.Denied>(catalogPolicy().checkTaskPackages(listOf("com.example.app", "com.android.packageinstaller")))
        assertNull(policy().checkTaskPackages(listOf("com.example.app", "com.android.packageinstaller")))
        assertIs<ScreenDenial.Denied>(policy().checkTaskPackages(listOf(host)))
        assertNull(policy(titles = setOf("T")).checkTaskPackages(listOf(host)))
        assertIs<ScreenDenial.Denied>(policy(titles = setOf("T")).checkTaskPackages(listOf("app.tapir.agent")))
        assertNull(policy().checkTaskPackages(listOf("com.example.app")))
    }

    @Test
    fun describeCarriesNoText() {
        assertEquals("category=SETTINGS package=com.android.settings",
            ScreenDenial.Denied("com.android.settings", DenyCategory.SETTINGS).describe())
        assertEquals("category=UNKNOWN_WINDOW", ScreenDenial.UnknownWindow.describe())
    }
}

class ElementTreeBuilderTest {
    private fun n(cls: String, text: String? = null, b: Bounds, i: Int = 0, children: List<RawNode> = emptyList(),
                  clickable: Boolean = false, editable: Boolean = false, password: Boolean = false, hint: String? = null,
                  scrollable: Boolean = false, visible: Boolean = true, desc: String? = null) =
        RawNode(className = cls, text = text, contentDescription = desc, hint = hint, bounds = b, visible = visible,
            isPassword = password, clickable = clickable, editable = editable, scrollable = scrollable,
            indexInParent = i, children = children)

    private val root = n("android.widget.FrameLayout", b = Bounds(0, 0, 1080, 2340), children = listOf(
        n("android.widget.TextView", "Title", Bounds(0, 0, 1080, 200), i = 0),
        n("android.widget.LinearLayout", b = Bounds(0, 200, 1080, 400), i = 1, clickable = true, children = listOf(
            n("android.widget.TextView", "Wi", Bounds(0, 200, 500, 400), i = 0),
            n("android.widget.TextView", "Fi", Bounds(500, 200, 1080, 400), i = 1),
        )),
        n("android.widget.EditText", "secret", Bounds(0, 400, 1080, 500), i = 2, editable = true, password = true, hint = "PIN"),
        n("android.widget.TextView", "hidden", Bounds(0, 500, 1080, 600), i = 3, visible = false),
        n("android.widget.EditText", "안녕😀", Bounds(0, 600, 1080, 700), i = 4, editable = true),
    ))

    @Test
    fun numbersAbsorbsAndHidesPasswords() {
        val built = ElementTreeBuilder.build(5, 1080, 2340, listOf(CapturedWindow(win(9, "com.example"), root)), readingId = 7)
        val e = built.elements
        assertEquals(7, e.readingId)
        assertEquals("com.example", e.foregroundPackage)
        assertEquals(listOf("Title", "Wi Fi", "PIN", "안녕😀"), e.elements.map { it.label })
        assertEquals(listOf(1, 2, 3, 4), e.elements.map { it.number })
        val pw = e[3]!!
        assertTrue(pw.password)
        assertNull(pw.text)
        assertEquals("PIN", pw.hint)
        assertFalse(e.toString().contains("Title"))
        assertFalse(pw.toString().contains("PIN"))
        assertEquals(ElementSource(9, listOf(1), "android.widget.LinearLayout", Bounds(0, 200, 1080, 400)), built.sources[1])
        assertEquals(listOf(4), built.sources[3].path)
    }

    @Test
    fun higherWindowsOccludeAndComeFirst() {
        val dialog = CapturedWindow(win(2, "com.example", layer = 5, bounds = Bounds(0, 0, 1080, 450)),
            n("android.widget.Button", "OK", Bounds(0, 0, 1080, 450), clickable = true))
        val built = ElementTreeBuilder.build(5, 1080, 2340, listOf(CapturedWindow(win(9, "com.example"), root), dialog))
        val labels = built.elements.elements.map { it.label }
        assertEquals("OK", labels.first())
        assertFalse("Title" in labels) // its center is under the dialog
        assertTrue("안녕😀" in labels)
    }

    @Test
    fun fieldsSayWhetherTheyAreMultiLineExceptInWebContent() {
        val app = n("android.widget.FrameLayout", b = Bounds(0, 0, 1080, 2340), children = listOf(
            n("android.widget.EditText", "q", Bounds(0, 0, 1080, 100), i = 0, editable = true),
            n("android.widget.EditText", "note", Bounds(0, 100, 1080, 300), i = 1, editable = true).copy(multiLine = true),
            n("android.widget.TextView", "label", Bounds(0, 300, 1080, 400), i = 2),
            n("android.webkit.WebView", b = Bounds(0, 400, 1080, 2340), i = 3, children = listOf(
                n("android.view.View", b = Bounds(0, 400, 1080, 2340), children = listOf(
                    n("android.widget.EditText", "web", Bounds(0, 400, 1080, 500), editable = true),
                    n("android.widget.EditText", "area", Bounds(0, 500, 1080, 700), i = 1, editable = true).copy(multiLine = true),
                )),
            )),
        ))
        val e = ElementTreeBuilder.build(5, 1080, 2340, listOf(CapturedWindow(win(9, "com.example"), app))).elements
        val kinds = e.elements.associate { it.label to it.multiLine }
        assertEquals(false, kinds["q"])
        assertEquals(true, kinds["note"])
        assertNull(kinds.getValue("label"), "not a field")
        assertNull(kinds.getValue("web"), "web content may not say: unknown, not single-line")
        assertEquals(true, kinds["area"])
        assertEquals(false, fieldLines(editable = true, multiLine = false, inWebContent = false))
        assertNull(fieldLines(editable = false, multiLine = true, inWebContent = false))
    }

    @Test
    fun fieldsSayWhatTheirInputTypeIsFor() {
        val app = n("android.widget.FrameLayout", b = Bounds(0, 0, 1080, 2340), children = listOf(
            // Chrome's address bar: text, URI variation (textUri), plus no-suggestions.
            n("android.widget.EditText", "url", Bounds(0, 0, 1080, 100), i = 0, editable = true).copy(inputType = 0x80011),
            n("android.widget.EditText", "mail", Bounds(0, 100, 1080, 200), i = 1, editable = true).copy(inputType = 0x21),
            n("android.widget.EditText", "plain", Bounds(0, 200, 1080, 300), i = 2, editable = true).copy(inputType = 0x1),
            n("android.widget.EditText", "none", Bounds(0, 300, 1080, 400), i = 3, editable = true),
            n("android.widget.TextView", "label", Bounds(0, 400, 1080, 500), i = 4).copy(inputType = 0x11),
        ))
        val e = ElementTreeBuilder.build(5, 1080, 2340, listOf(CapturedWindow(win(9, "com.example"), app))).elements
        val kinds = e.elements.associate { it.label to it.input }
        assertEquals(FieldInput.ADDRESS, kinds["url"])
        assertEquals(FieldInput.EMAIL, kinds["mail"])
        assertEquals(FieldInput.OTHER, kinds["plain"])
        assertNull(kinds.getValue("none"), "no input type: unknown")
        assertNull(kinds.getValue("label"), "not a field")
    }

    @Test
    fun theInputTypeBitsAreReadAsAndroidDefinesThem() {
        assertEquals(FieldInput.ADDRESS, fieldInput(true, 0x11)) // TYPE_TEXT_VARIATION_URI
        assertEquals(FieldInput.EMAIL, fieldInput(true, 0x21)) // TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        assertEquals(FieldInput.EMAIL, fieldInput(true, 0xd1)) // TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
        assertNull(fieldInput(true, 0xa1), "a web page's text field says nothing about what it is for")
        assertEquals(FieldInput.OTHER, fieldInput(true, 0x81)) // a password
        assertEquals(FieldInput.OTHER, fieldInput(true, 0xe1)) // a web password
        assertEquals(FieldInput.OTHER, fieldInput(true, 0x2)) // a number
        assertEquals(FieldInput.OTHER, fieldInput(true, 0x12), "the URI variation means it only on a text field")
        assertEquals(FieldInput.OTHER, fieldInput(true, 0x61)) // a person's name
        assertNull(fieldInput(true, 0))
        assertNull(fieldInput(false, 0x11))
        // The copied values are Android's own (compile-time constants, so this runs on the JVM).
        assertEquals(android.text.InputType.TYPE_MASK_CLASS, InputTypeBits.CLASS_MASK)
        assertEquals(android.text.InputType.TYPE_CLASS_TEXT, InputTypeBits.CLASS_TEXT)
        assertEquals(android.text.InputType.TYPE_MASK_VARIATION, InputTypeBits.VARIATION_MASK)
        assertEquals(android.text.InputType.TYPE_TEXT_VARIATION_URI, InputTypeBits.VARIATION_URI)
        assertEquals(android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, InputTypeBits.VARIATION_EMAIL_ADDRESS)
        assertEquals(android.text.InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT, InputTypeBits.VARIATION_WEB_EDIT_TEXT)
        assertEquals(android.text.InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS, InputTypeBits.VARIATION_WEB_EMAIL_ADDRESS)
    }

    @Test
    fun truncates() {
        val many = n("android.widget.ListView", b = Bounds(0, 0, 1080, 2340), scrollable = true,
            children = (0 until 10).map { n("android.widget.TextView", "row $it", Bounds(0, it * 100, 1080, it * 100 + 100), i = it) })
        val built = ElementTreeBuilder.build(5, 1080, 2340, listOf(CapturedWindow(win(1, "com.example"), many)),
            limits = ElementTreeBuilder.Limits(maxElements = 4))
        assertEquals(4, built.elements.elements.size)
        assertTrue(built.elements.truncated)
    }
}

class ElementCodecTest {
    @Test
    fun roundTrips() {
        val e = ScreenElements(
            displayId = 5, width = 1080, height = 2340, truncated = true, readingId = 42, foregroundPackage = "com.example",
            elements = listOf(
                ScreenElement(1, ElementRole.INPUT, "한글 😀", Bounds(0, 1, 2, 3), editable = true, focused = true,
                    text = "한글 😀", hint = "검색", packageName = "com.example"),
                ScreenElement(2, ElementRole.CHECKBOX, "", Bounds(-5, 0, 10, 10), checked = false, enabled = false,
                    password = true, longClickable = true, selected = true),
                ScreenElement(3, ElementRole.SWITCH, "a\u001Eb\u001Fc", Bounds(0, 0, 1, 1), checked = true),
            ),
        )
        val back = ElementCodec.decode(ElementCodec.encode(e))
        assertEquals(e.copy(elements = e.elements.dropLast(1) + e.elements.last().copy(label = "abc")), back)
    }

    @Test
    fun theFieldKindRoundTripsAndIsUnknownWhenNotSent() {
        val e = ScreenElements(
            displayId = 5, width = 1080, height = 2340, readingId = 3,
            elements = listOf(
                ScreenElement(1, ElementRole.INPUT, "a", Bounds(0, 0, 1, 1), editable = true, multiLine = false),
                ScreenElement(2, ElementRole.INPUT, "b", Bounds(0, 0, 1, 1), editable = true, multiLine = true),
                ScreenElement(3, ElementRole.INPUT, "c", Bounds(0, 0, 1, 1), editable = true, password = true, multiLine = null),
            ),
        )
        val back = ElementCodec.decode(ElementCodec.encode(e))
        assertEquals(e, back)
        assertEquals(listOf(false, true, null), back.elements.map { it.multiLine })
    }

    @Test
    fun theInputKindRoundTripsAndIsUnknownWhenNotSent() {
        val e = ScreenElements(
            displayId = 5, width = 1080, height = 2340, readingId = 3,
            elements = listOf(FieldInput.ADDRESS, FieldInput.EMAIL, FieldInput.OTHER, null).mapIndexed { i, k ->
                ScreenElement(i + 1, ElementRole.INPUT, "f$i", Bounds(0, 0, 1, 1), editable = true, multiLine = false, input = k)
            },
        )
        val back = ElementCodec.decode(ElementCodec.encode(e))
        assertEquals(e, back)
        assertEquals(listOf(FieldInput.ADDRESS, FieldInput.EMAIL, FieldInput.OTHER, null), back.elements.map { it.input })
        // An older hand sends none of the input bits: unknown.
        val old = ElementCodec.encode(e.copy(elements = e.elements.map { it.copy(input = null) }))
        assertTrue(ElementCodec.decode(old).elements.all { it.input == null })
    }

    @Test
    fun emptyAndMalformed() {
        val empty = ScreenElements(5, 10, 20, emptyList(), readingId = 1)
        assertEquals(empty, ElementCodec.decode(ElementCodec.encode(empty)))
        assertFailsWith<IllegalArgumentException> { ElementCodec.decode("X1") }
        assertFailsWith<IllegalArgumentException> { ElementCodec.decode(ElementCodec.encode(empty) + "\u001E1\u001FBUTTON") }
    }
}
