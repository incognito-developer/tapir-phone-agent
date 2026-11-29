package app.tapir.agent.core

import android.graphics.Bitmap
import app.tapir.agent.hand.client.HandError
import app.tapir.agent.hand.elements.Bounds
import app.tapir.agent.hand.elements.DenyList
import app.tapir.agent.hand.elements.EditOutcome
import app.tapir.agent.hand.elements.EditResult
import app.tapir.agent.hand.elements.FieldEdit
import app.tapir.agent.hand.elements.ElementActionPath
import app.tapir.agent.hand.elements.ElementRole
import app.tapir.agent.hand.elements.ScreenElement
import app.tapir.agent.hand.elements.ScreenElements
import app.tapir.agent.hand.elements.ScrollDirection
import app.tapir.agent.hand.elements.TextMode
import app.tapir.agent.hand.elements.TextOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A virtual screen the hand would give: a stale-reading ledger like the hand's, errors on demand. */
internal class FakeHandScreen(override val displayId: Int = 9) : HandScreenOps {
    override val width = 1080
    override val height = 2340
    override val alive = MutableStateFlow(true)
    val calls = mutableListOf<String>()
    private var current = 0L
    private var next = 100L

    /** Thrown by reads and element operations while set (the hand's own checks). */
    var screenError: Exception? = null
    var textError: Exception? = null

    fun elements(id: Long) = ScreenElements(
        displayId = displayId, width = width, height = height, readingId = id, foregroundPackage = "com.example",
        elements = listOf(
            ScreenElement(1, ElementRole.BUTTON, "Sign in", Bounds(100, 100, 500, 200), clickable = true, text = "Sign in", packageName = "com.example"),
            ScreenElement(2, ElementRole.LIST, "", Bounds(0, 300, 1080, 2000), scrollable = true, packageName = "com.example"),
            ScreenElement(3, ElementRole.INPUT, "Password", Bounds(100, 2100, 900, 2200), editable = true, hint = "Password", password = true,
                multiLine = false),
        ),
    )

    private fun acted() {
        current = -1
    }

    private fun check(reading: ScreenElements) {
        screenError?.let { throw it }
        if (reading.readingId != current) throw HandError.StaleReading("stale")
    }

    var launchError: Exception? = null
    var closeError: Exception? = null
    override suspend fun launchApp(packageName: String) {
        calls += "launch"
        launchError?.let { throw it }
        acted()
    }
    override suspend fun closeOnMainDisplay(packageName: String): Int {
        calls += "close:$packageName"
        closeError?.let { throw it }
        return 1
    }
    override suspend fun tap(x: Float, y: Float) { calls += "tap"; acted() }
    override suspend fun longPress(x: Float, y: Float) { calls += "longPress"; acted() }
    var top: String? = "com.example"
    override suspend fun topPackage(): String? { calls += "top"; return top }
    override suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long) { calls += "swipe"; acted() }
    override suspend fun back(): Boolean { calls += "back"; acted(); return true }
    var enterTaken = true
    override suspend fun enter(): Boolean { calls += "enter"; acted(); return enterTaken }
    override suspend fun typeKeys(text: String) { calls += "keys"; acted() }

    override suspend fun readElements(): ScreenElements {
        calls += "read"
        screenError?.let { throw it }
        current = next++
        return elements(current)
    }

    override suspend fun tapElement(reading: ScreenElements, number: Int, long: Boolean): ElementActionPath {
        calls += "tapElement:$number:$long"
        check(reading)
        acted()
        return ElementActionPath.NODE_ACTION
    }

    override suspend fun scrollElement(reading: ScreenElements, number: Int, direction: ScrollDirection): ElementActionPath {
        calls += "scrollElement:$number:$direction"
        check(reading)
        acted()
        return ElementActionPath.NODE_ACTION
    }

    override suspend fun setElementText(reading: ScreenElements, number: Int, text: String, mode: TextMode): TextOutcome {
        calls += "setElementText:$number:$mode"
        check(reading)
        textError?.let { throw it }
        acted()
        return TextOutcome.APPLIED
    }

    override suspend fun setFocusedText(text: String, mode: TextMode): TextOutcome {
        calls += "setFocusedText:$mode:${text.length}"
        screenError?.let { throw it }
        textError?.let { throw it }
        acted()
        return TextOutcome.APPLIED
    }

    val edits = mutableListOf<FieldEdit>()
    override suspend fun editFocusedText(edit: FieldEdit): EditOutcome {
        calls += "editFocusedText"
        screenError?.let { throw it }
        textError?.let { throw it }
        edits += edit
        acted()
        return EditOutcome(EditResult.DONE, matches = 1)
    }

    override suspend fun capture(): Bitmap = throw HandError.PlatformFailure("no frames in a unit test")
    override fun release() { calls += "release" }
}

