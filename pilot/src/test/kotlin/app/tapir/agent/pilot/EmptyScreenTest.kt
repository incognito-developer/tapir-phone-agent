package app.tapir.agent.pilot

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An agent screen with no app on it (fresh, or reopened after the process died) is a normal
 * state: the model is told so without a screenshot, and only open_app runs on it.
 */
class EmptyScreenTest {

    /** Empty until an app was opened on this device, then frames. */
    private fun Harness.emptyUntilAnAppOpens() {
        device.nextCapture = {
            if (device.actions.any { it.startsWith("open ") }) Capture.Frame(device.frame(device.captures)) else Capture.Empty
        }
    }

    @Test
    fun aRestoredTaskContinuedOnAnEmptyScreenIsToldToOpenTheAppAgain() = runTest {
        val before = Harness(this)
        before.brain.thenActions(openApp("Maps")).then { awaitCancellation() }
        before.pilot.send("find coffee in Maps")
        before.settle()
        assertTrue(before.store.saved != null, "the task was saved after its first step")

        val after = Harness(this, store = before.store) // the process died; the new screen is empty
        after.emptyUntilAnAppOpens()
        after.brain
            .thenActions(tap(500, 900, "Tap Search"))
            .thenActions(openApp("Maps", "Open Maps again"))
            .thenActions(finishCall("Found it"))
        after.pilot.restore()
        after.settle()
        assertEquals(PilotState.Paused(PauseReason.Interrupted), after.pilot.state.value)
        after.pilot.continueTask()
        after.settle()

        val (first, second, third) = after.brain.steps
        assertTrue(first.images.isEmpty())
        assertTrue("# Screen\n${PromptBuilder.EMPTY_SCREEN}" in first.text, first.text)
        assertTrue(second.images.isEmpty())
        assertTrue(TaskRunner.EMPTY_NOT_RUN in second.text, second.text)
        assertEquals(1, third.images.size, "screenshots resume once the app is open again")
        assertTrue(PromptBuilder.EMPTY_SCREEN !in third.text)
        assertEquals(listOf("open com.example.maps"), after.device.actions, "no tap into nothing")
        assertTrue(after.ui.paused.none { it == PauseReason.ScreenGone || it == PauseReason.FailureLimit })
        assertEquals(PilotState.Finished("Found it", true), after.pilot.state.value)
    }

    @Test
    fun aFirstScreenActionOtherThanOpenAppIsNotRunOnAnEmptyScreen() = runTest {
        val h = Harness(this)
        h.emptyUntilAnAppOpens()
        h.brain
            .thenActions(waitCall())
            .thenActions(tap(500, 900))
            .thenActions(tap(500, 900)) // the same again: still the empty-screen note, not a repeat
            .thenActions(openApp("Maps"))
            .thenActions(finishCall())
        h.pilot.send("open maps")
        h.settle()

        val steps = h.brain.steps
        assertEquals(5, steps.size)
        assertTrue("Screen\nNot seen yet" in steps[0].text, "nothing captured before the first reply")
        for (s in steps.subList(1, 4)) {
            assertTrue(s.images.isEmpty())
            assertTrue(PromptBuilder.EMPTY_SCREEN in s.text && TaskRunner.EMPTY_NOT_RUN in s.text, s.text)
            assertTrue(TaskRunner.REPEATED !in s.text)
        }
        assertEquals(1, steps[4].images.size)
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        assertTrue(h.ui.paused.isEmpty())
        assertEquals(true, h.card.finished)
    }

    @Test
    fun aModelThatNeverOpensAnAppEndsAtTheFailureLimit() = runTest {
        val h = Harness(this, PilotConfig(Harness.OWN, maxConsecutiveFailures = 3))
        h.device.nextCapture = { Capture.Empty }
        repeat(10) { h.brain.thenActions(tap(500, 900)) }
        h.pilot.send("tap the button")
        h.settle()
        assertEquals(listOf<PauseReason>(PauseReason.FailureLimit), h.ui.paused)
        assertEquals(3, h.brain.steps.size)
        assertTrue(h.device.actions.isEmpty())
    }

    @Test
    fun repliesAndQuestionsStillWorkOnAnEmptyScreen() = runTest {
        val h = Harness(this)
        h.device.nextCapture = { Capture.Empty }
        h.brain.thenActions(waitCall()).thenActions(askCall("Which app?")).thenActions(finishCall("Asked"))
        h.pilot.send("do something")
        h.settle()
        assertEquals(listOf("Which app?"), h.ui.questions)
        assertEquals(true, h.card.finished)
    }
}
