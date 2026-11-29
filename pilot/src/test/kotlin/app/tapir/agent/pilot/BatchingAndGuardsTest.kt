package app.tapir.agent.pilot

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BatchingAndGuardsTest {

    private fun Harness.started() = apply { brain.thenActions(openApp("Maps")) }

    @Test
    fun threeActionsOnOneScreenRunInOrder() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(tap(100, 100, "1"), tap(200, 100, "2"), tap(300, 100, "3")).thenActions(finishCall())
        h.pilot.send("dial 123")
        h.settle()
        assertEquals(listOf("tap 100,100", "tap 200,100", "tap 300,100"), h.device.actions.drop(1))
        assertEquals(2, h.device.captures, "no capture between the actions of a batch")
    }

    @Test
    fun moreThanThreeActionsRunNone() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(tap(1, 1), tap(2, 2), tap(3, 3), tap(4, 4)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(1, h.device.actions.size)
        assertTrue("Too many actions in one reply (4); send at most 3." in h.brain.steps.last().text)
    }

    @Test
    fun controlActionsMustBeAloneAndScreenChangersLast() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(tap(1, 1), finishCall())
            .thenActions(back(), tap(1, 1))
            .thenActions(tap(5, 5), back())
            .thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf("open com.example.maps", "tap 5,5", "back"), h.device.actions)
        val text = h.brain.steps.last().text
        assertTrue("must be sent alone" in text)
        assertTrue("may only come last in a batch" in text)
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
    }

    @Test
    fun batchStopsAtTheFirstFailure() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(tap(1, 1), tap(2, 2), tap(3, 3)).thenActions(finishCall())
        h.device.results += listOf(DeviceResult.Done, DeviceResult.Done, DeviceResult.Failed("Nothing is there"))
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf("open com.example.maps", "tap 1,1", "tap 2,2"), h.device.actions)
        assertTrue("tap(2, 2) → failed: Nothing is there" in h.brain.steps.last().text)
    }

    @Test
    fun invalidActionInABatchRunsOnlyTheOnesBeforeIt() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(tap(1, 1), tap(5000, 1), tap(3, 3)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf("open com.example.maps", "tap 1,1"), h.device.actions)
    }

    @Test
    fun actionNeedingConfirmationInABatchRunsOnlyThoseBeforeItAndIsReAsked() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(typeText("5000"), tap(900, 2200, "Tap Send", "risky" to true))
            .thenActions(tap(900, 2200, "Tap Send", "risky" to true))
            .thenActions(finishCall())
        h.pilot.send("send 5000")
        h.settle()
        assertEquals(listOf("open com.example.maps", "type 5000", "tap 900,2200"), h.device.actions)
        assertTrue("send it alone in its own reply" in h.brain.steps[2].text)
        assertEquals(1, h.ui.confirms.size, "asked only once the action came alone")
    }

    // ---- guards ------------------------------------------------------------------------------

    @Test
    fun repeatOnUnchangedScreenIsWarnedThenStops() = runTest {
        val h = Harness(this).started()
        h.device.staticFrame = true
        h.brain.thenActions(tap(500, 500)).thenActions(tap(505, 505)).thenActions(tap(500, 500))
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf("open com.example.maps", "tap 500,500"), h.device.actions)
        assertTrue(RepeatGuardTexts.WARNING in h.brain.steps[3].text)
        assertEquals(PilotState.Paused(PauseReason.Repeating), h.pilot.state.value)
    }

    @Test
    fun sameActionOnAChangedScreenIsNotARepeat() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(tap(500, 500)).thenActions(tap(500, 500)).thenActions(tap(500, 500)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(4, h.device.actions.size)
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
    }

    @Test
    fun stepLimitPausesAndContinueGrantsMoreSteps() = runTest {
        val h = Harness(this, PilotConfig(Harness.OWN, maxSteps = 2)).started()
        h.brain.thenActions(waitCall(1)).thenActions(waitCall(1)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.StepLimit), h.pilot.state.value)
        assertEquals(listOf<PauseReason>(PauseReason.StepLimit), h.ui.paused)
        assertTrue("This is step 2; 1 steps left" in h.brain.steps.last().text)
        h.pilot.continueTask()
        h.settle()
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
        assertTrue("This is step 4; 1 steps left" in h.brain.steps.last().text)
    }

    @Test
    fun withoutLimitsALongTaskNeitherPausesForStepsNorForTime() = runTest {
        val h = Harness(this).started() // default config: no step or time limit
        repeat(100) { h.brain.thenActions(waitCall(10)) } // 100 steps, over 16 minutes of working time
        h.brain.thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
        assertTrue(h.ui.paused.isEmpty())
        assertEquals(102, h.brain.steps.size)
        assertTrue("This is step 102. Choose the next action." in h.brain.steps.last().text)
    }

    @Test
    fun timeLimitCountsWorkingTimeOnly() = runTest {
        val h = Harness(this, PilotConfig(Harness.OWN, maxActiveMillis = 10_000)).started()
        h.ui.answer = { kotlinx.coroutines.delay(60_000); "ok" } // the user takes a minute: not counted
        h.brain.thenActions(askCall("Which one?")).thenActions(waitCall(5)).thenActions(waitCall(5)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.TimeLimit), h.pilot.state.value)
        assertEquals(4, h.brain.steps.size, "open, ask, wait, wait; then the limit")
    }

    @Test
    fun consecutiveFailuresPause() = runTest {
        val h = Harness(this, PilotConfig(Harness.OWN, maxConsecutiveFailures = 2)).started()
        h.brain.thenActions(tap(1, 1)).thenActions(tap(9, 9)).thenActions(finishCall())
        h.device.results += listOf(DeviceResult.Done, DeviceResult.Failed("x"), DeviceResult.Failed("y"))
        h.pilot.send("go")
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.FailureLimit), h.pilot.state.value)
    }

    @Test
    fun brokenArgumentsAreToldToTheModelAndAHopelessLoopEndsAtTheFailureLimit() = runTest {
        val h = Harness(this, PilotConfig(Harness.OWN, maxConsecutiveFailures = 3)).started()
        val broken = { ToolCall("b", "tap", JsonObject(emptyMap()), "the arguments were not a complete JSON object (cut off or malformed)") }
        repeat(4) { h.brain.thenActions(broken()) }
        h.pilot.send("go")
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.FailureLimit), h.pilot.state.value)
        assertEquals(4, h.brain.steps.size, "open_app, then three broken calls")
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        val last = h.brain.steps.last().text
        assertTrue("- Not run: tap: the arguments were not a complete JSON object" in last, last)
    }

    @Test
    fun tokenBudgetPauses() = runTest {
        val h = Harness(this, PilotConfig(Harness.OWN, tokenBudget = 200)).started()
        h.brain.thenActions(waitCall(1)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.TokenBudget), h.pilot.state.value)
        assertEquals(220, h.pilot.usage.value.total)
    }

    @Test
    fun noToolCallIsRetriedOnceWithAReminder() = runTest {
        val h = Harness(this)
        h.brain.then(textOnly("I will open maps")).thenActions(replyCall("ok"))
        h.pilot.send("go")
        h.settle()
        assertTrue(TaskRunner.NO_TOOL_CALL in h.brain.steps[1].text)
        assertEquals(listOf("ok"), h.ui.said)
    }

    @Test
    fun noToolCallTwiceStopsWithTheModelsText() = runTest {
        val h = Harness(this)
        h.brain.then(textOnly("hmm")).then(textOnly("I cannot decide"))
        h.pilot.send("go")
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.NoAction("I cannot decide")), h.pilot.state.value)
    }

    @Test
    fun refusalPauses() = runTest {
        val h = Harness(this)
        h.brain.then(BrainResult.Reply("", "No.", emptyList(), TokenUsage.ZERO, StopReason.REFUSAL))
        h.pilot.send("go")
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.Refused("No.")), h.pilot.state.value)
    }
}

/** The repeat warning as the model reads it. */
object RepeatGuardTexts {
    val WARNING = TaskRunner.REPEATED
}
