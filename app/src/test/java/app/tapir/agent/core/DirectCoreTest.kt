package app.tapir.agent.core

import app.tapir.agent.direct.core.DenyCategory
import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.core.PauseReason
import app.tapir.agent.direct.core.Refusal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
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

/** The core with the direct-control backend, and the rules about choosing between the two. */
@OptIn(ExperimentalCoroutinesApi::class)
class DirectCoreTest {
    private val hand = FakeHand()
    private val adb = FakeAdb(hand)
    private val pairing = FakePairing()
    private val env = FakeEnv()
    private val sessions = FakeSessions()
    private val direct = FakeDirect()
    private val store = MemoryModeStore(AgentMode.DIRECT_CONTROL.name)
    private var coreScope: CoroutineScope? = null
    private var agreed = true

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
        TapirCore(
            coreScope!!, adb, hand, pairing, env, sessions,
            config = CoreConfig(handAttachTimeoutMillis = 5_000, reconnectDelayMillis = 1_000, directIdleEndMillis = 30_000, panelFocusWaitMillis = 1_000),
            direct = direct,
            modes = ModeSetting(store),
            directAgreed = { agreed },
        ).also { runCurrent() }

    private fun TestScope.events(core: TapirCore): MutableList<CoreEvent> {
        val list = mutableListOf<CoreEvent>()
        coreScope!!.launch { core.events.collect { list += it } }
        runCurrent()
        return list
    }

    private fun dc(b: BackendStatus) = CoreState.NoScreen(AgentMode.DIRECT_CONTROL, b)
    private fun TapirCore.active() = state.value as CoreState.ScreenActive
    private fun ops() = direct.sessions.last()

    private suspend fun TestScope.openCore(): TapirCore {
        val c = core()
        assertEquals(OpenScreenResult.Opened, c.openScreen())
        runCurrent()
        return c
    }

    // ---- setup -------------------------------------------------------------------------------

    @Test
    fun setupAsksForNotificationsThenTheAccessibilityService() = runTest {
        env.notifications = false
        direct.state.value = DirectGatewayState(enabledInSettings = false, connected = false, lastStop = null)
        val c = core()
        assertEquals(dc(BackendStatus.Needs(SetupNeed.NotificationPermission)), c.state.value)
        env.notifications = true
        c.refresh()
        assertEquals(dc(BackendStatus.Needs(SetupNeed.AccessibilityOff)), c.state.value)
        direct.state.value = DirectGatewayState(enabledInSettings = true, connected = false, lastStop = null)
        runCurrent()
        assertEquals(dc(BackendStatus.Needs(SetupNeed.AccessibilityNotRunning)), c.state.value)
        direct.state.value = DirectGatewayState(enabledInSettings = true, connected = true, lastStop = null)
        runCurrent()
        assertEquals(dc(BackendStatus.Ready), c.state.value)
        // Direct control needs nothing from the virtual screen's side.
        assertEquals(0, adb.starts)
    }

    @Test
    fun noDirectSessionBeforeTheDisclosureIsAgreedTo_evenWithTheServiceOn() = runTest {
        agreed = false
        env.notifications = false
        direct.state.value = DirectGatewayState(enabledInSettings = true, connected = true, lastStop = null)
        val c = core()
        // First of all direct control's needs, before notifications and the service.
        assertEquals(dc(BackendStatus.Needs(SetupNeed.AccessibilityDisclosure)), c.state.value)
        assertIs<OpenScreenResult.NotSetUp>(c.openScreen())
        assertTrue(direct.sessions.isEmpty())
        agreed = true
        env.notifications = true
        c.refresh()
        assertEquals(dc(BackendStatus.Ready), c.state.value)
        assertEquals(OpenScreenResult.Opened, c.openScreen())
        assertEquals(1, direct.sessions.size)
    }

    @Test
    fun serviceOffMeansNoSessionIsEvenTried() = runTest {
        direct.state.value = DirectGatewayState(enabledInSettings = false, connected = false, lastStop = null)
        val c = core()
        assertIs<OpenScreenResult.NotSetUp>(c.openScreen())
        assertTrue(direct.sessions.isEmpty())
    }

