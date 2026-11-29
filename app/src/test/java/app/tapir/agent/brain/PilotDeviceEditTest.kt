package app.tapir.agent.brain

import app.tapir.agent.core.ActionProblem
import app.tapir.agent.core.ActionResult
import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.CoreConfig
import app.tapir.agent.core.FakeAdb
import app.tapir.agent.core.FakeDirect
import app.tapir.agent.core.FakeDirectOps
import app.tapir.agent.core.FakeEnv
import app.tapir.agent.core.FakeHand
import app.tapir.agent.core.FakePairing
import app.tapir.agent.core.FakeSessions
import app.tapir.agent.core.FakeSurface
import app.tapir.agent.core.ItemBounds
import app.tapir.agent.core.ItemRole
import app.tapir.agent.core.MemoryModeStore
import app.tapir.agent.core.ModeSetting
import app.tapir.agent.core.ScreenItem
import app.tapir.agent.core.ScreenReading
import app.tapir.agent.core.TapirCore
import app.tapir.agent.direct.FieldContent
import app.tapir.agent.direct.model.ElementRole
import app.tapir.agent.direct.model.IntRect
import app.tapir.agent.direct.model.ScreenElement
import app.tapir.agent.direct.model.ScreenSnapshot
import app.tapir.agent.hand.elements.EditOutcome
import app.tapir.agent.hand.elements.EditResult
import app.tapir.agent.hand.elements.FieldEdit
import app.tapir.agent.pilot.CursorTarget
import app.tapir.agent.pilot.DeviceResult
import app.tapir.agent.pilot.LaunchableApp
import app.tapir.agent.pilot.Occurrence
import app.tapir.agent.pilot.Screenshot
import app.tapir.agent.pilot.TextEditRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** type_text's replace and the text edits through the pilot's device, on both surfaces. */
@OptIn(ExperimentalCoroutinesApi::class)
class PilotDeviceEditTest {
    private val hand = FakeHand()
    private val adb = FakeAdb(hand)
    private val direct = FakeDirect()
    private lateinit var scope: CoroutineScope
    private lateinit var main: CoroutineContext

