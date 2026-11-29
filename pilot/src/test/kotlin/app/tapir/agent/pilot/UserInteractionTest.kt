package app.tapir.agent.pilot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class UserInteractionTest {

    @Test
    fun handOverCapturesNothingAndCallsNoBrainWhileTheUserDrives() = runTest {
        val h = Harness(this)
        val handBack = CompletableDeferred<HandBack>()
        h.ui.handBack = { handBack.await() }
        h.brain.thenActions(openApp("Maps")).thenActions(handOverCall("로그인해 주세요")).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(PilotState.WaitingForUser(WaitReason.HAND_OVER), h.pilot.state.value)
        assertEquals(listOf<HandOverRequest>(HandOverRequest.Requested("로그인해 주세요")), h.ui.handOvers)
        val captures = h.device.captures
        val calls = h.brain.requests.size
        testScheduler.advanceTimeBy(10 * 60_000L)
        h.settle()
        assertEquals(captures, h.device.captures)
        assertEquals(calls, h.brain.requests.size)

        handBack.complete(HandBack.DONE)
        h.settle()
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
        assertTrue("hand_over → the user handed the screen back" in h.brain.steps.last().text)
        assertEquals(2, h.brain.steps.last().images.size, "a fresh screenshot after the hand-back")
    }

    @Test
    fun userTakingTheScreenCancelsTheCallAndWaitsForThem() = runTest {
        val h = Harness(this)
        var cancelled = false
        h.brain.thenActions(openApp("Maps")).then { _ ->
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }.thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        val captures = h.device.captures
        h.device.userInControl.value = true
        h.settle()
        assertTrue(cancelled)
        assertEquals(PilotState.WaitingForUser(WaitReason.USER_IN_CONTROL), h.pilot.state.value)
        testScheduler.advanceTimeBy(60_000)
        h.settle()
        assertEquals(captures, h.device.captures)
        assertEquals(2, h.brain.requests.size)

        h.device.userInControl.value = false
        h.settle()
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
        assertTrue(TaskRunner.USER_HAD_SCREEN in h.brain.steps.last().text)
    }

    @Test
    fun messageDuringATaskIsQueuedForTheNextStep() = runTest {
        val h = Harness(this)
        val release = CompletableDeferred<Unit>()
        h.brain.thenActions(openApp("Maps")).then { _ ->
            release.await()
            actions(tap(1, 1))
        }.thenActions(finishCall())
        h.pilot.send("find coffee")
        h.settle()
        h.pilot.send("make it decaf")
        h.settle()
        release.complete(Unit)
        h.settle()
        val last = h.brain.steps.last().text
        assertTrue("# Messages from the user during this task (newest last)\n- make it decaf" in last)
        assertTrue("# Request from the user\nfind coffee" in last)
        assertEquals(1, h.ui.cards.size, "still the same task")
    }

    @Test
    fun typedMessageAnswersAnOpenQuestion() = runTest {
        val h = Harness(this)
        h.ui.answer = { awaitCancellation() }
        h.brain.thenActions(askCall("Which size?", listOf("Small", "Large"))).thenActions(replyCall("ok"))
        h.pilot.send("order coffee")
        h.settle()
        assertEquals(PilotState.WaitingForUser(WaitReason.QUESTION), h.pilot.state.value)
        h.pilot.send("Large")
        h.settle()
        assertTrue("- Answer to \"Which size?\": Large" in h.brain.steps.last().text)
        assertTrue(h.ui.cards.isEmpty(), "a question alone starts no task card")
    }

    @Test
    fun stopCancelsAPendingCallAtOnce() = runTest {
        val h = Harness(this)
        var cancelled = false
        h.brain.thenActions(openApp("Maps")).then { _ ->
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        h.pilot.send("go")
        h.settle()
        h.pilot.send("queued, then dropped")
        h.pilot.stop()
        h.settle()
        assertTrue(cancelled)
        assertEquals(PilotState.Idle, h.pilot.state.value)
        assertEquals(false, h.card.finished)
        assertEquals(null, h.store.saved)
        assertEquals(2, h.brain.requests.size, "the queued message started nothing")

        h.brain.thenActions(replyCall("hi"))
        h.pilot.send("hello")
        h.settle()
        assertTrue("Task result: Stopped by the user after 1 steps." in h.brain.steps.last().text)
    }

    @Test
    fun stopRightAfterSendStillStops() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps"))
        h.pilot.send("go")
        h.pilot.stop()
        h.settle()
        assertTrue(h.device.actions.isEmpty())
        assertEquals(PilotState.Idle, h.pilot.state.value)
    }

    @Test
    fun stopWhilePausedEndsTheTask() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).then(BrainResult.Failed(BrainFailure.NETWORK))
        h.pilot.send("go")
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.BrainFailed(BrainFailure.NETWORK)), h.pilot.state.value)
        h.pilot.stop()
        h.settle()
        assertEquals(PilotState.Idle, h.pilot.state.value)
        assertEquals(null, h.store.saved)
        assertFalse(h.card.finished!!)
    }

    @Test
    fun brainFailurePausesAndContinueRetries() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).then(BrainResult.Failed(BrainFailure.RATE_LIMITED)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf<PauseReason>(PauseReason.BrainFailed(BrainFailure.RATE_LIMITED)), h.ui.paused)
        assertTrue(h.store.saved != null)
        h.pilot.continueTask()
        h.settle()
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
        assertEquals(1, h.ui.cards.size, "the same card continues")
    }

    @Test
    fun repeatedContinueIsUsedOnlyOnce() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps"))
            .then(BrainResult.Failed(BrainFailure.NETWORK))
            .then(BrainResult.Failed(BrainFailure.NETWORK))
            .thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        h.pilot.continueTask()
        h.pilot.continueTask() // a double tap: belongs to the same pause
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.BrainFailed(BrainFailure.NETWORK)), h.pilot.state.value)
        assertEquals(3, h.brain.requests.size)
        h.pilot.continueTask()
        h.settle()
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
    }

    @Test
    fun aThrowingPortEndsTheTaskButNotThePilot() = runTest {
        val h = Harness(this)
        val errors = mutableListOf<Throwable>()
        val throwing = object : Device by h.device {
            override suspend fun openApp(packageName: String): DeviceResult = error("adapter bug")
        }
        val pilot = Pilot(h.brain, throwing, h.ui, h.policy, h.store, PilotConfig(Harness.OWN), h.pilotScope, onError = { errors += it })
        h.brain.thenActions(openApp("Maps")).thenActions(replyCall("still here"))
        pilot.send("go")
        h.settle()
        assertEquals("adapter bug", errors.single().message)
        assertEquals(PilotState.Idle, pilot.state.value)
        assertEquals(false, h.card.finished)
        pilot.send("hello?")
        h.settle()
        assertEquals(listOf("still here"), h.ui.said)
    }

    @Test
    fun messageWhilePausedContinuesWithIt() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).then(BrainResult.Failed(BrainFailure.OVERLOADED)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        h.pilot.send("try again please")
        h.settle()
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
        assertTrue("- try again please" in h.brain.steps.last().text)
    }
}
