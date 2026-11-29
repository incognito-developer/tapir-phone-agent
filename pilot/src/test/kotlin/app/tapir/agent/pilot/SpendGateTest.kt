package app.tapir.agent.pilot

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SpendGateTest {
    @Test
    fun aNewRequestIsRefusedBeforeAnyModelCall() = runTest {
        val h = Harness(this)
        h.spend = SpendLimit.TODAY_MONEY
        h.pilot.send("check the weather")
        h.settle()
        assertEquals(listOf<PauseReason>(PauseReason.SpendingLimit(SpendLimit.TODAY_MONEY)), h.ui.refusals)
        assertTrue(h.brain.requests.isEmpty())
        assertEquals(PilotState.Idle, h.pilot.state.value)
        assertTrue(h.ended.isEmpty(), "no task was started")
    }

    @Test
    fun aRunningTaskPausesBeforeTheNextStepAndContinuesOnlyOnceAllowed() = runTest {
        val g = Harness(this)
        // The first model call reaches the cycle's token limit.
        g.brain.then { g.spend = SpendLimit.CYCLE_TOKENS; actions(waitCall(1)) }.thenActions(finishCall())
        g.pilot.send("go")
        g.settle()
        assertEquals(PilotState.Paused(PauseReason.SpendingLimit(SpendLimit.CYCLE_TOKENS)), g.pilot.state.value)
        assertEquals(listOf<PauseReason>(PauseReason.SpendingLimit(SpendLimit.CYCLE_TOKENS)), g.ui.paused)
        assertEquals(1, g.brain.steps.size)

        // Continue while still limited: pauses again at once, no model call.
        g.pilot.continueTask()
        g.settle()
        assertEquals(PilotState.Paused(PauseReason.SpendingLimit(SpendLimit.CYCLE_TOKENS)), g.pilot.state.value)
        assertEquals(1, g.brain.steps.size)

        // A message while paused does not get past the gate either: it is left as Continue leaves
        // it (paused again for the limit, no model call), and the message is kept for later.
        g.pilot.send("please go on")
        g.settle()
        assertEquals(1, g.brain.steps.size)
        assertEquals(PilotState.Paused(PauseReason.SpendingLimit(SpendLimit.CYCLE_TOKENS)), g.pilot.state.value)
        assertEquals(List<PauseReason>(3) { PauseReason.SpendingLimit(SpendLimit.CYCLE_TOKENS) }, g.ui.paused)

        // The limit allows it again (raised, or the cycle rolled over): Continue runs on.
        g.spend = null
        g.pilot.continueTask()
        g.settle()
        assertEquals(PilotState.Finished("All done", true), g.pilot.state.value)
        assertEquals(2, g.brain.steps.size)
        assertTrue("- please go on" in g.brain.steps.last().text)
    }

    @Test
    fun theSpendGateIsIndependentOfTheTaskBudget() = runTest {
        val h = Harness(this, PilotConfig(Harness.OWN, tokenBudget = 200))
        h.spend = SpendLimit.TODAY_TOKENS
        h.brain.thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(PauseReason.SpendingLimit(SpendLimit.TODAY_TOKENS), h.ui.refusals.single())
    }
}
