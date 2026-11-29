package app.tapir.agent.lab.hand

import app.tapir.agent.hand.client.HandConnection
import app.tapir.agent.hand.client.HandError
import app.tapir.agent.hand.elements.ElementRole
import app.tapir.agent.hand.elements.ScreenElement
import app.tapir.agent.hand.elements.ScreenElements
import app.tapir.agent.hand.elements.ScrollDirection
import app.tapir.agent.hand.elements.TextMode
import app.tapir.agent.hand.screen.VirtualScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Lab commands for the hand's screen reading. Dummy only: everything starts DummyActivity /
 * DenyStandInActivity on the virtual display or reads what is there. Results print shapes,
 * counts and outcomes; element labels only when they are one of the dummy's own fixed labels.
 */
internal object LabElements {
    val commands = listOf(
        "testwindows", "read", "tapnamed counter", "longnamed counter", "tapnamed field", "scrolllist down",
        "typeko", "textmodes", "password", "stale", "deny", "uiadiag", "uiaoff",
    )

    private var latest: ScreenElements? = null

    /** The dummy's own labels (never anything from another app). */
    private val KNOWN_LABEL = Regex("""^(TAPIR TEST DUMMY — display \d+|counter: \d+|test text field|test password|test row \d+)$""")

    /** Null if [cmd] is not an element command. */
    suspend fun run(s: () -> VirtualScreen, a: List<String>): String? = when (a[0]) {
        "testwindows" -> withContext(Dispatchers.IO) {
            val titles = if (a.getOrNull(1) == "off") emptyArray() else arrayOf(DummyActivity.TEST_TITLE)
            HandError.call { HandConnection.requireService().setTestWindowTitles(titles) }
            "test windows: ${titles.size}"
        }
        "read" -> describe(read(s()))
        "tapnamed", "longnamed" -> {
            val screen = s()
            val r = read(screen)
            val el = named(r, a.getOrNull(1) ?: "counter") ?: return "no element '${a.getOrNull(1)}' in reading (${r.elements.size} elements)"
            val path = screen.tapElement(r, el.number, long = a[0] == "longnamed")
            "${a[0]} #${el.number} ${el.role} -> $path"
        }
        "tapel" -> {
            val r = latest ?: return "no reading yet"
            val n = a.getOrNull(1)?.toIntOrNull() ?: return "tapel <number> [long]"
            "tapel #$n -> ${s().tapElement(r, n, long = a.getOrNull(2) == "long")}"
        }
        "scrolllist" -> {
            val screen = s()
            val r = read(screen)
            val list = r.elements.firstOrNull { it.scrollable } ?: return "no scrollable element"
            val dir = ScrollDirection.valueOf((a.getOrNull(1) ?: "down").uppercase())
            "scroll #${list.number} $dir -> ${screen.scrollElement(r, list.number, dir)}"
        }
        // Focus the dummy's text field, then type Korean into the focused field and check it.
        "typeko" -> {
            val screen = s()
            val field = named(read(screen), "field") ?: return "no text field"
            screen.tapElement(latest!!, field.number)
            delay(300)
            val outcome = screen.setFocusedText("한글 테스트", TextMode.REPLACE)
            delay(300)
            "typeko -> $outcome; field holds korean=${fieldText(read(screen), "field") == "한글 테스트"}"
        }
        // Replace, then insert at the cursor (emoji), then check the result.
        "textmodes" -> {
            val screen = s()
            var r = read(screen)
            val field = named(r, "field") ?: return "no text field"
            val o1 = screen.setElementText(r, field.number, "한글", TextMode.REPLACE)
            delay(200)
            r = read(screen)
            val f2 = named(r, "field") ?: return "field gone after replace"
            val o2 = screen.setElementText(r, f2.number, "😀", TextMode.INSERT)
            delay(200)
            val holds = fieldText(read(screen), "field")
            "replace -> $o1; insert -> $o2; field holds korean+emoji=${holds == "한글😀"} (len=${holds?.length ?: -1})"
        }
        // Text into the password field must never come back in a reading.
        "password" -> {
            val screen = s()
            var r = read(screen)
            val pw = named(r, "password") ?: return "no password field"
            val o1 = screen.setElementText(r, pw.number, "pw-test-9", TextMode.REPLACE)
            delay(200)
            r = read(screen)
            val after = r.elements.firstOrNull { it.password }
            val leaked = r.elements.any { (it.text ?: "").contains("pw-test") || it.label.contains("pw-test") ||
                (it.description ?: "").contains("pw-test") || (it.hint ?: "").contains("pw-test") }
            val o2 = outcome { screen.setElementText(r, after?.number ?: pw.number, "x", TextMode.INSERT) }
            "replace -> $o1; reading: passwordFlag=${after != null} textNull=${after?.text == null} leaked=$leaked; " +
                "insert into non-empty -> $o2"
        }
        // A reading must be refused after any input on the display, and after a newer reading.
        "stale" -> {
            val screen = s()
            val r1 = read(screen)
            val counter = named(r1, "counter") ?: return "no counter"
            screen.tap(screen.size.value.width * 0.5f, screen.size.value.height * 0.25f)
            val afterTap = outcome { screen.tapElement(r1, counter.number) }
            val r2 = read(screen)
            read(screen)
            val afterNewer = outcome { screen.tapElement(r2, counter.number) }
            "after a coordinate tap -> $afterTap; after a newer reading -> $afterNewer"
        }
        // The stand-in for a denied window: reading must be refused, then work again after back.
        "deny" -> {
            val screen = s()
            screen.launchOwnActivity(DenyStandInActivity::class.java)
            delay(1500)
            val denied = outcome { screen.readElements() }
            screen.back()
            delay(1000)
            val again = outcome { screen.readElements() }
            "with stand-in -> $denied; after back -> $again"
        }
        "uiadiag" -> withContext(Dispatchers.IO) { HandError.call { HandConnection.requireService().uiAutomationDiagnostics } }
        "uiaoff" -> withContext(Dispatchers.IO) {
            HandError.call { HandConnection.requireService().disconnectUiAutomation() }
            "UiAutomation disconnected"
        }
        else -> null
    }

