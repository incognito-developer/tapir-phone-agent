package app.tapir.agent.core

import app.tapir.agent.adb.AdbEndpoint
import app.tapir.agent.adb.AdbException
import app.tapir.agent.adb.PairingProblem
import app.tapir.agent.adb.PairingState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The core with the virtual-screen backend (the default mode). */
@OptIn(ExperimentalCoroutinesApi::class)
class TapirCoreTest {
    private val hand = FakeHand()
    private val adb = FakeAdb(hand)
    private val pairing = FakePairing()
    private val env = FakeEnv()
    private val sessions = FakeSessions()

    /**
     * The core's own scope on the test scheduler. Not backgroundScope: advanceUntilIdle() does
     * not run background work. Cancelled when the test body ends.
     */
    private var coreScope: CoroutineScope? = null

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        coreScope = scope
        try {
            body()
        } finally {
            scope.cancel()
        }
    }

    private fun TestScope.core(): TapirCore =
        TapirCore(coreScope!!, adb, hand, pairing, env, sessions, config = CoreConfig(handAttachTimeoutMillis = 5_000, reconnectDelayMillis = 1_000))
            .also { runCurrent() }

    private fun TestScope.events(core: TapirCore): MutableList<CoreEvent> {
        val list = mutableListOf<CoreEvent>()
        coreScope!!.launch { core.events.collect { list += it } }
        runCurrent()
        return list
    }

    private fun vs(b: BackendStatus) = CoreState.NoScreen(AgentMode.VIRTUAL_SCREEN, b)
    private fun needs(n: SetupNeed) = vs(BackendStatus.Needs(n))
    private val ready = vs(BackendStatus.Ready)
    private val offline = needs(SetupNeed.Connect)

    private fun TapirCore.errorReason() = ((state.value as CoreState.NoScreen).backend as BackendStatus.Error).reason

    private fun TestScope.readyCore(): TapirCore {
        val c = core()
        c.setUiVisible(true)
        advanceUntilIdle()
        assertEquals(ready, c.state.value)
        return c
    }

    // ---- prerequisites -----------------------------------------------------------------------

    @Test
    fun notificationsBlockedComesFirst() = runTest {
        env.notifications = false
        adb.wirelessDebugging = false
        env.pairedFlag = false
        assertEquals(needs(SetupNeed.NotificationPermission), core().state.value)
    }

    @Test
    fun wirelessDebuggingOffReportsDeveloperOptions() = runTest {
        adb.wirelessDebugging = false
        adb.developerOptions = false
        assertEquals(needs(SetupNeed.WirelessDebuggingOff(developerOptionsOn = false)), core().state.value)
    }

    @Test
    fun neverPairedDoesNotTryToConnect() = runTest {
        env.pairedFlag = false
        val c = core()
        c.setUiVisible(true)
        advanceUntilIdle()
        assertEquals(needs(SetupNeed.NotPaired(NotPairedReason.NEVER_PAIRED)), c.state.value)
        assertEquals(0, adb.starts)
    }

    @Test
    fun pairedButInvisibleStaysOffline() = runTest {
        val c = core()
        advanceUntilIdle()
        assertEquals(offline, c.state.value)
        assertEquals(0, adb.starts)
    }

    @Test
    fun becomingVisibleConnectsAndStartsTheHand() = runTest {
        val seen = mutableListOf<CoreState>()
        val c = core()
        coreScope!!.launch { c.state.collect { seen += it } }
        runCurrent()
        adb.behaviour = { onConnected ->
            kotlinx.coroutines.delay(10)
            onConnected()
            kotlinx.coroutines.delay(10)
            hand.status.value = HandStatus.Starting
            kotlinx.coroutines.delay(10)
            hand.status.value = HandStatus.Connected
        }
        c.setUiVisible(true)
        advanceUntilIdle()
        assertEquals(
            listOf<CoreState>(offline, vs(BackendStatus.Working(WorkingStep.CONNECTING)), vs(BackendStatus.Working(WorkingStep.STARTING_HAND)), ready),
            seen,
        )
        assertEquals(1, adb.starts)
    }

    @Test
    fun rejectedKeyMeansNotPairedAgain() = runTest {
        adb.behaviour = { throw AdbException.NotPaired() }
        val c = core()
        c.setUiVisible(true)
        advanceUntilIdle()
        assertEquals(needs(SetupNeed.NotPaired(NotPairedReason.KEY_REJECTED)), c.state.value)
        assertFalse(env.pairedFlag)
    }

    @Test
    fun connectTimeoutIsAnErrorAndIsNotRetriedOnItsOwn() = runTest {
        adb.behaviour = { throw AdbException.Timeout("slow") }
        val c = core()
        c.setUiVisible(true)
        advanceUntilIdle()
        assertEquals(ErrorReason.CONNECT_TIMEOUT, c.errorReason())
        c.setUiVisible(false)
        c.setUiVisible(true)
        advanceUntilIdle()
        assertEquals(1, adb.starts)
        // An explicit retry does try again.
        adb.behaviour = FakeAdb(hand).behaviour
        c.connect()
        advanceUntilIdle()
        assertEquals(ready, c.state.value)
    }

    @Test
    fun serviceNotFoundWithWirelessDebuggingOffIsReportedAsOff() = runTest {
        adb.behaviour = { adb.wirelessDebugging = false; throw AdbException.ConnectServiceNotFound() }
        val c = core()
        c.setUiVisible(true)
        advanceUntilIdle()
        assertIs<SetupNeed.WirelessDebuggingOff>(((c.state.value as CoreState.NoScreen).backend as BackendStatus.Needs).need)
    }

    @Test
    fun handThatNeverAttachesTimesOut() = runTest {
        adb.behaviour = { onConnected -> onConnected(); hand.status.value = HandStatus.Starting }
        val c = core()
        c.setUiVisible(true)
        advanceUntilIdle()
        assertEquals(ErrorReason.HAND_START_FAILED, c.errorReason())
        assertEquals(1, hand.launchFailures.size)
    }

    @Test
    fun launchShellFailureIsHandStartFailed() = runTest {
        adb.behaviour = { onConnected -> onConnected(); throw HandLaunchException("exit 1") }
        val c = core()
        c.setUiVisible(true)
        advanceUntilIdle()
        assertEquals(ErrorReason.HAND_START_FAILED, c.errorReason())
    }

    // ---- pairing -----------------------------------------------------------------------------

    @Test
    fun pairingFlowEndsConnected() = runTest {
        env.pairedFlag = false
        pairing.state.value = PairingState.Paired("old-guid") // left over from an earlier run
        val c = core()
        c.setUiVisible(true)
        c.startPairing()
        runCurrent()
        // The stale Paired must not count.
        assertEquals(needs(SetupNeed.Pairing(PairingStep.WAITING_FOR_DIALOG)), c.state.value)
        pairing.state.value = PairingState.Searching()
        runCurrent()
        pairing.state.value = PairingState.AwaitingCode(AdbEndpoint(37000))
        runCurrent()
        assertEquals(needs(SetupNeed.Pairing(PairingStep.WAITING_FOR_CODE)), c.state.value)
        pairing.state.value = PairingState.AwaitingCode(AdbEndpoint(37000), lastError = "wrong", problem = PairingProblem.WRONG_CODE)
        runCurrent()
        val s = needs(SetupNeed.Pairing(PairingStep.WAITING_FOR_CODE, PairingProblem.WRONG_CODE))
        assertEquals(s, c.state.value)
        assertTrue((s.backend as BackendStatus.Needs).need.let { it is SetupNeed.Pairing && it.lastAttemptFailed })
        pairing.state.value = PairingState.Pairing(AdbEndpoint(37000))
        runCurrent()
        assertEquals(needs(SetupNeed.Pairing(PairingStep.EXCHANGING)), c.state.value)
        pairing.state.value = PairingState.Paired("guid")
        advanceUntilIdle()
        assertTrue(env.pairedFlag)
        assertEquals(ready, c.state.value)
    }

    @Test
    fun pairingFailureCarriesItsProblemAndCancelStops() = runTest {
        env.pairedFlag = false
        val c = core()
        c.startPairing()
        pairing.state.value = PairingState.Searching()
        runCurrent()
        pairing.state.value = PairingState.Failed(AdbException.PairingServiceNotFound())
        runCurrent()
        val need = ((c.state.value as CoreState.NoScreen).backend as BackendStatus.Needs).need as SetupNeed.NotPaired
        assertEquals(NotPairedReason.PAIRING_TIMED_OUT, need.reason)
        assertEquals(PairingState.Failed(AdbException.PairingServiceNotFound()).problem, need.problem)

        c.startPairing()
        pairing.state.value = PairingState.Searching()
        runCurrent()
        c.stopPairing()
        runCurrent()
        assertEquals(1, pairing.stops)
        assertIs<SetupNeed.NotPaired>(((c.state.value as CoreState.NoScreen).backend as BackendStatus.Needs).need)
    }

    @Test
    fun forgetPairingStopsTheHandAndDeletesTheKey() = runTest {
        val c = readyCore()
        c.openScreen()
        c.forgetPairing()
        advanceUntilIdle()
        assertEquals(1, adb.forgets)
        assertEquals(1, hand.shutdowns)
        assertTrue(hand.surfaces.single().released)
        assertFalse(env.pairedFlag)
        assertEquals(needs(SetupNeed.NotPaired(NotPairedReason.NEVER_PAIRED)), c.state.value)
    }

    // ---- agent screen ------------------------------------------------------------------------

    @Test
    fun openScreenTakeOverHandBackAndLaunch() = runTest {
        val c = readyCore()
        assertEquals(OpenScreenResult.Opened, c.openScreen())
        val s = hand.surfaces.single()
        assertEquals(CoreState.ScreenActive(AgentMode.VIRTUAL_SCREEN, s.id, null, Driver.AGENT, null), c.state.value)
        assertEquals(listOf(AgentMode.VIRTUAL_SCREEN), sessions.started)
        // Only one screen, however often it is asked for.
        c.openScreen()
        assertEquals(1, hand.surfaces.size)

        c.takeOver()
        assertEquals(Driver.USER, (c.state.value as CoreState.ScreenActive).driver)
        assertEquals(ActionResult.NotDone(ActionProblem.UserInControl), c.launchApp("com.example.maps", "Maps", "Opening Maps"))
        assertEquals(ActionResult.NotDone(ActionProblem.UserInControl), c.agentTap(1f, 1f))
        assertTrue(s.launched.isEmpty() && s.taps.isEmpty())

        c.handBack()
        assertEquals(ActionResult.DONE, c.launchApp("com.example.maps", "Maps", "Opening Maps"))
        assertEquals(ActionResult.DONE, c.agentTap(5f, 6f))
        assertEquals(listOf("com.example.maps"), s.launched)
        assertEquals(CoreState.ScreenActive(AgentMode.VIRTUAL_SCREEN, s.id, ScreenApp("com.example.maps", "Maps"), Driver.AGENT, null), c.state.value)
    }

    @Test
    fun ownPackageAndMissingScreenAreRefused() = runTest {
        val c = readyCore()
        assertEquals(ActionResult.NotDone(ActionProblem.NoScreen), c.launchApp("com.example.maps", "Maps", null))
        c.openScreen()
        assertEquals(ActionResult.NotDone(ActionProblem.OwnApp), c.launchApp(env.ownPackageName, "Tapir", null))
        assertTrue(hand.surfaces.single().launched.isEmpty())
    }

    @Test
    fun readingTheVirtualScreenIsNotAvailableYet() = runTest {
        val c = readyCore()
        c.openScreen()
        assertEquals(ActionResult.NotDone(ActionProblem.NotAvailable), c.readScreen())
    }

    @Test
    fun openScreenConnectsFirstWhenOffline() = runTest {
        val c = core()
        advanceUntilIdle()
        assertEquals(offline, c.state.value)
        assertEquals(OpenScreenResult.Opened, c.openScreen())
        assertIs<CoreState.ScreenActive>(c.state.value)
    }

    @Test
    fun openScreenWithoutSetupCreatesNothing() = runTest {
        env.pairedFlag = false
        val c = core()
        assertIs<OpenScreenResult.NotSetUp>(c.openScreen())
        assertTrue(hand.surfaces.isEmpty())
    }

    @Test
    fun noForegroundServiceMeansNoScreen() = runTest {
        val c = readyCore()
        sessions.allow = false
        assertEquals(OpenScreenResult.Failed(ScreenFailure.NO_FOREGROUND_SERVICE), c.openScreen())
        assertTrue(hand.surfaces.single().released)
        assertEquals(ready, c.state.value)
        assertNull(c.surface.value)
    }

    @Test
    fun createFailureAndUnsafeSurface() = runTest {
        val c = readyCore()
        hand.createError = IllegalStateException("refused")
        assertEquals(OpenScreenResult.Failed(ScreenFailure.CREATE_FAILED), c.openScreen())
        hand.createError = UnsafeSurfaceException("main display")
        assertEquals(OpenScreenResult.Failed(ScreenFailure.UNSAFE_DISPLAY), c.openScreen())
        assertEquals(ready, c.state.value)
    }

    @Test
    fun stopReleasesTheScreenAndKeepsTheHand() = runTest {
        val c = readyCore()
        val events = events(c)
        c.openScreen()
        c.takeOver()
        c.stopScreen()
        runCurrent()
        assertTrue(hand.surfaces.single().released)
        assertEquals(ready, c.state.value)
        assertEquals(listOf<CoreEvent>(CoreEvent.ScreenClosed(AgentMode.VIRTUAL_SCREEN, ScreenCloseCause.STOPPED)), events)
        // The next screen starts with the agent driving again.
        c.openScreen()
        assertEquals(Driver.AGENT, (c.state.value as CoreState.ScreenActive).driver)
    }

    @Test
    fun stopInTheChatEndsTheVirtualScreenAsTheNotificationsStopDoes() = runTest {
        val c = readyCore()
        val events = events(c)
        c.openScreen()
        c.stopVirtualScreen()
        runCurrent()
        assertTrue(hand.surfaces.single().released)
        assertEquals(ready, c.state.value)
        assertEquals(listOf<CoreEvent>(CoreEvent.ScreenClosed(AgentMode.VIRTUAL_SCREEN, ScreenCloseCause.STOPPED)), events)
        // Nothing open: nothing happens.
        c.stopVirtualScreen()
        runCurrent()
        assertEquals(1, events.size)
    }

    @Test
    fun closedWindowsReleaseTheVirtualScreenWithACauseThatStopsNothing() = runTest {
        val c = readyCore()
        val events = events(c)
        c.openScreen()
        c.closeVirtualScreen()
        runCurrent()
        assertTrue(hand.surfaces.single().released)
        assertEquals(ready, c.state.value)
        assertEquals(listOf<CoreEvent>(CoreEvent.ScreenClosed(AgentMode.VIRTUAL_SCREEN, ScreenCloseCause.WINDOWS_CLOSED)), events)
    }

    @Test
    fun handDeathCleansUpAndReconnectsOnceWhileVisible() = runTest {
        val c = readyCore()
        val events = events(c)
        c.openScreen()
        hand.die()
        runCurrent()
        assertEquals(ErrorReason.HAND_LOST, c.errorReason())
        assertTrue(hand.surfaces.single().released)
        assertNull(c.surface.value)
        assertEquals(listOf<CoreEvent>(CoreEvent.ScreenClosed(AgentMode.VIRTUAL_SCREEN, ScreenCloseCause.HAND_LOST)), events)
        assertEquals(1, adb.starts)
        advanceTimeBy(1_500)
        runCurrent()
        assertEquals(ready, c.state.value)
        assertEquals(2, adb.starts)
        // The old screen is gone for good; a new one is a new display.
        c.openScreen()
        assertEquals(2, hand.surfaces.size)
    }

    @Test
    fun handDeathWhileInvisibleWaitsForTheUser() = runTest {
        val c = readyCore()
        c.setUiVisible(false)
        hand.die()
        advanceUntilIdle()
        assertEquals(ErrorReason.HAND_LOST, c.errorReason())
        assertEquals(1, adb.starts)
        c.setUiVisible(true) // HAND_LOST is auto-recoverable
        advanceUntilIdle()
        assertEquals(ready, c.state.value)
    }

    @Test
    fun handIdleExitIsCalmAndReconnectsOnlyWhenNeeded() = runTest {
        val c = readyCore()
        val events = events(c)
        hand.idleExit()
        advanceUntilIdle()
        assertEquals(vs(BackendStatus.Resting), c.state.value)
        assertTrue(events.isEmpty())
        // No setup card, and becoming visible again does not reconnect by itself.
        assertNull(app.tapir.agent.ui.setup.setupStepFor(c.state.value))
        c.setUiVisible(false)
        c.setUiVisible(true)
        advanceUntilIdle()
        assertEquals(1, adb.starts)
        assertTrue(BackendStatus.Resting.canWorkNow)
        // The next task starts it again.
        assertEquals(OpenScreenResult.Opened, c.openScreen())
        assertEquals(2, adb.starts)
    }

    @Test
    fun handDeathDuringConnectIsLeftToTheConnectFlow() = runTest {
        adb.behaviour = { onConnected -> onConnected(); hand.status.value = HandStatus.Starting; hand.status.value = HandStatus.Disconnected("protocol mismatch") }
        val c = core()
        c.setUiVisible(true)
        advanceUntilIdle()
        assertEquals(vs(BackendStatus.Error(ErrorReason.HAND_START_FAILED, "protocol mismatch")), c.state.value)
    }

    @Test
    fun displayLostWhileHandStays() = runTest {
        val c = readyCore()
        val events = events(c)
        c.openScreen()
        hand.surfaces.single().alive.value = false
        runCurrent()
        assertEquals(ready, c.state.value)
        assertEquals(listOf<CoreEvent>(CoreEvent.ScreenClosed(AgentMode.VIRTUAL_SCREEN, ScreenCloseCause.DISPLAY_LOST)), events)
    }

    @Test
    fun launchProblemsArePassedOnAndTheStatusLineClears() = runTest {
        val c = readyCore()
        c.openScreen()
        val s = hand.surfaces.single()
        s.launchResult = ActionResult.NotDone(ActionProblem.NotLaunchable)
        assertEquals(ActionResult.NotDone(ActionProblem.NotLaunchable), c.launchApp("x.y", "X", "Opening X"))
        s.launchResult = ActionResult.NotDone(ActionProblem.LaunchRefused())
        assertEquals(ActionResult.NotDone(ActionProblem.LaunchRefused()), c.launchApp("x.y", "X", "Opening X"))
        assertNull((c.state.value as CoreState.ScreenActive).agentAction)
        // What VirtualScreen does when it is released mid-call: an inner cancellation only.
        s.launchError = kotlinx.coroutines.CancellationException("executor rejected")
        assertEquals(ActionResult.NotDone(ActionProblem.ScreenGone), c.launchApp("x.y", "X", null))
        s.launchError = IllegalStateException("boom")
        assertEquals(ActionResult.NotDone(ActionProblem.Failed), c.launchApp("x.y", "X", null))
    }

    @Test
    fun tearDownShutsTheHandWithoutReportingItLost() = runTest {
        val c = readyCore()
        c.openScreen()
        c.tearDown()
        advanceUntilIdle()
        assertEquals(1, hand.shutdowns)
        assertTrue(hand.surfaces.single().released)
        assertEquals(offline, c.state.value)
    }

    @Test
    fun scopeCancellationDoesNotLeakAScreen() = runTest {
        // A screen that was created always ends up either published or released.
        val c = readyCore()
        val job = coreScope!!.launch { c.openScreen(); awaitCancellation() }
        runCurrent()
        job.cancel()
        runCurrent()
        val s = hand.surfaces.single()
        assertTrue(c.surface.value === s || s.released)
    }

    @Test
    fun virtualScreenNeverEndsByItselfWhenIdle() = runTest {
        val c = readyCore()
        c.openScreen()
        advanceTimeBy(10 * 60_000L)
        runCurrent()
        assertIs<CoreState.ScreenActive>(c.state.value)
    }
}