/** The virtual-screen adapter: the same reading rules as direct control, refusals passed on. */
class HandSurfaceTest {
    private val screen = FakeHandScreen()
    private val surface = HandSurface(screen, CoreLog.NONE, DenyList.standard(DenyList.TAPIR_PREFIX))
    private val settingsDenied = HandError.ScreenDenied("denied: category=SETTINGS package=com.android.settings")

    @Test
    fun readingTakesTheSharedShapeAndHidesPasswords() = runTest {
        val r = surface.readScreen().valueOrNull()!!
        assertEquals("com.example", r.foregroundPackage)
        assertEquals("Sign in", r.item(1)!!.text)
        assertEquals("com.example", r.item(1)!!.packageName)
        assertEquals(ItemRole.TEXT_FIELD, r.item(3)!!.role)
        assertTrue(r.item(3)!!.password)
        assertEquals(null, r.item(3)!!.text)
        assertEquals("Password", r.item(3)!!.hint)
        assertFalse(r.toString().contains("Sign in"))
        assertEquals(false, r.item(3)!!.multiLine, "the field kind comes along")
        assertEquals(null, r.item(1)!!.multiLine)
    }

    @Test
    fun enterIsTheEnterKeyAndARefusedInjectionIsNotDone() = runTest {
        assertEquals(ActionResult.DONE, surface.enter())
        assertEquals("enter", screen.calls.last())
        screen.enterTaken = false
        assertEquals(ActionProblem.ActionFailed, surface.enter().problemOrNull())
    }

    @Test
    fun elementOperationsUseTheLatestReadingOnly() = runTest {
        val first = surface.readScreen().valueOrNull()!!
        val second = surface.readScreen().valueOrNull()!!
        // An older reading is refused here, before the hand is asked.
        assertEquals(ActionProblem.ScreenChanged, surface.tapElement(first, 1).problemOrNull())
        assertEquals(listOf("read", "read"), screen.calls)
        assertEquals(ActionResult.DONE, surface.tapElement(second, 1))
        // Any action makes the reading stale: read again.
        val again = surface.tapElement(second, 1).problemOrNull()!!
        assertEquals(ActionProblem.ScreenChanged, again)
        assertTrue(again.readAgain)
    }

    @Test
    fun theHandsStaleAndChangedAnswersSayReadAgain() = runTest {
        val r = surface.readScreen().valueOrNull()!!
        // The user touched the screen meanwhile: the hand refuses the reading.
        screen.screenError = HandError.StaleReading("stale")
        assertEquals(ActionProblem.ScreenChanged, surface.tapElement(r, 1).problemOrNull())
        screen.screenError = null
        val r2 = surface.readScreen().valueOrNull()!!
        screen.screenError = HandError.ElementChanged("moved")
        val p = surface.tapElement(r2, 1).problemOrNull()!!
        assertEquals(ActionProblem.ElementChanged, p)
        assertTrue(p.readAgain)
    }

