package app.tapir.agent.pilot

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** press_enter: the tool, its batching rule, the run and its safety checks. */
class PressEnterTest {

    private fun Harness.started() = apply { brain.thenActions(openApp("Maps")) }

    // ---- parsing ---------------------------------------------------------------------------

    @Test
    fun pressEnterParsesWithTheCommonScreenFields() {
        val p = ActionParser(CoordinateConvention.PIXELS, ScreenSize(1080, 2400))
        val a = assertIs<Action.PressEnter>(assertIs<Parsed.Ok>(p.parse(pressEnter("Search for cafes", "risky" to true))).action)
        assertEquals("Search for cafes", a.meta.intent)
        assertTrue(a.meta.risky)
    }

    @Test
    fun pressEnterWithMissingOrWrongTypedFieldsIsExplained() {
        val p = ActionParser(CoordinateConvention.PIXELS, ScreenSize(1080, 2400))
        val missing = assertIs<Parsed.Invalid>(p.parse(ToolCall("1", ToolNames.PRESS_ENTER, buildJsonObject { })))
        assertTrue("press_enter: \"intent\" is missing." == missing.problem, missing.problem)
        val empty = assertIs<Parsed.Invalid>(p.parse(ToolCall("2", ToolNames.PRESS_ENTER, buildJsonObject { put("intent", " ") })))
        assertTrue("\"intent\" is empty" in empty.problem, empty.problem)
        val flag = assertIs<Parsed.Invalid>(
            p.parse(ToolCall("3", ToolNames.PRESS_ENTER, buildJsonObject { put("intent", "Go"); put("risky", JsonPrimitive("yes")) })),
        )
        assertTrue("\"risky\" must be true or false" in flag.problem, flag.problem)
    }

    @Test
    fun pressEnterIsAScreenToolThatChangesTheScreen() {
        assertTrue(ToolNames.PRESS_ENTER in ToolNames.SCREEN)
        assertTrue(ToolNames.PRESS_ENTER in ToolNames.CHANGING)
        val spec = Tools.specs(CoordinateConvention.PIXELS).single { it.name == ToolNames.PRESS_ENTER }
        assertTrue("single-line field runs its action" in spec.description && "multi-line field gets a new line" in spec.description)
        val type = Tools.specs(CoordinateConvention.PIXELS).single { it.name == ToolNames.TYPE_TEXT }
        assertTrue("always just a line break" in type.description && "never submits" in type.description)
    }

    // ---- running ---------------------------------------------------------------------------

    @Test
    fun typeThenEnterRunsAndTheNoteReachesTheModel() = runTest {
        val h = Harness(this).started()
        h.device.results += listOf(DeviceResult.Done, DeviceResult.Done, DeviceResult.Noted("pressed Enter in a single-line field"))
        h.brain.thenActions(typeText("cafes"), pressEnter("Search for cafes")).thenActions(finishCall())
        h.pilot.send("find cafes")
        h.settle()
        assertEquals(listOf("open com.example.maps", "type cafes", "enter"), h.device.actions)
        assertTrue("press_enter → done: pressed Enter in a single-line field" in h.brain.steps.last().text, h.brain.steps.last().text)
    }

    @Test
    fun pressEnterMayOnlyComeLastInABatch() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(pressEnter(), tap(1, 1)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        assertTrue("press_enter, open_app, back, home and wait may only come last in a batch." in h.brain.steps.last().text)
    }

    @Test
    fun aRefusedEnterIsAFailureTheModelIsToldAbout() = runTest {
        val h = Harness(this).started()
        h.device.results += listOf(DeviceResult.Done, DeviceResult.Failed("There is no focused input field to press Enter in."))
        h.brain.thenActions(pressEnter()).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertTrue("press_enter → failed: There is no focused input field" in h.brain.steps.last().text)
    }

    @Test
    fun pressEnterIsNotRunOnAnEmptyScreen() = runTest {
        val h = Harness(this)
        h.device.nextCapture = { Capture.Empty }
        h.brain.thenActions(pressEnter()).thenActions(finishCall())
        h.pilot.send("search")
        h.settle()
        assertTrue(h.device.actions.isEmpty())
        assertTrue(TaskRunner.EMPTY_NOT_RUN in h.brain.steps.last().text)
    }

    // ---- safety ----------------------------------------------------------------------------

    @Test
    fun pressEnterFlaggedRiskyIsHeldForConfirmationThenRuns() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(pressEnter("Send the message", "risky" to true, "risk_reason" to "Sends it to Mina")).thenActions(finishCall())
        h.pilot.send("tell Mina")
        h.settle()
        val c = h.ui.confirms.single()
        assertTrue(ConfirmCause.MODEL_FLAGGED in c.causes)
        assertEquals("Sends it to Mina", c.reason)
        assertEquals(listOf("open com.example.maps", "enter"), h.device.actions)
    }

    @Test
    fun pressEnterWithRiskyWordingIsHeldWithoutTheFlag() = runTest {
        val h = Harness(this).started()
        h.ui.approve = { false }
        h.brain.thenActions(pressEnter("Press Enter to pay")).thenActions(finishCall("Not paid", false))
        h.pilot.send("pay")
        h.settle()
        assertEquals(setOf(ConfirmCause.RISKY_WORDING), h.ui.confirms.single().causes)
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        assertTrue("not run: the user did not approve it" in h.brain.steps.last().text)
    }

    @Test
    fun pressEnterOnASecretStepIsRefusedInCode() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(pressEnter("Submit the password")).thenActions(finishCall())
        h.pilot.send("log in")
        h.settle()
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        assertTrue("your next step is hand_over" in h.brain.steps.last().text)
    }

    @Test
    fun pressEnterInAnExtraConfirmAppIsConfirmed() = runTest {
        val h = Harness(this)
        h.policy.levels["com.example.maps"] = AppLevel.EXTRA_CONFIRM
        h.brain.thenActions(openApp("Maps")).thenActions(typeText("cafes")).thenActions(pressEnter()).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(setOf(ConfirmCause.APP_EXTRA_CONFIRM), h.ui.confirms.single().causes)
        assertEquals(listOf("open com.example.maps", "type cafes", "enter"), h.device.actions)
    }

    @Test
    fun pressEnterInAForbiddenForegroundAppIsRefused() = runTest {
        val h = Harness(this)
        h.policy.levels["com.example.bank"] = AppLevel.FORBIDDEN
        h.device.foreground = "com.example.bank"
        h.brain.thenActions(waitCall(1)).thenActions(pressEnter()).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertTrue("enter" !in h.device.actions)
    }

    // ---- text protocol ---------------------------------------------------------------------

    @Test
    fun pressEnterRoundTripsThroughTheTextProtocol() {
        val tools = Tools.specs(CoordinateConvention.PIXELS)
        val text = ToolText.render(tools)
        assertTrue("press_enter" in text)
        val calls = ToolText.parse("""{"action": "press_enter", "intent": "Search"}""", tools.map { it.name }.toSet())
        val call = calls.single()
        assertEquals(ToolNames.PRESS_ENTER, call.name)
        val a = assertIs<Parsed.Ok>(ActionParser(CoordinateConvention.PIXELS, ScreenSize(1080, 2400)).parse(call)).action
        assertIs<Action.PressEnter>(a)
    }
}
