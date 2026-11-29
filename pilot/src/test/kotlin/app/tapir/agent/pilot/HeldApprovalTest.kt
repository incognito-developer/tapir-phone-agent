package app.tapir.agent.pilot

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An approval whose step did not run only because the user had Tapir's panel. */
class HeldApprovalTest {
    private fun FakeDevice.taps() = actions.filter { it.startsWith("tap ") }

    private fun meta(intent: String = "Tap Send") = Meta(intent, "", Outcome.NONE, "", risky = true, riskReason = "sends", memo = emptyList())
    private fun tapAt(x: Float, y: Float, intent: String = "Tap Send") = Action.Tap(meta(intent), Point(x, y), "tap")
    private val causes = setOf(ConfirmCause.MODEL_FLAGGED)
    private val app = "com.samsung.android.messaging"

    @Test
    fun theSameStepAtTheSamePlaceInTheSameAppIsAnsweredOnce() {
        val h = HeldApproval()
        h.keep(tapAt(0.9f, 0.95f), app, causes, now = 1_000)
        assertTrue(h.holding)
        // The model's retry lands a little apart and words it differently: still the same step.
        assertTrue(h.take(tapAt(0.905f, 0.952f, intent = "Send the message"), app, causes, now = 5_000))
        // One use.
        assertFalse(h.holding)
        assertFalse(h.take(tapAt(0.9f, 0.95f), app, causes, now = 6_000))
    }

    @Test
    fun anythingElseAsksAgainAndUsesItUp() {
        fun held() = HeldApproval().apply { keep(tapAt(0.9f, 0.95f), app, causes, now = 0) }
        // Another place, another action, another app.
        assertFalse(held().take(tapAt(0.5f, 0.95f), app, causes, now = 1))
        assertFalse(held().take(Action.LongPress(meta(), Point(0.9f, 0.95f), "long"), app, causes, now = 1))
        assertFalse(held().take(tapAt(0.9f, 0.95f), "com.example.other", causes, now = 1))
        // A reason the user was not asked about.
        assertFalse(held().take(tapAt(0.9f, 0.95f), app, causes + ConfirmCause.APP_EXTRA_CONFIRM, now = 1))
        // Too late.
        assertFalse(held().take(tapAt(0.9f, 0.95f), app, causes, now = HeldApproval.MAX_AGE_MILLIS + 1))
        // Another step came first: it used the approval up.
        val h = held()
        assertFalse(h.take(tapAt(0.2f, 0.3f), app, emptySet(), now = 1))
        assertFalse(h.take(tapAt(0.9f, 0.95f), app, causes, now = 2))
        // The user drove the screen meanwhile.
        val d = held()
        d.userDrove()
        assertFalse(d.take(tapAt(0.9f, 0.95f), app, causes, now = 1))
    }

    // ---- in the step loop ----------------------------------------------------------------------

    private fun sendTap() = tap(970, 2280, "Tap Send", "risky" to true, "risk_reason" to "Sends the message")

    @Test
    fun anApprovedStepNotRunBecauseOfThePanelRunsOnItsRetryWithoutAskingAgain() = runTest {
        val h = Harness(this)
        // The user only had Tapir's panel (its typing focus), never the screen.
        h.device.userDriving = MutableStateFlow(false)
        h.device.results += DeviceResult.UserInControl
        h.brain.thenActions(waitCall()).thenActions(sendTap()).thenActions(sendTap()).thenActions(finishCall())
        h.pilot.send("send it")
        h.settle()
        assertEquals(1, h.ui.confirms.size)
        assertEquals(2, h.device.taps().size)
        assertEquals(1, h.device.taps().toSet().size)
        assertTrue(h.traces.any { "used for its retry" in it })
    }

    @Test
    fun aDifferentStepAfterThatIsAskedAboutAgain() = runTest {
        val h = Harness(this)
        h.device.userDriving = MutableStateFlow(false)
        h.device.results += DeviceResult.UserInControl
        val other = tap(100, 300, "Tap Delete", "risky" to true, "risk_reason" to "Deletes it")
        h.brain.thenActions(waitCall()).thenActions(sendTap()).thenActions(other).thenActions(finishCall())
        h.pilot.send("send it")
        h.settle()
        assertEquals(2, h.ui.confirms.size)
    }

    @Test
    fun ifTheUserDroveTheScreenTheRetryIsAskedAboutAgain() = runTest {
        val h = Harness(this)
        // Not run while the user drives the screen (took it over / paused it by touch).
        h.device.userDriving = MutableStateFlow(true)
        h.device.results += DeviceResult.UserInControl
        h.brain.thenActions(waitCall()).thenActions(sendTap()).thenActions(sendTap()).thenActions(finishCall())
        h.pilot.send("send it")
        h.settle()
        assertEquals(2, h.ui.confirms.size)
        assertEquals(2, h.device.taps().size)
        assertEquals(1, h.device.taps().toSet().size)
    }

    @Test
    fun aDeniedStepIsNeverHeld() = runTest {
        val h = Harness(this)
        h.device.userDriving = MutableStateFlow(false)
        var n = 0
        h.ui.approve = { n++ > 0 } // denied first, approved second
        h.brain.thenActions(waitCall()).thenActions(sendTap()).thenActions(sendTap()).thenActions(finishCall())
        h.pilot.send("send it")
        h.settle()
        assertEquals(2, h.ui.confirms.size)
        assertEquals(1, h.device.taps().size)
    }
}
