package app.tapir.agent.pilot

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An aimed action (tap, long_press, swipe) runs only on a screen of the shape it was chosen on:
 * one that turned or was resized between the look and the touch is not touched, the model is
 * told so and the run looks again. Twice in a row pauses the task.
 */
class ScreenShapeTest {
    private val portrait = ScreenSize(1080, 2400)
    private val landscape = ScreenSize(2400, 1080)

    /** Frames the shape of the screen as it is (a real capture is). */
    private fun Harness.framesFollowTheScreen() {
        var n = 0
        device.nextCapture = {
            val s = device.size!!
            Capture.Frame(Screenshot("shape-${n++}".toByteArray(), "image/png", s.width, s.height))
        }
    }

    /** The step outcome lines, without the step numbers. */
    private fun Harness.outcomes() = traces.filter { it.startsWith("step ") && "->" in it }.map { it.substringAfter(": ") }

    private fun FakeDevice.touches() = actions.filter { it.startsWith("tap ") || it.startsWith("long ") || it.startsWith("swipe ") }

    // ---- the pure rule ---------------------------------------------------------------------------

    @Test
    fun theSameSizePassesAndAnyOtherDoesNot() {
        assertTrue(ScreenShape.same(portrait, ScreenSize(1080, 2400)))
        assertFalse(ScreenShape.same(portrait, landscape))
        assertFalse(ScreenShape.same(portrait, ScreenSize(1080, 1200)))
        assertFalse(ScreenShape.same(null, portrait))
    }

    @Test
    fun aLookKnowsItsSizeOnlyWhenItHeldStillAndThePictureIsTheSameWayRound() {
        val upright = Screenshot(ByteArray(1), "image/png", 540, 1200)
        val turned = Screenshot(ByteArray(1), "image/png", 1200, 540)
        assertEquals(portrait, ScreenShape.atLook(portrait, portrait, upright))
        assertNull(ScreenShape.atLook(portrait, landscape, upright))
        assertNull(ScreenShape.atLook(null, portrait, upright))
        assertNull(ScreenShape.atLook(portrait, portrait, turned))
        assertEquals(landscape, ScreenShape.atLook(landscape, landscape, turned))
    }

    // ---- in the step loop ------------------------------------------------------------------------

    @Test
    fun aTapOnAScreenOfTheSameShapeRuns() = runTest {
        val h = Harness(this)
        h.framesFollowTheScreen()
        h.brain.thenActions(waitCall()).thenActions(tap(100, 300)).thenActions(finishCall())
        h.pilot.send("tap it")
        h.settle()
        assertEquals(listOf("tap 100,300"), h.device.touches())
        assertEquals("tap -> done", h.outcomes()[1])
    }

    @Test
    fun aScreenThatTurnedAfterTheLookIsNotTouchedTheBatchIsDroppedAndTheModelIsTold() = runTest {
        val h = Harness(this)
        h.framesFollowTheScreen()
        h.brain.thenActions(waitCall()).then { _ ->
            h.device.size = landscape
            actions(tap(100, 300), tap(200, 300))
        }.thenActions(tap(150, 300)).thenActions(finishCall())
        h.pilot.send("tap it")
        h.settle()
        // Only the tap chosen on the landscape screenshot ran.
        assertEquals(listOf("tap 150,300"), h.device.touches())
        assertEquals(listOf("wait -> done", "tap -> not run (screen changed shape)", "tap -> done", "finish -> ends the run"), h.outcomes())
        assertTrue(TaskRunner.SHAPE_CHANGED in h.brain.steps[2].text)
        // Looked again: the next step was chosen on a landscape screenshot.
        val second = h.brain.steps[2].images.last()
        assertEquals(2400 to 1080, second.width to second.height)
        // The sizes only on a line of their own.
        assertTrue("screen shape: 1080x2400 -> 2400x1080" in h.traces)
        assertTrue(h.ui.paused.isEmpty())
    }

    @Test
    fun aResizedScreenIsRefusedToo() = runTest {
        val h = Harness(this)
        h.framesFollowTheScreen()
        h.brain.thenActions(waitCall()).then { _ ->
            h.device.size = ScreenSize(1080, 1200) // split screen
            actions(call("long_press", "x" to 100, "y" to 300, "intent" to "Hold it"))
        }.thenActions(finishCall())
        h.pilot.send("hold it")
        h.settle()
        assertTrue(h.device.touches().isEmpty())
        assertEquals("long_press -> not run (screen changed shape)", h.outcomes()[1])
    }

