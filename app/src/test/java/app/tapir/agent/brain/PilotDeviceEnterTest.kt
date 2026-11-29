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
import app.tapir.agent.core.FieldInput
import app.tapir.agent.core.ItemBounds
import app.tapir.agent.core.ItemRole
import app.tapir.agent.core.MemoryModeStore
import app.tapir.agent.core.ModeSetting
import app.tapir.agent.core.ScreenItem
import app.tapir.agent.core.ScreenReading
import app.tapir.agent.core.TapirCore
import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.core.Refusal
import app.tapir.agent.direct.model.ElementRole
import app.tapir.agent.direct.model.IntRect
import app.tapir.agent.direct.model.ScreenElement
import app.tapir.agent.direct.model.ScreenSnapshot
import app.tapir.agent.pilot.DeviceResult
import app.tapir.agent.pilot.FieldKind
import app.tapir.agent.pilot.LaunchableApp
import app.tapir.agent.pilot.Screenshot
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

/**
 * Typing and Enter through the pilot's device on both surfaces (fake hand, fake direct module):
 * the password guard, and the note on what kind of field took the text or the Enter.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PilotDeviceEnterTest {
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
        currentIntent = { "Search" },
        scope = scope,
        main = main,
    )

    // ---- virtual screen (hand) ---------------------------------------------------------------

    private fun reading(
        password: Boolean = false,
        multiLine: Boolean? = false,
        focused: Boolean = true,
        input: FieldInput? = null,
        hint: String? = "Search",
    ) = ActionResult.Done(
        ScreenReading(
            1, 1080, 2340, "com.example.maps",
            listOf(
                ScreenItem(
                    1, ItemRole.TEXT_FIELD, null, null, hint, ItemBounds(0, 0, 100, 100), "com.example.maps",
                    editable = true, focused = focused, password = password, multiLine = multiLine, input = input,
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
    fun virtualScreenNeverPressesEnterInAPasswordField() = runTest {
        val (device, s) = handDevice()
        s.reading = reading(password = true)
        assertEquals(DeviceResult.SecretField(PilotDevice.PASSWORD_FIELD), device.pressEnter())
        assertEquals(0, s.enters)
    }

    @Test
    fun virtualScreenNotesTheKindOfFieldAfterTypingAndEnter() = runTest {
        val (device, s) = handDevice()
        s.reading = reading(multiLine = false)
        assertEquals(DeviceResult.Noted(PilotDevice.TYPED_SINGLE_LINE), device.typeText("cafes"))
        assertEquals(DeviceResult.Noted(PilotDevice.ENTER_SINGLE_LINE), device.pressEnter())
        s.reading = reading(multiLine = true)
        assertEquals(DeviceResult.Noted(PilotDevice.TYPED_MULTI_LINE), device.typeText("hi\nthere"))
        assertEquals(DeviceResult.Noted(PilotDevice.ENTER_MULTI_LINE), device.pressEnter(), "still pressed, but it says it did not submit")
        // Unknown (web content): nothing extra, no guess.
        s.reading = reading(multiLine = null)
        assertEquals(DeviceResult.Done, device.typeText("x"))
        assertEquals(DeviceResult.Done, device.pressEnter())
        // No reading: nothing extra either, and Enter is still pressed.
        s.reading = ActionResult.NotDone(ActionProblem.ScreenReadingBusy)
        assertEquals(DeviceResult.Done, device.pressEnter())
        assertEquals(4, s.enters)
        assertEquals(listOf("cafes", "hi\nthere", "x"), s.texts, "a line break is typed as it is")
    }

    @Test
    fun virtualScreenSaysWhatTheFocusedFieldIsFor() = runTest {
        val (device, s) = handDevice()
        s.reading = reading(input = FieldInput.ADDRESS, hint = "Search or type web address")
        assertEquals(FieldKind.ADDRESS, device.focusedFieldKind())
        s.reading = reading(input = FieldInput.EMAIL, hint = "Search")
        assertEquals(FieldKind.EMAIL, device.focusedFieldKind(), "an e-mail field is never an address or search field")
        s.reading = reading(input = FieldInput.OTHER, hint = "검색어 입력")
        assertEquals(FieldKind.SEARCH, device.focusedFieldKind())
        s.reading = reading(input = null, hint = "Search")
        assertEquals(FieldKind.SEARCH, device.focusedFieldKind(), "a web page's search box says so in its label")
        s.reading = reading(input = FieldInput.OTHER, hint = "Email or phone")
        assertEquals(FieldKind.OTHER, device.focusedFieldKind())
        s.reading = reading(input = null, hint = "Email or phone")
        assertEquals(null, device.focusedFieldKind())
        s.reading = reading(input = FieldInput.ADDRESS, password = true)
        assertEquals(FieldKind.OTHER, device.focusedFieldKind(), "a password field is never an address field")
        s.reading = reading(input = FieldInput.ADDRESS, focused = false)
        assertEquals(null, device.focusedFieldKind(), "no focused field")
        s.reading = ActionResult.NotDone(ActionProblem.ScreenReadingBusy)
        assertEquals(null, device.focusedFieldKind(), "no reading")
        assertTrue(s.texts.isEmpty())
    }

    @Test
    fun virtualScreenEnterThatFailsIsAFailure() = runTest {
        val (device, s) = handDevice()
        s.reading = reading()
        s.enterResult = ActionResult.NotDone(ActionProblem.ActionFailed)
        assertTrue(device.pressEnter() is DeviceResult.Failed)
    }

    // ---- direct control -----------------------------------------------------------------------

    private fun field(
        password: Boolean = false,
        multiLine: Boolean? = false,
        input: app.tapir.agent.direct.model.FieldInput? = null,
        hint: String = "Message",
    ) =
        ScreenElement(
            1, ElementRole.TEXT_FIELD, null, null, hint, IntRect(0, 0, 1080, 200), "com.example.app",
            editable = true, focused = true, password = password, multiLine = multiLine, input = input,
        )

    private suspend fun TestScope.directDevice(): Pair<PilotDevice, FakeDirectOps> {
        val device = device(core(AgentMode.DIRECT_CONTROL))
        device.tap(1f, 1f)
        runCurrent()
        return device to direct.sessions.single()
    }

    private fun FakeDirectOps.show(vararg elements: ScreenElement) {
        val s = snapshot
        snapshot = ScreenSnapshot(s.id, s.screen, s.foregroundPackage, elements.toList(), s.truncated, s.uptimeMillis)
    }

    @Test
    fun directControlNeverPressesEnterInAPasswordField() = runTest {
        val (device, ops) = directDevice()
        ops.show(field(password = true))
        assertEquals(DeviceResult.SecretField(PilotDevice.PASSWORD_FIELD), device.pressEnter())
        assertEquals(DeviceResult.SecretField(PilotDevice.PASSWORD_FIELD), device.typeText("hunter2"))
        assertTrue("imeEnter" !in ops.calls)
    }

    @Test
    fun directControlSaysWhatTheFocusedFieldIsFor() = runTest {
        val (device, ops) = directDevice()
        ops.show(field(input = app.tapir.agent.direct.model.FieldInput.ADDRESS, hint = "Search or type web address"))
        assertEquals(FieldKind.ADDRESS, device.focusedFieldKind())
        ops.show(field(input = app.tapir.agent.direct.model.FieldInput.EMAIL, hint = "Search"))
        assertEquals(FieldKind.EMAIL, device.focusedFieldKind())
        ops.show(field(input = app.tapir.agent.direct.model.FieldInput.OTHER, hint = "검색"))
        assertEquals(FieldKind.SEARCH, device.focusedFieldKind())
        ops.show(field(input = app.tapir.agent.direct.model.FieldInput.OTHER, hint = "로그인 아이디 검색"))
        assertEquals(FieldKind.OTHER, device.focusedFieldKind(), "a label with sign-in wording is no search field")
        ops.show(field(input = null))
        assertEquals(null, device.focusedFieldKind())
        ops.show(field(input = app.tapir.agent.direct.model.FieldInput.ADDRESS), field(input = app.tapir.agent.direct.model.FieldInput.ADDRESS).copy(number = 2))
        assertEquals(null, device.focusedFieldKind(), "several focused fields are not guessed between")
    }

    @Test
    fun directControlNotesTheKindOfField() = runTest {
        val (device, ops) = directDevice()
        ops.show(field(multiLine = false))
        assertEquals(DeviceResult.Noted(PilotDevice.ENTER_SINGLE_LINE), device.pressEnter())
        ops.show(field(multiLine = true))
        assertEquals(DeviceResult.Noted(PilotDevice.ENTER_MULTI_LINE), device.pressEnter())
        ops.show(field(multiLine = null))
        assertEquals(DeviceResult.Done, device.pressEnter())
        assertEquals(3, ops.calls.count { it == "imeEnter" })
    }

    @Test
    fun directControlSaysClearlyWhenThereIsNoFieldToPressEnterIn() = runTest {
        val (device, ops) = directDevice()
        ops.show()
        ops.answer = { if (it == "imeEnter") DirectResult.Refused(Refusal.NoFocusedField) else null }
        assertEquals(DeviceResult.Failed(PilotDevice.NO_FIELD_FOR_ENTER), device.pressEnter())
    }

    @Test
    fun directControlSaysWhenTheFieldDoesNotTakeEnterAndWhatKindItIs() = runTest {
        val (device, ops) = directDevice()
        ops.answer = { if (it == "imeEnter") DirectResult.Refused(Refusal.ActionUnsupported) else null }
        ops.show(field(multiLine = true))
        assertEquals(DeviceResult.Failed("${PilotDevice.NO_ENTER_IN_FIELD} ${PilotDevice.IN_MULTI_LINE}"), device.pressEnter())
        ops.show(field(multiLine = false))
        assertEquals(DeviceResult.Failed("${PilotDevice.NO_ENTER_IN_FIELD} ${PilotDevice.IN_SINGLE_LINE}"), device.pressEnter())
        ops.show(field(multiLine = null))
        assertEquals(DeviceResult.Failed(PilotDevice.NO_ENTER_IN_FIELD), device.pressEnter())
    }
}
