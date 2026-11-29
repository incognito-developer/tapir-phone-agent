package app.tapir.agent.pilot

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The per-task record hook, clearing the conversation and the live token budget. */
class TaskEndTest {

    @Test
    fun aFinishedTaskReportsItsMeasurements() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).thenActions(waitCall(2)).thenActions(finishCall())
        h.pilot.send("find coffee")
        h.settle()
        val e = h.ended.single()
        assertEquals(TaskOutcome.SUCCESS, e.outcome)
        assertEquals(3, e.steps)
        assertEquals(TokenUsage(input = 300, output = 30), e.usage)
        assertNull(e.pauseReason)
        assertTrue(e.workedMillis > 0)
        assertEquals("find coffee", e.title, "the task card's title")
    }

    @Test
    fun theTitleIsTheCardsFirstLineCut() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).thenActions(finishCall())
        h.pilot.send("  " + "a".repeat(80) + "\nsecond line with details")
        h.settle()
        val title = h.ended.single().title!!
        assertEquals(60, title.length)
        assertTrue(title.endsWith("…") && "second" !in title)
    }

    @Test
    fun aPlainReplyIsNoTask() = runTest {
        val h = Harness(this)
        h.brain.thenActions(replyCall("Hello"))
        h.pilot.send("hi")
        h.settle()
        assertTrue(h.ended.isEmpty())
    }

    @Test
    fun aTaskStoppedBeforeAnyScreenActionHasNoTitle() = runTest {
        val h = Harness(this)
        h.brain.then { kotlinx.coroutines.awaitCancellation() }
        h.pilot.send("go")
        h.settle()
        h.pilot.stop()
        h.settle()
        assertNull(h.ended.single().title)
    }

    @Test
    fun stoppedWhileWorkingAndStoppedWhilePaused() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).then { kotlinx.coroutines.awaitCancellation() }
        h.pilot.send("go")
        h.settle()
        h.pilot.stop()
        h.settle()
        assertEquals(TaskOutcome.STOPPED, h.ended.single().outcome)

        h.brain.thenActions(openApp("Maps")).then(BrainResult.Failed(BrainFailure.NETWORK))
        h.pilot.send("again")
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.BrainFailed(BrainFailure.NETWORK)), h.pilot.state.value)
        assertEquals(1, h.ended.size, "a pause is not an end")
        h.pilot.stop()
        h.settle()
        assertEquals(TaskOutcome.PAUSED, h.ended.last().outcome)
        assertEquals(PauseReason.BrainFailed(BrainFailure.NETWORK), h.ended.last().pauseReason)
    }

    /**
     * The app tags the record and the conversation's counts with the conversation open at this
     * call, and a switch waits for the state to leave "in progress": so the call must come while
     * the state is still in progress, for every way a task ends.
     */
    @Test
    fun theEndIsReportedBeforeTheStateLeavesInProgress() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).thenActions(finishCall())
        h.pilot.send("finish")
        h.settle()
        h.brain.thenActions(openApp("Maps")).then { kotlinx.coroutines.awaitCancellation() }
        h.pilot.send("stop while working")
        h.settle()
        h.pilot.stop()
        h.settle()
        h.brain.thenActions(openApp("Maps")).then(BrainResult.Failed(BrainFailure.NETWORK))
        h.pilot.send("stop while paused")
        h.settle()
        h.pilot.stop()
        h.settle()
        assertEquals(listOf(TaskOutcome.SUCCESS, TaskOutcome.STOPPED, TaskOutcome.PAUSED), h.ended.map { it.outcome })
        assertEquals(3, h.statesAtEnd.size)
        for (s in h.statesAtEnd) {
            assertTrue(s is PilotState.Working || s is PilotState.WaitingForUser || s is PilotState.Paused, "reported at $s")
        }
    }

    @Test
    fun workedTimeSurvivesContinueAndTheSnapshot() = runTest {
        val h = Harness(this, PilotConfig(Harness.OWN, maxSteps = 1))
        h.brain.thenActions(waitCall(5)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.StepLimit), h.pilot.state.value)
        val saved = h.store.saved!!
        assertTrue(saved.workedMillis >= 5_000)
        assertEquals(saved, TaskSnapshot.decode(saved.encode()))
        h.pilot.continueTask()
        h.settle()
        val e = h.ended.single()
        assertEquals(TaskOutcome.SUCCESS, e.outcome)
        assertTrue(e.workedMillis >= saved.workedMillis, "not reset by continue")
    }

    @Test
    fun olderSnapshotsWithoutTheNewFieldsStillLoad() {
        val s = TaskSnapshot(
            request = "r", title = null, conversation = emptyList(), summary = null, log = emptyList(), memo = emptyList(),
            additions = emptyList(), step = 0, stepsSinceContinue = 0, activeMillis = 0, consecutiveFailures = 0, budgetTokens = 0,
            usage = TokenUsage.ZERO, allowedOnce = emptySet(), deniedApps = emptySet(), handOverOffered = emptySet(),
        )
        val old = s.encode().replace(",\"startedAtMillis\":0,\"workedMillis\":0", "")
        assertFalse("workedMillis" in old)
        assertEquals(s, TaskSnapshot.decode(old))
    }

    @Test
    fun clearConversationForgetsTheContext() = runTest {
        val h = Harness(this)
        h.brain.thenActions(replyCall("Hello"))
        h.pilot.send("my name is Kim")
        h.settle()
        val clears = h.store.clears
        assertTrue(h.pilot.clearConversation())
        h.settle()
        assertEquals(clears + 1, h.store.clears, "the saved task is cleared too")
        h.brain.thenActions(replyCall("Hi"))
        h.pilot.send("hello")
        h.settle()
        assertTrue("my name is Kim" !in h.brain.steps.last().text)
    }

    @Test
    fun clearConversationIsRefusedWhileATaskIsPaused() = runTest {
        val h = Harness(this)
        h.brain.thenActions(replyCall("Hello"))
        h.pilot.send("remember this")
        h.settle()
        h.brain.thenActions(openApp("Maps")).then(BrainResult.Failed(BrainFailure.NETWORK))
        h.pilot.send("go")
        h.settle()
        assertFalse(h.pilot.clearConversation())
        h.settle()
        assertTrue(h.store.saved != null, "the paused task is kept")
        h.brain.thenActions(finishCall())
        h.pilot.continueTask()
        h.settle()
        assertTrue("remember this" in h.brain.steps.last().text, "the context is kept too")
    }

    @Test
    fun theBudgetIsReadAtEveryStep() = runTest {
        val h = Harness(this)
        h.budget = null
        h.brain.thenActions(openApp("Maps")).thenActions(waitCall(1)).thenActions(waitCall(1)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)

        h.budget = 200
        h.brain.thenActions(openApp("Maps")).thenActions(waitCall(1)).thenActions(finishCall())
        h.pilot.send("again")
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.TokenBudget), h.pilot.state.value)
        h.budget = null // "no limit" chosen while paused
        h.pilot.continueTask()
        h.settle()
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
    }

    @Test
    fun aBrainFailurePausesWithTheBrainsDetail() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).then(BrainResult.Failed(BrainFailure.BAD_REQUEST, " BadRequest http=400: messages: bad "))
        h.pilot.send("go")
        h.settle()
        val expected = PauseReason.BrainFailed(BrainFailure.BAD_REQUEST, "BadRequest http=400: messages: bad")
        assertEquals(PilotState.Paused(expected), h.pilot.state.value)
        assertEquals(listOf<PauseReason>(expected), h.ui.paused)
    }
}
