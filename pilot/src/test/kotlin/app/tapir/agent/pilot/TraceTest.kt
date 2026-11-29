package app.tapir.agent.pilot

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The log lines the pilot gives the app: tool names and the kind of hand-over, never text. */
class TraceTest {
    @Test
    fun eachStepTracesItsToolNamesOnly() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps", intent = "Open the secret app")).thenActions(tap(10, 10, intent = "Tap 'hunter2'"), waitCall(1))
            .thenActions(call("make_coffee", "intent" to "brew")).thenActions(finishCall("Done with secrets"))
        h.pilot.send("go")
        h.settle()
        assertEquals(
            listOf(
                "language: not known (the request's)",
                "step 1: open_app", "step 1: open_app -> done",
                "step 2: tap,wait", "step 2: tap -> done", "step 2: wait -> done",
                "step 3: unknown", "step 3: unknown -> not run (invalid)",
                "step 4: finish", "step 4: finish -> ends the run",
            ),
            h.traces,
        )
        assertFalse(h.traces.any { "secret" in it || "hunter2" in it || "coffee" in it || "brew" in it })
    }

    @Test
    fun theModelsHandOverIsTracedAsSuch() = runTest {
        val h = Harness(this)
        h.ui.handBack = { HandBack.DONE }
        h.brain.thenActions(openApp("Maps")).thenActions(handOverCall("로그인해 주세요")).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertTrue("hand-over: the model's hand_over" in h.traces)
        assertFalse(h.traces.any { "automatic" in it })
        assertFalse(h.traces.any { "로그인" in it })
    }

    @Test
    fun theAutomaticHandOverForAForbiddenAppIsTracedAsSuch() = runTest {
        val h = Harness(this)
        h.policy.levels["com.example.chat"] = AppLevel.FORBIDDEN
        h.ui.handBack = { HandBack.DECLINED }
        h.brain.thenActions(openApp("Chat")).thenActions(finishCall("Could not", false))
        h.pilot.send("message mom")
        h.settle()
        assertTrue("hand-over: automatic, Forbidden app" in h.traces)
        assertFalse(h.traces.any { "model's" in it })
        assertFalse(h.traces.any { "com.example.chat" in it })
    }

    @Test
    fun anOpenAppThatIsNotRunSaysSo() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Nonexistent")).thenActions(finishCall("Could not", false))
        h.pilot.send("go")
        h.settle()
        assertTrue("step 1: open_app -> not run (no such app)" in h.traces)
        assertTrue(h.device.actions.isEmpty())
    }
}