    private suspend fun read(screen: VirtualScreen): ScreenElements = screen.readElements().also { latest = it }

    private fun named(r: ScreenElements, name: String): ScreenElement? = r.elements.firstOrNull { e ->
        when (name) {
            "counter" -> e.role == ElementRole.BUTTON && (e.text ?: "").startsWith("counter: ")
            "field" -> e.editable && !e.password && e.hint == "test text field"
            "password" -> e.editable && e.password
            "row1" -> e.text == "test row 1"
            else -> false
        }
    }

    /** The dummy text field's content (only ever compared with the lab's own test strings). */
    private fun fieldText(r: ScreenElements, name: String): String? = named(r, name)?.text

    private suspend fun outcome(block: suspend () -> Any?): String = try {
        "ok (${block()})"
    } catch (e: Exception) {
        "${e.javaClass.simpleName} code=${(e as? HandError)?.code}" +
            ((e as? HandError.ScreenDenied)?.let { " category=${it.category} package=${it.packageName}" } ?: "")
    }

    private fun describe(r: ScreenElements): String {
        val roles = r.elements.groupingBy { it.role }.eachCount()
        val known = r.elements.filter { KNOWN_LABEL.matches(it.label) }.joinToString { "#${it.number} ${it.role.name.lowercase()} '${it.label}'" }
        val others = r.elements.count { !KNOWN_LABEL.matches(it.label) }
        val fg = r.foregroundPackage
        return "reading ${r.readingId}: ${r.elements.size} elements truncated=${r.truncated} roles=$roles " +
            "focused=${r.elements.filter { it.focused }.map { it.number }} password=${r.elements.filter { it.password }.map { it.number }} " +
            "scrollable=${r.elements.filter { it.scrollable }.map { it.number }} fg=${if (fg?.startsWith("app.tapir.agent") == true) fg else "(other)"} " +
            "bounds=${r.elements.firstOrNull()?.bounds} known=[$known] otherLabels=$others"
    }
}
