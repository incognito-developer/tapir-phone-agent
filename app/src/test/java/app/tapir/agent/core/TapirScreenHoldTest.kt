package app.tapir.agent.core

import app.tapir.agent.direct.WindowSummary
import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.core.PauseReason
import app.tapir.agent.direct.core.WindowKind
import app.tapir.agent.direct.model.IntRect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Tapir's own screen coming to the front during a direct-control task ([TapirCore.setTapirInFront]). */
@OptIn(ExperimentalCoroutinesApi::class)
class TapirScreenHoldTest {
    private val hand = FakeHand()
    private val direct = FakeDirect()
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

    private fun TestScope.core(): TapirCore = TapirCore(
        coreScope!!, FakeAdb(hand), hand, FakePairing(), FakeEnv(), FakeSessions(),
        config = CoreConfig(directIdleEndMillis = 600_000),
        direct = direct,
        modes = ModeSetting(MemoryModeStore(AgentMode.DIRECT_CONTROL.name)),
    ).also { runCurrent() }

    private fun TapirCore.active() = state.value as CoreState.ScreenActive
    private fun ops() = direct.sessions.last()

    private fun app(pkg: String) = listOf(WindowSummary(0, WindowKind.APPLICATION, 0, IntRect(0, 0, 10, 10), pkg, true, true, readable = true, deniedCategory = null))

    /** A session started from Tapir's chat (in front), which then stepped aside; the agent saw Maps. */
    private suspend fun TestScope.working(): TapirCore {
        val c = core()
        c.setTapirInFront(true)
        assertEquals(OpenScreenResult.Opened, c.openScreen())
        c.setTaskInProgress(true)
        runCurrent()
        c.setTapirInFront(false)
        ops().windowList = app(MAPS)
        c.foregroundApp()
        ops().calls.clear()
        return c
    }

    private suspend fun TestScope.heldInTapir(): TapirCore = working().also {
        it.setTapirInFront(true)
        runCurrent()
    }

    private fun TestScope.events(core: TapirCore): MutableList<CoreEvent> {
        val list = mutableListOf<CoreEvent>()
        coreScope!!.launch { core.events.collect { list += it } }
        runCurrent()
        return list
    }

    private fun TestScope.stepAsides(core: TapirCore): MutableList<Unit> {
        val list = mutableListOf<Unit>()
        coreScope!!.launch { core.stepAside.collect { list += it } }
        runCurrent()
        return list
    }

    @Test
    fun notAtTheStartOnlyAfterTapirHasLeft() = runTest {
        val c = core()
        c.setTapirInFront(true)
        c.openScreen()
        c.setTaskInProgress(true)
        runCurrent()
        assertNull(c.active().pause, "the task's start from Tapir's chat holds nothing")
        assertFalse("pause" in ops().calls)
        c.setTapirInFront(false)
        c.setTapirInFront(true)
        runCurrent()
        assertEquals(PauseCause.TAPIR_OPENED, c.active().pause)
        assertEquals(TapirHold.IN_FRONT, c.active().tapir)
        assertEquals(Driver.USER, c.active().driver)
        assertTrue("pause" in ops().calls && "conceal:true" in ops().calls)
        assertEquals(ActionResult.NotDone(ActionProblem.Paused(PauseCause.TAPIR_OPENED)), c.agentTap(1f, 1f))
        assertFalse("tap" in ops().calls, "nothing is dispatched while Tapir is in front")
    }

    @Test
    fun aMessageFromTapirKeepsTheHold() = runTest {
        val c = heldInTapir()
        c.onUserRequest()
        c.handBack() // "done" on a hand-over, in Tapir
        runCurrent()
        assertEquals(TapirHold.IN_FRONT, c.active().tapir)
        assertFalse("resume" in ops().calls)
    }

    @Test
    fun continueStepsAsideResumesChecksTheAppAndEnds() = runTest {
        val c = heldInTapir()
        val asides = stepAsides(c)
        c.returnFromTapir()
        runCurrent()
        assertEquals(1, asides.size)
        assertEquals(TapirHold.RETURNING, c.active().tapir)
        assertFalse("resume" in ops().calls, "not before Tapir has left")
        c.setTapirInFront(false)
        runCurrent()
        assertTrue("conceal:false" in ops().calls)
        assertEquals(TapirHold.NONE, c.active().tapir)
        assertNull(c.active().pause)
        assertFalse(ops().calls.any { it.startsWith("launch") }, "Maps was in front already")
    }

    @Test
    fun anotherAppInFrontIsReplacedByTheOneTheTaskWorksIn() = runTest {
        val c = heldInTapir()
        ops().windowList = app("com.android.launcher")
        ops().answer = { name -> if (name == "launch:$MAPS") ops().windowList = app(MAPS); null }
        c.returnFromTapir()
        c.setTapirInFront(false)
        runCurrent()
        assertTrue("launch:$MAPS" in ops().calls)
        assertEquals(TapirHold.NONE, c.active().tapir)
        assertNull(c.active().pause)
    }

