package app.tapir.agent.brain

import app.tapir.agent.core.ActionProblem
import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.BlockReason
import app.tapir.agent.core.CoreState
import app.tapir.agent.core.CoreConfig
import app.tapir.agent.core.FakeAdb
import app.tapir.agent.core.FakeDirect
import app.tapir.agent.core.FakeDirectOps
import app.tapir.agent.core.FakeEnv
import app.tapir.agent.core.FakeHand
import app.tapir.agent.core.FakePairing
import app.tapir.agent.core.FakeSessions
import app.tapir.agent.core.MemoryModeStore
import app.tapir.agent.core.ModeSetting
import app.tapir.agent.core.ProtectedArea
import app.tapir.agent.core.TapirCore
import app.tapir.agent.direct.WindowSummary
import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.core.WindowKind
import app.tapir.agent.direct.model.IntRect
import app.tapir.agent.pilot.AppRef
import app.tapir.agent.pilot.Capture
import app.tapir.agent.pilot.LaunchableApp
import app.tapir.agent.pilot.Screenshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The first capture of a direct session waits for Tapir's own activity to step aside (it moves
 * back when the session starts, and nobody waits for that), and only for that.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PilotDeviceDirectStartTest {
    private val hand = FakeHand()
    private val adb = FakeAdb(hand)
    private val direct = FakeDirect()
    private val ops = FakeDirectOps(7)
    private lateinit var scope: CoroutineScope
    private lateinit var main: CoroutineContext
    private val logs = mutableListOf<String>()

    /** What the module answers for each grab, in order; the last one repeats. */
    private var grabAnswers: List<Grab> = listOf(frame())
    private var grabs = 0

    private fun frame() = Grab.Frame(Screenshot(ByteArray(4), "image/jpeg", 1080, 2340), false)

    private val frames = FrameGrabber { grabAnswers[minOf(grabs++, grabAnswers.lastIndex)] }

    private fun window(pkg: String) =
        WindowSummary(1, WindowKind.APPLICATION, 1, IntRect(0, 0, 1080, 2340), pkg, active = true, focused = true, readable = true, deniedCategory = null)

    private fun showing(pkg: String) {
        ops.windowList = listOf(window(pkg))
    }

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        val d = StandardTestDispatcher(testScheduler)
        scope = CoroutineScope(SupervisorJob() + d)
        main = d
        direct.openResult = { DirectResult.Ok(ops) }
        try {
            body()
        } finally {
            scope.cancel()
        }
    }

    /** Tapir's chat is in front (started) when the session opens, as on the phone. */
    private fun TestScope.core(): TapirCore =
        TapirCore(
            scope, adb, hand, FakePairing(), FakeEnv(), FakeSessions(),
            config = CoreConfig(handAttachTimeoutMillis = 5_000, reconnectDelayMillis = 1_000, directIdleEndMillis = 60_000, panelFocusWaitMillis = 1_000),
            direct = direct,
            modes = ModeSetting(MemoryModeStore(AgentMode.DIRECT_CONTROL.name)),
        ).also {
            it.setUiVisible(true)
            advanceUntilIdle()
        }

    private fun device(core: TapirCore) = PilotDevice(
        core = core,
        frames = frames,
        apps = { listOf(LaunchableApp("com.example.maps", "Maps"), LaunchableApp(WALLET, "Samsung Wallet")) },
        limits = { null },
        forbidden = { it == OWN },
        currentIntent = { "Look" },
        scope = scope,
        main = main,
        ownPackage = OWN,
        log = { logs += it },
    )

    @Test
    fun directControlHasAHomeScreen() = runTest {
        assertNull(device(core()).noHomeScreen(), "home stays among the tools in direct control")
    }

    @Test
    fun theFirstCaptureWaitsUntilTapirHasLeft() = runTest {
        val core = core()
        val device = device(core)
        showing(OWN)
        scope.launch {
            delay(300)
            core.setUiVisible(false)
            showing(MAPS)
        }
        val start = testScheduler.currentTime
        assertIs<Capture.Frame>(device.capture())
        assertEquals(300, testScheduler.currentTime - start)
        assertEquals(1, grabs)
        assertTrue(logs.single().startsWith("direct start: tapir ui left, tries=1"))
    }

    @Test
    fun tapirStillInFrontAfterTheBoundGoesOnAsBefore() = runTest {
        val device = device(core())
        showing(OWN)
        val start = testScheduler.currentTime
        assertEquals(Capture.Forbidden(AppRef(OWN, OWN)), device.capture())
        assertEquals(
            PilotDevice.TAPIR_LEAVE_MILLIS + PilotDevice.TAPIR_LEAVE_RETRIES * PilotDevice.TAPIR_LEAVE_POLL_MILLIS,
            testScheduler.currentTime - start,
        )
        assertTrue(testScheduler.currentTime - start <= 2_000)
        assertEquals(0, grabs, "Tapir's own screen is never captured")
        assertTrue("still shown" in logs.single() && "tapir in front=true" in logs.single())
    }

    @Test
    fun tapirsLeavingWindowRefusedByTheModuleIsLookedAtAgain() = runTest {
        val core = core()
        core.setUiVisible(false)
        val device = device(core)
        showing(MAPS)
        val tapir = Grab.Problem(ActionProblem.ProtectedScreen(ProtectedArea.TAPIR))
        grabAnswers = listOf(tapir, tapir, frame())
        val start = testScheduler.currentTime
        assertIs<Capture.Frame>(device.capture())
        assertEquals(2 * PilotDevice.TAPIR_LEAVE_POLL_MILLIS, testScheduler.currentTime - start)
        assertEquals(3, grabs)
    }

    @Test
    fun otherRefusalsAreAnsweredAtOnce() = runTest {
        val device = device(core().also { it.setUiVisible(false) })
        showing(MAPS)
        grabAnswers = listOf(Grab.Problem(ActionProblem.ProtectedScreen(ProtectedArea.SETTINGS)), frame())
        val start = testScheduler.currentTime
        assertEquals(Capture.Forbidden(null), device.capture())
        assertEquals(0, testScheduler.currentTime - start)
        assertEquals(1, grabs, "a protected screen other than Tapir's is not retried")
    }

    @Test
    fun anUnidentifiedWindowIsSaidAsSuch() = runTest {
        val device = device(core().also { it.setUiVisible(false) })
        showing(MAPS)
        grabAnswers = listOf(Grab.Problem(ActionProblem.UnknownScreen), frame())
        assertEquals(Capture.Unidentified, device.capture())
        assertEquals(1, grabs, "the module already waited it out")
    }

    @Test
    fun noAppWindowInFrontIsNotCapturedAndNotTouched() = runTest {
        val device = device(core().also { it.setUiVisible(false) })
        ops.windowList = emptyList() // the windows were read, but no app window is among them
        val start = testScheduler.currentTime
        assertEquals(Capture.Unidentified, device.capture())
        assertEquals(0, grabs, "no frame for the model")
        assertEquals((PilotDevice.FOREGROUND_TRIES - 1) * PilotDevice.FOREGROUND_RETRY_MILLIS, testScheduler.currentTime - start, "looked again briefly first")
        assertNull(device.foregroundApp(), "unknown: :pilot refuses touches and typing")
        showing(MAPS)
        assertIs<Capture.Frame>(device.capture())
        assertEquals(MAPS, device.foregroundApp())
    }

    @Test
    fun coveredSmallWindowsReachTheModelByName() = runTest {
        val device = device(core().also { it.setUiVisible(false) })
        showing(MAPS)
        grabAnswers = listOf(Grab.Frame(Screenshot(ByteArray(4), "image/jpeg", 1080, 2340), false, covered = listOf(WALLET, "com.example.chathead")))
        val c = assertIs<Capture.Frame>(device.capture())
        assertEquals(
            listOf(AppRef(WALLET, "Samsung Wallet"), AppRef("com.example.chathead", "com.example.chathead")),
            c.covered,
            "an app without a launcher entry is named by its package",
        )
    }

    @Test
    fun onlyTheFirstCaptureOfASessionWaits() = runTest {
        val core = core()
        core.setUiVisible(false)
        val device = device(core)
        showing(MAPS)
        assertIs<Capture.Frame>(device.capture())
        // The user opens Tapir again during the session: answered at once, as before.
        core.setUiVisible(true)
        showing(OWN)
        val start = testScheduler.currentTime
        assertIs<Capture.Forbidden>(device.capture())
        assertEquals(0, testScheduler.currentTime - start)
    }

    @Test
    fun aDeniedWindowIsNamed_theBlockReachesTheCore_andAClearScreenClearsIt() = runTest {
        val core = core().also { it.setUiVisible(false) }
        val device = device(core)
        showing(MAPS)
        grabAnswers = listOf(
            Grab.Problem(ActionProblem.ProtectedScreen(ProtectedArea.EXCLUDED, WALLET, coverable = true)),
            frame(),
        )
        assertEquals(Capture.Forbidden(AppRef(WALLET, "Samsung Wallet"), smallWindow = true), device.capture())
        assertEquals(BlockReason.ForbiddenApp(WALLET, "Samsung Wallet", smallWindow = true), (core.state.value as CoreState.ScreenActive).blocked)
        assertIs<Capture.Frame>(device.capture())
        assertEquals(null, (core.state.value as CoreState.ScreenActive).blocked)
        // What the model reads when a tap is refused for the same window.
        val reason = DeviceMapping.reason(ActionProblem.ProtectedScreen(ProtectedArea.EXCLUDED, WALLET))
        assertTrue("$WALLET, an app that is set to Forbidden for Tapir" in reason && "ask the user" in reason)
        assertTrue("go back" !in reason && "protects" !in reason)
    }

    companion object {
        const val OWN = "app.tapir.agent"
        const val MAPS = "com.example.maps"
        const val WALLET = "com.samsung.android.spay"
    }
}