    @Test
    fun aTapOnAKnownElementBecomesAnElementTapAndASwipeAScroll() = runTest {
        surface.readScreen()
        assertEquals(ActionResult.DONE, surface.tap(300f, 150f))
        assertEquals("tapElement:1:false", screen.calls.last())
        surface.readScreen()
        assertEquals(ActionResult.DONE, surface.swipe(500f, 1500f, 500f, 500f, 300))
        assertEquals("scrollElement:2:DOWN", screen.calls.last())
        // Without a fresh reading: a look first, then a plain tap.
        assertEquals(ActionResult.DONE, surface.tap(300f, 150f))
        assertEquals(listOf("read", "tap"), screen.calls.takeLast(2))
    }

    @Test
    fun textGoesThroughTheFocusedFieldAnyUnicode() = runTest {
        assertEquals(ActionResult.DONE, surface.text("안녕하세요 👋"))
        assertEquals(listOf("setFocusedText:INSERT:8"), screen.calls)
        assertFalse(screen.calls.contains("keys"))
        val r = surface.readScreen().valueOrNull()!!
        assertEquals(ActionResult.DONE, surface.setElementText(r, 3, "비밀"))
        assertEquals("setElementText:3:REPLACE", screen.calls.last())
    }

    @Test
    fun replaceAndEditsGoToTheFocusedFieldInTheHand() = runTest {
        assertEquals(ActionResult.DONE, surface.text("", replace = true))
        assertEquals("setFocusedText:REPLACE:0", screen.calls.last())
        val r = surface.readScreen().valueOrNull()!!
        val outcome = surface.editText(FieldEdit.Delete(2))
        assertEquals(EditOutcome(EditResult.DONE, matches = 1), outcome.valueOrNull())
        assertEquals(listOf<FieldEdit>(FieldEdit.Delete(2)), screen.edits)
        assertEquals("editFocusedText", screen.calls.last(), "no look first: the hand checks the screen itself")
        assertEquals(ActionProblem.ScreenChanged, surface.setElementText(r, 3, "x").problemOrNull(), "an edit makes the reading stale")
        screen.textError = HandError.FieldRejectedText("rejected")
        assertEquals(ActionProblem.FieldRejectedText, surface.editText(FieldEdit.SelectAll).problemOrNull())
        screen.textError = null
        screen.screenError = settingsDenied
        assertEquals(ActionProblem.ProtectedScreen(ProtectedArea.SETTINGS, "com.android.settings"), surface.editText(FieldEdit.SelectAll).problemOrNull())
    }

    @Test
    fun textProblemsAreTheirOwn() = runTest {
        screen.textError = HandError.FieldRejectedText("rejected")
        assertEquals(ActionProblem.FieldRejectedText, surface.text("x").problemOrNull())
        screen.textError = HandError.NoFocusedField("none")
        assertEquals(ActionProblem.NoFocusedField, surface.text("x").problemOrNull())
    }

    @Test
    fun aProtectedWindowIsExplainedLikeDirectControlAndNotWorkedAround() = runTest {
        screen.screenError = settingsDenied
        val expected = ActionProblem.ProtectedScreen(ProtectedArea.SETTINGS, "com.android.settings")
        assertEquals(expected, surface.readScreen().problemOrNull())
        // Plain touches, keys, back and launches look first and are refused the same way.
        assertEquals(expected, surface.tap(300f, 150f).problemOrNull())
        assertEquals(expected, surface.swipe(500f, 1500f, 500f, 500f, 300).problemOrNull())
        assertEquals(expected, surface.back().problemOrNull())
        assertEquals(expected, surface.typeKeys("abc").problemOrNull())
        assertEquals(expected, surface.launchApp("com.example.other").problemOrNull())
        assertEquals(expected, surface.text("abc").problemOrNull())
        // Nothing reached the display.
        assertTrue(screen.calls.none { it in setOf("tap", "swipe", "back", "keys", "launch") })
        assertTrue(screen.calls.none { it.startsWith("tapElement") || it.startsWith("scrollElement") })
    }