    @Test
    fun ifTheAppCannotBeBroughtBackTheTaskStaysPausedAndSaysSo() = runTest {
        val c = heldInTapir()
        val events = events(c)
        ops().windowList = app("com.android.launcher")
        c.returnFromTapir()
        c.setTapirInFront(false)
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf<CoreEvent>(CoreEvent.ReturnFailed(MAPS)), events)
        assertEquals(TapirHold.NONE, c.active().tapir)
        assertEquals(PauseCause.REQUESTED, c.active().pause)
    }

    @Test
    fun ifTapirDoesNotLeaveItStaysHeld() = runTest {
        val c = heldInTapir()
        val events = events(c)
        c.returnFromTapir()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(TapirHold.IN_FRONT, c.active().tapir)
        assertEquals(listOf<CoreEvent>(CoreEvent.ReturnFailed(MAPS)), events)
        assertFalse("resume" in ops().calls)
    }

    @Test
    fun aRefusedResumeEndsTheHoldAndSaysWhy() = runTest {
        val c = heldInTapir()
        val events = events(c)
        ops().pauseReason.value = PauseReason.KEYGUARD
        ops().resumeResult = DirectResult.Refused(app.tapir.agent.direct.core.Refusal.Locked)
        c.returnFromTapir()
        c.setTapirInFront(false)
        runCurrent()
        assertEquals(listOf<CoreEvent>(CoreEvent.ResumeRefused(ActionProblem.Locked)), events)
        assertEquals(PauseCause.LOCKED, c.active().pause)
    }

    @Test
    fun leavingWithoutGoingOnShowsTheOverlayAndTheFloatingChatsContinueEndsTheHold() = runTest {
        val c = heldInTapir()
        c.setTapirInFront(false)
        runCurrent()
        assertEquals(TapirHold.LEFT, c.active().tapir)
        assertEquals(PauseCause.TAPIR_OPENED, c.active().pause)
        assertTrue("conceal:false" in ops().calls)
        c.onUserRequest()
        runCurrent()
        assertEquals(TapirHold.NONE, c.active().tapir)
        assertNull(c.active().pause)
        assertTrue("resume" in ops().calls)
    }

    @Test
    fun backInTapirWhileGoingBackHoldsAgain() = runTest {
        val c = heldInTapir()
        c.returnFromTapir()
        c.setTapirInFront(false)
        c.setTapirInFront(true)
        runCurrent()
        assertEquals(TapirHold.IN_FRONT, c.active().tapir)
        assertEquals(PauseCause.TAPIR_OPENED, c.active().pause)
    }

    @Test
    fun theSessionEndingClearsTheHold() = runTest {
        val c = heldInTapir()
        c.stopScreen()
        runCurrent()
        assertTrue(c.state.value is CoreState.NoScreen)
        c.openScreen()
        runCurrent()
        assertNull(c.active().pause, "Tapir is still in front: a new session starts unheld")
    }

    /** A session whose task is over (the session waits to end by itself); Tapir has left. */
    private suspend fun TestScope.idle(): TapirCore = working().also {
        it.setTaskInProgress(false)
        runCurrent()
        ops().calls.clear()
    }

    @Test
    fun withoutATaskOpeningTapirOnlyHidesTheOverlay() = runTest {
        val c = idle()
        c.setTapirInFront(true)
        runCurrent()
        assertNull(c.active().pause, "no pause, so no pause bar and no continue offer")
        assertEquals(TapirHold.NONE, c.active().tapir)
        assertEquals(Driver.AGENT, c.active().driver)
        // Quietly paused, so touches on Tapir's screen are not the user's touch on the app.
        assertTrue("conceal:true" in ops().calls && "pause" in ops().calls)
        c.setTapirInFront(false)
        runCurrent()
        assertTrue("conceal:false" in ops().calls && "resume" in ops().calls)
        assertNull(c.active().pause)
        assertEquals(TapirHold.NONE, c.active().tapir)
    }

    @Test
    fun aTaskThatEndsWhileHeldEndsTheHold() = runTest {
        val c = heldInTapir()
        assertEquals(PauseCause.TAPIR_OPENED, c.active().pause)
        c.setTaskInProgress(false) // stopped from the pause bar, or finished
        runCurrent()
        assertEquals(TapirHold.NONE, c.active().tapir)
        assertNull(c.active().pause)
        assertFalse("conceal:false" in ops().calls, "still hidden while Tapir is in front")
        c.setTapirInFront(false)
        runCurrent()
        assertTrue("conceal:false" in ops().calls && "resume" in ops().calls)
        assertNull(c.active().pause)
    }

    @Test
    fun aTaskThatEndsAfterTapirLeftEndsTheHoldToo() = runTest {
        val c = heldInTapir()
        c.setTapirInFront(false)
        runCurrent()
        assertEquals(TapirHold.LEFT, c.active().tapir)
        c.setTaskInProgress(false)
        runCurrent()
        assertEquals(TapirHold.NONE, c.active().tapir)
        assertNull(c.active().pause)
        assertTrue("resume" in ops().calls)
    }

    @Test
    fun aNewTaskFromTapirsChatStartsAsAnyTaskDoes() = runTest {
        val c = idle()
        c.setTapirInFront(true)
        runCurrent()
        ops().calls.clear()
        // The user sends a request from Tapir's chat: the task runs, not held.
        c.setTaskInProgress(true)
        runCurrent()
        assertTrue("resume" in ops().calls, "the quiet pause goes, so the first action can run")
        assertNull(c.active().pause)
        assertEquals(TapirHold.NONE, c.active().tapir)
        // Tapir steps aside at the first action; coming back after that holds the task.
        c.setTapirInFront(false)
        runCurrent()
        assertTrue("conceal:false" in ops().calls)
        c.setTapirInFront(true)
        runCurrent()
        assertEquals(TapirHold.IN_FRONT, c.active().tapir)
        assertEquals(PauseCause.TAPIR_OPENED, c.active().pause)
    }

    @Test
    fun aReplyGivenWhileTapirIsInFrontLeavesItQuietAgain() = runTest {
        val c = idle()
        c.setTapirInFront(true)
        c.setTaskInProgress(true) // the pilot works on a message that needs no screen
        runCurrent()
        ops().calls.clear()
        c.setTaskInProgress(false)
        runCurrent()
        assertTrue("pause" in ops().calls)
        assertNull(c.active().pause)
    }

    private companion object {
        const val MAPS = "com.example.maps"
    }
}