    private val frames = FrameGrabber { Grab.Frame(Screenshot(ByteArray(4), "image/jpeg", 1080, 2340), false) }

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        val d = StandardTestDispatcher(testScheduler)
        scope = CoroutineScope(SupervisorJob() + d)
        main = d
        try {
            body()
        } finally {
            scope.cancel()
        }
    }

    private fun TestScope.core(mode: AgentMode): TapirCore =
        TapirCore(
            scope, adb, hand, FakePairing(), FakeEnv(), FakeSessions(),
            config = CoreConfig(handAttachTimeoutMillis = 5_000, reconnectDelayMillis = 1_000, directIdleEndMillis = 30_000, panelFocusWaitMillis = 1_000),
            direct = direct,
            modes = ModeSetting(MemoryModeStore(mode.name)),
        ).also {
            it.setUiVisible(true)
            advanceUntilIdle()
        }

    private fun device(core: TapirCore) = PilotDevice(
        core = core,
        frames = frames,
        apps = { listOf(LaunchableApp("com.example.maps", "Maps")) },
        limits = { null },
        forbidden = { false },
        currentIntent = { "Fix the address" },
        scope = scope,
        main = main,
    )

    private val replace = TextEditRequest.Replace("Seoul", "Busan", Occurrence.Only)

    // ---- virtual screen ----------------------------------------------------------------------

    private fun reading(password: Boolean = false) = ActionResult.Done(
        ScreenReading(
            1, 1080, 2340, "com.example.maps",
            listOf(
                ScreenItem(
                    1, ItemRole.TEXT_FIELD, null, null, "Address", ItemBounds(0, 0, 100, 100), "com.example.maps",
                    editable = true, focused = true, password = password, multiLine = false,
                ),
            ),
            truncated = false,
        ),
    )

    private suspend fun TestScope.handDevice(): Pair<PilotDevice, FakeSurface> {
        val device = device(core(AgentMode.VIRTUAL_SCREEN))
        device.tap(1f, 1f)
        return device to hand.surfaces.single()
    }

    @Test
    fun virtualScreenReplacesClearsAndEditsTheFocusedField() = runTest {
        val (device, s) = handDevice()
        s.reading = reading()
        assertEquals(DeviceResult.Noted(PilotDevice.TYPED_SINGLE_LINE), device.typeText("Main St", replace = true))
        assertEquals(DeviceResult.Noted(PilotDevice.CLEARED_FIELD), device.typeText("", replace = true))
        assertEquals(listOf("=Main St", "="), s.texts)
        assertEquals(DeviceResult.Noted("replaced 1 match of find"), device.editText(replace))
        s.editResult = ActionResult.Done(EditOutcome(EditResult.AMBIGUOUS, matches = 2))
        assertTrue((device.editText(TextEditRequest.Delete(1)) as DeviceResult.Failed).reason.startsWith("Nothing changed"))
        assertEquals(listOf(FieldEdit.Replace("Seoul", "Busan"), FieldEdit.Delete(1)), s.edits)
    }

    @Test
    fun virtualScreenNeverEditsAPasswordField() = runTest {
        val (device, s) = handDevice()
        s.reading = reading(password = true)
        for (e in listOf(replace, TextEditRequest.SelectAll, TextEditRequest.MoveCursor(CursorTarget.END, 1), TextEditRequest.Delete(1))) {
            assertEquals(DeviceResult.SecretField(PilotDevice.PASSWORD_FIELD), device.editText(e))
        }
        assertEquals(DeviceResult.SecretField(PilotDevice.PASSWORD_FIELD), device.typeText("", replace = true))
        assertTrue(s.edits.isEmpty())
        assertTrue(s.texts.isEmpty())
    }

    @Test
    fun virtualScreenEditWithoutAFieldSaysSo() = runTest {
        val (device, s) = handDevice()
        s.reading = reading()
        s.editResult = ActionResult.NotDone(ActionProblem.NoFocusedField)
        assertEquals(DeviceResult.Failed("No text field is focused. Tap the field first."), device.editText(TextEditRequest.SelectAll))
    }

    // ---- direct control ----------------------------------------------------------------------

    private suspend fun TestScope.directDevice(password: Boolean = false): Pair<PilotDevice, FakeDirectOps> {
        val device = device(core(AgentMode.DIRECT_CONTROL))
        device.tap(1f, 1f)
        runCurrent()
        val ops = direct.sessions.single()
        val s = ops.snapshot
        val field = ScreenElement(
            1, ElementRole.TEXT_FIELD, null, null, "Address", IntRect(0, 0, 1080, 200), "com.example.app",
            editable = true, focused = true, password = password, multiLine = false,
        )
        ops.snapshot = ScreenSnapshot(s.id, s.screen, s.foregroundPackage, listOf(field), s.truncated, s.uptimeMillis)
        return device to ops
    }

    @Test
    fun directControlPlansTheEditOnTheFieldAndReportsCountsOnly() = runTest {
        val (device, ops) = directDevice()
        ops.field = FieldContent("12 Seoul Road, Seoul", 0, 0)
        val ambiguous = device.editText(replace) as DeviceResult.Failed
        assertTrue("occurs 2 times" in ambiguous.reason)
        assertTrue("Road" !in ambiguous.reason, "the field's text is never in a result")
        assertTrue(ops.changes.isEmpty(), "nothing written")
        assertEquals(DeviceResult.Noted("replaced 1 match of find"), device.editText(TextEditRequest.Replace("Seoul", "Busan", Occurrence.Nth(2))))
        assertEquals("12 Seoul Road, Busan", ops.changes.single().text)
        ops.field = FieldContent("hello", 5, 5)
        assertEquals(DeviceResult.Noted("deleted 2 characters before the cursor"), device.editText(TextEditRequest.Delete(2)))
        assertEquals("hel", ops.changes.last().text)
        assertEquals(DeviceResult.Noted(PilotDevice.TYPED_SINGLE_LINE), device.typeText("x", replace = true))
        assertEquals("enterText:REPLACE", ops.calls.last())
    }

    @Test
    fun directControlNeverEditsAPasswordField() = runTest {
        val (device, ops) = directDevice(password = true)
        ops.field = FieldContent("hunter2", 7, 7)
        assertEquals(DeviceResult.SecretField(PilotDevice.PASSWORD_FIELD), device.editText(TextEditRequest.Delete(1)))
        assertTrue("edit" !in ops.calls)
    }
}
