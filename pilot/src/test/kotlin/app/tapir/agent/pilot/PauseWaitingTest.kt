package app.tapir.agent.pilot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A task left waiting for the user is paused from outside ([Pilot.pauseWaiting]). */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PauseWaitingTest {

    @Test
    fun aQuestionIsWithdrawnTheTaskPausesAndContinueAsksTheModelAgain() = runTest {
        val h = Harness(this)
        var withdrawn = false
        h.ui.answer = { _ ->
            try {
                awaitCancellation()
            } finally {
                withdrawn = true
            }
        }
        h.brain.thenActions(openApp("Maps")).thenActions(askCall("Which one?")).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(PilotState.WaitingForUser(WaitReason.QUESTION), h.pilot.state.value)

        h.pilot.pauseWaiting(PauseReason.LeftWaiting)
        h.settle()
        assertTrue(withdrawn)
        assertEquals(PilotState.Paused(PauseReason.LeftWaiting), h.pilot.state.value)
        assertEquals(listOf<PauseReason>(PauseReason.LeftWaiting), h.ui.paused)
        assertTrue(h.store.saved != null, "kept for a continue")
        assertTrue(h.ended.isEmpty(), "a pause does not end the task")

        h.pilot.continueTask()
        h.settle()
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
        assertTrue(TaskRunner.LEFT_WAITING in h.brain.steps.last().text)
        assertEquals(1, h.ui.questions.size, "the question is not answered in the model's place")
    }

    @Test
    fun aHandOverAndAnApprovalArePausedToo() = runTest {
        val h = Harness(this)
        h.ui.handBack = { awaitCancellation() }
        h.brain.thenActions(openApp("Maps")).thenActions(handOverCall()).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(PilotState.WaitingForUser(WaitReason.HAND_OVER), h.pilot.state.value)
        h.pilot.pauseWaiting(PauseReason.LeftWaiting)
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.LeftWaiting), h.pilot.state.value)

        val k = Harness(this)
        k.ui.approve = { awaitCancellation() }
        k.brain.thenActions(openApp("Maps")).thenActions(tap(5, 5, "Pay now", "risky" to true, "risk_reason" to "pays")).thenActions(finishCall())
        k.pilot.send("go")
        k.settle()
        assertEquals(PilotState.WaitingForUser(WaitReason.CONFIRMATION), k.pilot.state.value)
        k.pilot.pauseWaiting(PauseReason.LeftWaiting)
        k.settle()
        assertEquals(PilotState.Paused(PauseReason.LeftWaiting), k.pilot.state.value)
        assertTrue(k.device.actions.none { it.startsWith("tap") }, "nothing approved runs")
    }

    @Test
    fun theUserHoldingTheScreenIsAWaitToo() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).then { _ -> awaitCancellation() }.thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        h.device.userInControl.value = true
        h.settle()
        assertEquals(PilotState.WaitingForUser(WaitReason.USER_IN_CONTROL), h.pilot.state.value)
        h.pilot.pauseWaiting(PauseReason.LeftWaiting)
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.LeftWaiting), h.pilot.state.value)
    }

    @Test
    fun ignoredWhileWorkingOrIdle_andNeverCarriedToALaterWait() = runTest {
        val h = Harness(this)
        h.pilot.pauseWaiting(PauseReason.LeftWaiting) // idle
        val release = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<String>()
        h.ui.answer = { answer.await() }
        h.brain.thenActions(openApp("Maps")).then { _ ->
            release.await()
            actions(askCall("Which one?"))
        }.thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertTrue(h.pilot.state.value is PilotState.Working)
        h.pilot.pauseWaiting(PauseReason.LeftWaiting) // working: nothing
        h.settle()
        release.complete(Unit)
        h.settle()
        // The question that came later is not paused by the earlier request.
        assertEquals(PilotState.WaitingForUser(WaitReason.QUESTION), h.pilot.state.value)
        answer.complete("the first")
        h.settle()
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
        assertTrue(h.ui.paused.isEmpty())
    }

    @Test
    fun aStopByTheUserIsTraced() = runTest {
        val h = Harness(this)
        h.ui.answer = { awaitCancellation() }
        h.brain.thenActions(openApp("Maps")).thenActions(askCall("Which one?"))
        h.pilot.send("go")
        h.settle()
        h.pilot.stop()
        h.settle()
        assertEquals(PilotState.Idle, h.pilot.state.value)
        assertEquals("task stopped by the user after 2 steps", h.traces.last())
    }
}