    // ---- sessions ----------------------------------------------------------------------------

    @Test
    fun openLaunchAndStop() = runTest {
        val c = openCore()
        val events = events(c)
        assertEquals(CoreState.ScreenActive(AgentMode.DIRECT_CONTROL, 41, null, Driver.AGENT, null), c.state.value)
        assertEquals(listOf(AgentMode.DIRECT_CONTROL), sessions.started)
        // Only one session, however often it is asked for.
        c.openScreen()
        assertEquals(1, direct.sessions.size)

        assertEquals(ActionResult.DONE, c.launchApp("com.example.maps", "Maps", "Opening Maps"))
        assertEquals(listOf("launch:com.example.maps"), ops().calls)
        assertEquals(ScreenApp("com.example.maps", "Maps"), c.active().app)

        c.stopScreen()
        runCurrent()
        assertTrue(ops().closed)
        assertEquals(dc(BackendStatus.Ready), c.state.value)
        assertEquals(listOf<CoreEvent>(CoreEvent.ScreenClosed(AgentMode.DIRECT_CONTROL, ScreenCloseCause.STOPPED)), events)
    }

    @Test
    fun stopInTheChatAndClosedWindowsLeaveADirectSessionToItsOwnRules() = runTest {
        val c = openCore()
        val events = events(c)
        c.stopVirtualScreen()
        c.closeVirtualScreen()
        runCurrent()
        assertFalse(ops().closed)
        assertEquals(AgentMode.DIRECT_CONTROL, c.active().mode)
        assertTrue(events.isEmpty())
    }

    @Test
    fun tapirItselfIsNeverLaunched() = runTest {
        val c = openCore()
        assertEquals(ActionResult.NotDone(ActionProblem.OwnApp), c.launchApp(env.ownPackageName, "Tapir", null))
        assertTrue(ops().calls.isEmpty())
    }

    @Test
    fun refusalsAreExplainedAndNeverRetried() = runTest {
        val c = openCore()
        ops().answer = { if (it.startsWith("launch")) DirectResult.Refused(Refusal.DeniedPackage("com.android.settings", DenyCategory.SETTINGS)) else null }
        assertEquals(ActionResult.NotDone(ActionProblem.ProtectedApp(ProtectedArea.SETTINGS)), c.launchApp("com.android.settings", "Settings", null))
        ops().answer = { if (it == "tap") DirectResult.Refused(Refusal.TargetDenied("com.android.systemui", DenyCategory.SYSTEM_UI)) else null }
        assertEquals(ActionResult.NotDone(ActionProblem.ProtectedTarget(ProtectedArea.SYSTEM_UI)), c.agentTap(10f, 10f))
        // One call each: no other route was tried.
        assertEquals(listOf("launch:com.android.settings", "tap"), ops().calls)
        assertNull(c.active().agentAction)
    }

    @Test
    fun refusedSessionIsReportedWithItsReason() = runTest {
        direct.openResult = { DirectResult.Refused(Refusal.Locked) }
        val c = core()
        assertEquals(OpenScreenResult.Failed(ScreenFailure.CREATE_FAILED, ActionProblem.Locked), c.openScreen())
        assertEquals(dc(BackendStatus.Ready), c.state.value)
    }

    @Test
    fun theUsersTouchPausesAndTheirNextRequestContinues() = runTest {
        val c = openCore()
        ops().pauseReason.value = PauseReason.USER_TOUCH
        runCurrent()
        assertEquals(PauseCause.YOUR_TOUCH, c.active().pause)
        assertEquals(Driver.USER, c.active().driver)
        assertEquals(ActionResult.NotDone(ActionProblem.Paused(PauseCause.YOUR_TOUCH)), c.agentTap(1f, 1f))
        assertEquals(ActionResult.NotDone(ActionProblem.Paused(PauseCause.YOUR_TOUCH)), c.launchApp("a.b", "A", null))
        assertTrue(ops().calls.isEmpty())

        c.onUserRequest()
        runCurrent()
        assertEquals(listOf("resume"), ops().calls)
        assertNull(c.active().pause)
        assertEquals(Driver.AGENT, c.active().driver)
    }

