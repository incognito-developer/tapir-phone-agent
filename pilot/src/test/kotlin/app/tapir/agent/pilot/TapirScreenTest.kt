package app.tapir.agent.pilot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Tapir's own screen in front during a direct-control task ([Device.screenAway]). */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TapirScreenTest {
    private fun sendTap() = tap(970, 2280, "Tap Send", "risky" to true, "risk_reason" to "Sends the message")

    /** A task that opened Maps and then was held for Tapir's screen during its next model call. */
    private fun TestScope.heldInTapir(then: FakeBrain.() -> Unit): Harness {
        val h = Harness(this)
        h.device.onReturn = {} // the test brings the screen back itself
        h.brain.thenActions(openApp("Maps")).then { _ -> awaitCancellation() }
        then(h.brain)
        h.pilot.send("book a table")
        h.settle()
        h.device.openTapir()
        h.settle()
        assertEquals(PilotState.WaitingForUser(WaitReason.USER_IN_CONTROL), h.pilot.state.value)
        return h
    }

    @Test
    fun aMessageInTapirIsAnsweredThereFromTheOldScreenshot() = runTest {
        val h = heldInTapir { thenActions(replyCall("It opens at six.")).thenActions(finishCall()) }
        val captures = h.device.captures
        h.pilot.send("when does it open?")
        h.settle()
        val talk = h.brain.steps.last()
        assertTrue(TaskRunner.AWAY_NOTE in talk.text)
        assertTrue("- when does it open?" in talk.text)
        assertEquals(captures, h.device.captures, "no new look for a talk turn")
        assertEquals(listOf("It opens at six."), h.ui.said)
        assertEquals(0, h.device.returnRequests, "a reply stays in Tapir")
        assertEquals(PilotState.WaitingForUser(WaitReason.USER_IN_CONTROL), h.pilot.state.value)

        h.device.comeBack()
        h.settle()
        val after = h.brain.steps.last()
        assertTrue(TaskRunner.USER_HAD_TAPIR in after.text)
        assertFalse(TaskRunner.USER_HAD_SCREEN in after.text)
        assertFalse(TaskRunner.AWAY_NOTE in after.text)
        assertEquals(captures + 1, h.device.captures)
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
    }

    @Test
    fun aScreenActionChosenInTapirIsNotRunGoesBackAndIsAskedAgain() = runTest {
        val h = heldInTapir { thenActions(tap(500, 500, "Tap Reserve")).thenActions(finishCall()) }
        val actionsBefore = h.device.actions.toList()
        h.pilot.send("go ahead")
        h.settle()
        assertEquals(1, h.device.returnRequests)
        assertEquals(actionsBefore, h.device.actions, "nothing is run while Tapir is in front")
        assertEquals(PilotState.WaitingForUser(WaitReason.USER_IN_CONTROL), h.pilot.state.value)

        h.device.comeBack()
        h.settle()
        val again = h.brain.steps.last()
        assertTrue(TaskRunner.CHOSEN_AWAY in again.text)
        assertTrue(TaskRunner.USER_HAD_TAPIR in again.text)
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
        assertTrue(h.traces.any { "chosen on Tapir's screen" in it })
    }

    @Test
    fun continueWithoutAMessageJustWaitsForTheReturn() = runTest {
        val h = heldInTapir { thenActions(finishCall()) }
        val calls = h.brain.requests.size
        testScheduler.advanceTimeBy(5 * 60_000L)
        h.settle()
        assertEquals(calls, h.brain.requests.size)
        h.device.comeBack()
        h.settle()
        assertTrue(TaskRunner.USER_HAD_TAPIR in h.brain.steps.last().text)
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
    }

    @Test
    fun anAnswerGivenInTapirGetsATalkTurnFirst() = runTest {
        val h = Harness(this)
        h.device.onReturn = {}
        val answered = CompletableDeferred<String>()
        h.ui.answer = { answered.await() }
        h.brain.thenActions(openApp("Maps")).thenActions(askCall("Which time?")).thenActions(replyCall("Booking 7pm then."))
        h.pilot.send("book a table")
        h.settle()
        h.device.openTapir()
        answered.complete("7pm")
        h.settle()
        val talk = h.brain.steps.last()
        assertTrue(TaskRunner.AWAY_NOTE in talk.text)
        assertTrue("- Answer to \"Which time?\": 7pm" in talk.text)
        assertEquals("Booking 7pm then.", h.ui.said.last())
    }

    @Test
    fun handOverDoneInTapirGetsATalkTurnFirst() = runTest {
        val h = Harness(this)
        h.device.onReturn = {}
        val done = CompletableDeferred<HandBack>()
        h.ui.handBack = { done.await() }
        h.brain.thenActions(openApp("Maps")).thenActions(handOverCall()).thenActions(tap(1, 1)).thenActions(finishCall())
        h.pilot.send("log in and book")
        h.settle()
        h.device.openTapir()
        done.complete(HandBack.DONE)
        h.settle()
        assertTrue(TaskRunner.AWAY_NOTE in h.brain.steps.last().text)
        assertEquals(1, h.device.returnRequests)
        assertFalse(h.device.actions.any { it.startsWith("tap") })
        h.device.comeBack()
        h.settle()
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
    }

    @Test
    fun anApprovalGivenInTapirRunsBackInTheAppForTheSameActionAtTheSamePlace() = runTest {
        val h = Harness(this)
        h.device.userDriving = kotlinx.coroutines.flow.MutableStateFlow(false)
        h.ui.approve = {
            h.device.openTapir() // the user answered in Tapir's chat
            true
        }
        h.brain.thenActions(openApp("Maps")).thenActions(sendTap()).thenActions(sendTap()).thenActions(finishCall())
        h.pilot.send("send it")
        h.settle()
        assertEquals(1, h.device.returnRequests)
        assertEquals(1, h.ui.confirms.size, "not asked again for the same action at the same place")
        assertEquals(1, h.device.taps().size, "run once, back in the app")
        assertTrue(TaskRunner.NOT_RUN_AWAY_APPROVED in h.brain.steps[2].text)
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
    }

    @Test
    fun anApprovalGivenInTapirIsAskedAgainForAnotherPlace() = runTest {
        val h = Harness(this)
        h.device.userDriving = kotlinx.coroutines.flow.MutableStateFlow(false)
        var n = 0
        h.ui.approve = {
            if (n++ == 0) h.device.openTapir()
            true
        }
        val elsewhere = tap(100, 300, "Tap Send", "risky" to true, "risk_reason" to "Sends the message")
        h.brain.thenActions(openApp("Maps")).thenActions(sendTap()).thenActions(elsewhere).thenActions(finishCall())
        h.pilot.send("send it")
        h.settle()
        assertEquals(2, h.ui.confirms.size)
        assertEquals(1, h.device.taps().size)
    }

    @Test
    fun aMessageToAPausedTaskWhileInTapirIsAnsweredFromThere() = runTest {
        val h = Harness(this)
        h.device.onReturn = {}
        h.brain.thenActions(openApp("Maps")).then(BrainResult.Failed(BrainFailure.NETWORK, null)).thenActions(replyCall("Still here."))
        h.pilot.send("book a table")
        h.settle()
        assertTrue(h.pilot.state.value is PilotState.Paused)
        h.device.openTapir()
        val captures = h.device.captures
        h.pilot.send("are you there?")
        h.settle()
        assertTrue(TaskRunner.AWAY_NOTE in h.brain.steps.last().text)
        assertEquals(captures, h.device.captures)
        assertEquals("Still here.", h.ui.said.last())
    }

    @Test
    fun timeTheUserHasTheScreenDuringAWaitDoesNotCount() = runTest {
        val h = Harness(this, config = PilotConfig(ownPackageName = Harness.OWN, maxActiveMillis = 6_000))
        h.brain.thenActions(openApp("Maps")).thenActions(waitCall(seconds = 10)).thenActions(finishCall())
        h.pilot.send("wait for it")
        testScheduler.advanceTimeBy(1_500) // into the 10 s wait
        h.device.userInControl.value = true
        testScheduler.advanceTimeBy(60_000)
        h.device.userInControl.value = false
        h.settle()
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
    }
}

private fun FakeDevice.taps() = actions.filter { it.startsWith("tap") }