    @Test
    fun actionsWithoutAPositionAreNotChecked() = runTest {
        val h = Harness(this)
        h.framesFollowTheScreen()
        h.brain.thenActions(waitCall()).then { _ ->
            h.device.size = landscape
            actions(back())
        }.then { _ ->
            h.device.size = portrait
            actions(typeText("hello"))
        }.then { _ ->
            h.device.size = landscape
            actions(waitCall())
        }.thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf("back", "type hello"), h.device.actions)
        assertTrue(h.outcomes().none { "shape" in it })
    }

    @Test
    fun aShapeRefusalIsNotAFailure() = runTest {
        val h = Harness(this)
        h.framesFollowTheScreen()
        repeat(4) { h.device.results += DeviceResult.Failed("Nothing happened.") }
        // Four failures (one short of the limit), then a refusal: no failure-limit pause.
        h.brain.thenActions(waitCall())
        for (i in 0 until 4) h.brain.thenActions(tap(100 + i * 10, 300))
        h.brain.then { _ ->
            h.device.size = landscape
            actions(tap(100, 300))
        }.thenActions(finishCall())
        h.pilot.send("tap it")
        h.settle()
        assertTrue(h.ui.paused.isEmpty(), h.ui.paused.toString())
        assertTrue(h.outcomes().last().startsWith("finish"))
    }

    @Test
    fun noRefusalResetsTheFailureCountEither() = runTest {
        val h = Harness(this)
        h.framesFollowTheScreen()
        repeat(5) { h.device.results += DeviceResult.Failed("Nothing happened.") }
        h.brain.thenActions(waitCall())
        for (i in 0 until 4) h.brain.thenActions(tap(100 + i * 10, 300))
        h.brain.then { _ ->
            h.device.size = landscape
            actions(tap(100, 300))
        }.thenActions(tap(500, 300)).thenActions(finishCall())
        h.pilot.send("tap it")
        h.settle()
        assertEquals(listOf<PauseReason>(PauseReason.FailureLimit), h.ui.paused)
    }

    @Test
    fun anApprovalIsNotCarriedPastARefusal() = runTest {
        val h = Harness(this)
        h.framesFollowTheScreen()
        h.device.userDriving = MutableStateFlow(false)
        val send = { tap(970, 1000, "Tap Send", "risky" to true, "risk_reason" to "Sends the message") }
        h.brain.thenActions(waitCall()).then { _ ->
            h.device.size = landscape
            actions(send())
        }.thenActions(send()).thenActions(finishCall())
        h.pilot.send("send it")
        h.settle()
        // Approved, refused by the shape check, chosen again: asked again.
        assertEquals(2, h.ui.confirms.size)
        assertEquals(1, h.device.touches().size)
        assertTrue(h.traces.none { "used for its retry" in it || "kept for its retry" in it })
    }

    @Test
    fun theSecondRefusalInARowPausesAndContinueStartsTheCountAgain() = runTest {
        val h = Harness(this)
        h.framesFollowTheScreen()
        h.brain.thenActions(waitCall()).then { _ ->
            h.device.size = landscape
            actions(tap(100, 300))
        }.then { _ ->
            h.device.size = portrait
            actions(tap(100, 300))
        }
        h.pilot.send("tap it")
        h.settle()
        assertEquals(listOf<PauseReason>(PauseReason.ScreenTurning), h.ui.paused)
        assertEquals(PilotState.Paused(PauseReason.ScreenTurning), h.pilot.state.value)
        assertEquals(listOf("wait -> done") + List(2) { "tap -> not run (screen changed shape)" }, h.outcomes())
        assertTrue(h.device.touches().isEmpty())

        // Continue: one more refusal alone does not pause.
        h.brain.then { _ ->
            h.device.size = landscape
            actions(tap(100, 300))
        }.thenActions(tap(120, 300)).thenActions(finishCall())
        h.pilot.continueTask()
        h.settle()
        assertEquals(1, h.ui.paused.size)
        assertEquals(listOf("tap 120,300"), h.device.touches())
    }

    @Test
    fun anAimedActionThatRanInBetweenStartsTheCountAgain() = runTest {
        val h = Harness(this)
        h.framesFollowTheScreen()
        h.brain.thenActions(waitCall()).then { _ ->
            h.device.size = landscape
            actions(tap(100, 300))
        }.thenActions(tap(110, 300)).then { _ ->
            h.device.size = portrait
            actions(tap(100, 300))
        }.thenActions(finishCall())
        h.pilot.send("tap it")
        h.settle()
        assertTrue(h.ui.paused.isEmpty())
        assertEquals(
            listOf("wait -> done", "tap -> not run (screen changed shape)", "tap -> done", "tap -> not run (screen changed shape)", "finish -> ends the run"),
            h.outcomes(),
        )
    }

    @Test
    fun actionsWithoutAPositionInBetweenDoNotStartTheCountAgain() = runTest {
        val h = Harness(this)
        h.framesFollowTheScreen()
        h.brain.thenActions(waitCall()).then { _ ->
            h.device.size = landscape
            actions(tap(100, 300))
        }.thenActions(back()).thenActions(waitCall()).then { _ ->
            h.device.size = portrait
            actions(call("swipe", "x1" to 100, "y1" to 800, "x2" to 100, "y2" to 200, "intent" to "Scroll"))
        }
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf<PauseReason>(PauseReason.ScreenTurning), h.ui.paused)
        assertEquals(listOf("back"), h.device.actions)
        assertEquals("swipe -> not run (screen changed shape)", h.outcomes().last())
    }
}