    @Test
    fun anUnidentifiableWindowFailsClosed() = runTest {
        screen.screenError = HandError.ScreenDenied("denied: category=UNKNOWN_WINDOW")
        assertEquals(ActionProblem.UnknownScreen, surface.readScreen().problemOrNull())
        assertEquals(ActionProblem.UnknownScreen, surface.tap(1f, 1f).problemOrNull())
        assertFalse(screen.calls.contains("tap"))
    }

    @Test
    fun aReaderThatCannotLookDoesNotBlockPlainInput() = runTest {
        screen.screenError = HandError.UiAutomationBusy("busy")
        assertEquals(ActionProblem.ScreenReadingBusy, surface.readScreen().problemOrNull())
        assertEquals(ActionResult.DONE, surface.tap(1f, 1f))
        screen.screenError = HandError.UiAutomationUnavailable("unavailable")
        assertEquals(ActionProblem.ScreenReadingUnavailable, surface.readScreen().problemOrNull())
        assertEquals(ActionResult.DONE, surface.back())
        assertEquals(listOf("read", "read", "tap", "read", "read", "back"), screen.calls)
    }

    @Test
    fun onlyTapirIsRefusedUpFrontOtherAppsFollowTheUsersLevel() = runTest {
        // Tapir's own packages are the one hard block; whether Settings may be opened is the
        // user's level, checked by the pilot before it asks for a launch.
        assertEquals(ActionProblem.ProtectedApp(ProtectedArea.TAPIR), surface.launchApp("app.tapir.agent").problemOrNull())
        assertEquals(ActionProblem.ProtectedApp(ProtectedArea.TAPIR), surface.launchApp("app.tapir.agent.lab.hand").problemOrNull())
        assertTrue(screen.calls.isEmpty())
        assertEquals(ActionResult.DONE, surface.launchApp("com.android.settings"))
        assertEquals(ActionResult.DONE, surface.launchApp("com.google.android.permissioncontroller"))
        assertEquals(listOf("read", "launch", "read", "launch"), screen.calls)
    }

    @Test
    fun neverActsOnTheMainDisplay() = runTest {
        val main = FakeHandScreen(displayId = 0)
        val s = HandSurface(main, CoreLog.NONE, DenyList.standard(DenyList.TAPIR_PREFIX))
        assertEquals(ActionProblem.Failed, s.tap(1f, 1f).problemOrNull())
        assertEquals(ActionProblem.Failed, s.readScreen().problemOrNull())
        assertEquals(ActionProblem.Failed, s.text("x").problemOrNull())
        assertTrue(main.calls.isEmpty())
    }

    @Test
    fun aLaunchRefusedForATaskOnThePhonesScreenSaysWhetherItIsInFront() = runTest {
        screen.launchError = HandError.LaunchRefused("com.android.chrome is open on the main display; refusing visible=true")
        assertEquals(ActionProblem.LaunchRefused(visibleOnMain = true), surface.launchApp("com.android.chrome").problemOrNull())
        screen.launchError = HandError.LaunchRefused("older hand")
        assertEquals(ActionProblem.LaunchRefused(visibleOnMain = null), surface.launchApp("com.android.chrome").problemOrNull())
    }

    @Test
    fun closingOnTheMainScreenGoesToTheHandButNeverForTapir() = runTest {
        assertEquals(ActionResult.DONE, surface.closeOnMainScreen("com.android.chrome"))
        assertEquals(listOf("close:com.android.chrome"), screen.calls, "no look at our display first: nothing is done on it")
        assertEquals(ActionProblem.ProtectedApp(ProtectedArea.TAPIR), surface.closeOnMainScreen("app.tapir.agent").problemOrNull())
        assertEquals(ActionProblem.ProtectedApp(ProtectedArea.TAPIR), surface.closeOnMainScreen("app.tapir.agent.lab.hand").problemOrNull())
        assertEquals(1, screen.calls.size)
        screen.closeError = HandError.PlatformFailure("tasks still there")
        assertEquals(ActionProblem.Failed, surface.closeOnMainScreen("com.android.chrome").problemOrNull())
    }
}