    @Test
    fun lockedStaysPausedAndSaysWhy() = runTest {
        val c = openCore()
        val events = events(c)
        ops().pauseReason.value = PauseReason.KEYGUARD
        ops().resumeResult = DirectResult.Refused(Refusal.Locked)
        runCurrent()
        assertEquals(ActionResult.NotDone(ActionProblem.Locked), c.agentBack())
        c.onUserRequest()
        assertEquals(PauseCause.LOCKED, c.active().pause)
        c.handBack()
        runCurrent()
        assertEquals(listOf<CoreEvent>(CoreEvent.ResumeRefused(ActionProblem.Locked)), events)
        assertEquals(PauseCause.LOCKED, c.active().pause)
    }

    @Test
    fun takeOverPausesTheSession() = runTest {
        val c = openCore()
        c.takeOver()
        runCurrent()
        assertEquals(listOf("pause"), ops().calls)
        assertEquals(PauseCause.REQUESTED, c.active().pause)
        c.handBack()
        runCurrent()
        assertNull(c.active().pause)
    }

    @Test
    fun stopControlAndServiceLossEndTheSession() = runTest {
        val c = openCore()
        val events = events(c)
        direct.stopTapped()
        runCurrent()
        assertEquals(dc(BackendStatus.Ready), c.state.value)

        c.openScreen()
        runCurrent()
        direct.serviceGone()
        runCurrent()
        assertEquals(dc(BackendStatus.Needs(SetupNeed.AccessibilityOff)), c.state.value)
        assertNull(c.surface.value)
        assertEquals(
            listOf<CoreEvent>(
                CoreEvent.ScreenClosed(AgentMode.DIRECT_CONTROL, ScreenCloseCause.STOPPED),
                CoreEvent.ScreenClosed(AgentMode.DIRECT_CONTROL, ScreenCloseCause.SERVICE_LOST),
            ),
            events,
        )
    }

    @Test
    fun anIdleSessionEndsByItself() = runTest {
        val c = openCore()
        val events = events(c)
        advanceTimeBy(29_000)
        runCurrent()
        assertIs<CoreState.ScreenActive>(c.state.value)
        advanceTimeBy(2_000)
        runCurrent()
        assertIs<CoreState.NoScreen>(c.state.value)
        assertTrue(ops().closed)
        assertEquals(listOf<CoreEvent>(CoreEvent.ScreenClosed(AgentMode.DIRECT_CONTROL, ScreenCloseCause.IDLE)), events)
    }

    @Test
    fun workInFlightAndTypingKeepTheSessionOpen() = runTest {
        val c = openCore()
        c.setAgentWorking(true)
        advanceTimeBy(120_000)
        runCurrent()
        assertIs<CoreState.ScreenActive>(c.state.value)
        c.setAgentWorking(false)
        ops().panelTyping.value = true
        advanceTimeBy(120_000)
        runCurrent()
        assertIs<CoreState.ScreenActive>(c.state.value)
        ops().panelTyping.value = false
        advanceTimeBy(20_000)
        runCurrent()
        assertIs<CoreState.ScreenActive>(c.state.value)
        advanceTimeBy(11_000)
        runCurrent()
        assertIs<CoreState.NoScreen>(c.state.value)
    }

    // ---- choosing the way of working ---------------------------------------------------------

    @Test
    fun modeIsReadFromTheStoreAndDefaultsToTheVirtualScreen() = runTest {
        assertEquals(AgentMode.DIRECT_CONTROL, core().mode.value)
        assertEquals(AgentMode.VIRTUAL_SCREEN, ModeSetting(MemoryModeStore()).mode.value)
        assertEquals(AgentMode.VIRTUAL_SCREEN, ModeSetting(MemoryModeStore("garbage")).mode.value)
    }

    @Test
    fun switchingEndsTheOtherModesSessionAndShutsTheHand() = runTest {
        store.write(AgentMode.VIRTUAL_SCREEN.name)
        val c = core()
        c.setUiVisible(true)
        advanceUntilIdle()
        c.openScreen()
        val events = events(c)
        c.userSelectedMode(AgentMode.DIRECT_CONTROL)
        runCurrent()
        assertTrue(hand.surfaces.single().released)
        assertEquals(1, hand.shutdowns)
        assertEquals(listOf<CoreEvent>(CoreEvent.ScreenClosed(AgentMode.VIRTUAL_SCREEN, ScreenCloseCause.MODE_CHANGED)), events)
        assertEquals(dc(BackendStatus.Ready), c.state.value)
        assertEquals(AgentMode.DIRECT_CONTROL.name, store.read())

        c.openScreen()
        runCurrent()
        c.userSelectedMode(AgentMode.VIRTUAL_SCREEN)
        runCurrent()
        assertTrue(ops().closed)
        assertEquals(CoreEvent.ScreenClosed(AgentMode.DIRECT_CONTROL, ScreenCloseCause.MODE_CHANGED), events.last())
    }

    @Test
    fun aModeThatCannotWorkIsReportedWithASuggestionAndNeverSwitched() = runTest {
        // Virtual screen chosen but Wireless debugging is off; direct control would work.
        store.write(AgentMode.VIRTUAL_SCREEN.name)
        val writes = store.writes
        adb.wirelessDebugging = false
        val c = core()
        c.setUiVisible(true)
        advanceUntilIdle()
        assertEquals(AgentMode.DIRECT_CONTROL, c.suggestion.value)
        val r = c.openScreen()
        assertIs<OpenScreenResult.NotSetUp>(r)
        assertEquals(AgentMode.DIRECT_CONTROL, r.suggestion)
        advanceTimeBy(60_000)
        runCurrent()
        // Nothing switched: same mode, no session of the other kind, nothing written.
        assertEquals(AgentMode.VIRTUAL_SCREEN, c.mode.value)
        assertTrue(direct.sessions.isEmpty())
        assertEquals(writes, store.writes)
        assertEquals(AgentMode.VIRTUAL_SCREEN, c.state.value.mode)
    }

    @Test
    fun noSuggestionWhenTheOtherModeCannotWorkEither() = runTest {
        store.write(AgentMode.VIRTUAL_SCREEN.name)
        adb.wirelessDebugging = false
        direct.state.value = DirectGatewayState(enabledInSettings = false, connected = false, lastStop = null)
        val c = core()
        assertNull(c.suggestion.value)
        assertEquals(null, (c.openScreen() as OpenScreenResult.NotSetUp).suggestion)
    }

    @Test
    fun suggestionRule() {
        val off = BackendStatus.Needs(SetupNeed.AccessibilityOff)
        assertEquals(AgentMode.DIRECT_CONTROL, TapirCore.suggestionFor(AgentMode.VIRTUAL_SCREEN, BackendStatus.Needs(SetupNeed.WirelessDebuggingOff(true)), BackendStatus.Ready))
        assertEquals(AgentMode.VIRTUAL_SCREEN, TapirCore.suggestionFor(AgentMode.DIRECT_CONTROL, off, BackendStatus.Resting))
        assertNull(TapirCore.suggestionFor(AgentMode.DIRECT_CONTROL, BackendStatus.Ready, BackendStatus.Ready))
        assertNull(TapirCore.suggestionFor(AgentMode.DIRECT_CONTROL, BackendStatus.Checking, BackendStatus.Ready))
        assertNull(TapirCore.suggestionFor(AgentMode.DIRECT_CONTROL, off, BackendStatus.Needs(SetupNeed.NotPaired(NotPairedReason.NEVER_PAIRED))))
        // A paired virtual screen connects when asked: it counts as able to work.
        assertEquals(AgentMode.VIRTUAL_SCREEN, TapirCore.suggestionFor(AgentMode.DIRECT_CONTROL, off, BackendStatus.Needs(SetupNeed.Connect)))
    }

    @Test
    fun selectingTheSameModeWritesNothing() = runTest {
        val c = core()
        val writes = store.writes
        c.userSelectedMode(AgentMode.DIRECT_CONTROL)
        assertEquals(writes, store.writes)
        assertFalse(ModeSetting(store).userSelected(AgentMode.DIRECT_CONTROL))
    }
}
