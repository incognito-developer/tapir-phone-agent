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

    // ---- a message to a paused task continues it as Continue does (m43) -----------------------

    @Test
    fun aMessageOnAStepLimitPauseGrantsMoreStepsLikeContinue() = runTest {
        val h = Harness(this, PilotConfig(Harness.OWN, maxSteps = 2))
        h.brain.thenActions(openApp("Maps")).thenActions(waitCall(1)).thenActions(waitCall(1)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.StepLimit), h.pilot.state.value)
        h.pilot.send("keep going")
        h.settle()
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
        assertEquals(listOf<PauseReason>(PauseReason.StepLimit), h.ui.paused, "not paused again at once")
        val last = h.brain.steps.last().text
        assertTrue("This is step 4; 1 steps left" in last, "the steps count from zero again")
        assertTrue("- keep going" in last)
    }

    @Test
    fun aMessageOnAFailureLimitPauseRunsTheNextStep() = runTest {
        val h = Harness(this)
        h.device.foreground = null // the app in front is not known: every touch is refused
        repeat(5) { n -> h.brain.thenActions(tap(n + 1, 1)) }
        h.brain.thenActions(tap(9, 9)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.FailureLimit), h.pilot.state.value)
        assertTrue(h.device.actions.isEmpty())
        h.device.foreground = "com.example.maps"
        h.pilot.send("the app is open now")
        h.settle()
        assertEquals(listOf("tap 9,9"), h.device.actions)
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
        assertEquals(listOf<PauseReason>(PauseReason.FailureLimit), h.ui.paused)
    }

    @Test
    fun aMessageToATaskRestoredAtItsFailureLimitContinuesIt() = runTest {
        val h = Harness(this)
        h.store.saved = TaskSnapshot(
            request = "find coffee", title = "find coffee", conversation = emptyList(), summary = null,
            log = listOf("1. Open Maps | open_app(\"Maps\") → done"), memo = emptyList(), additions = emptyList(),
            step = 6, stepsSinceContinue = 6, activeMillis = 3_000, consecutiveFailures = 5, budgetTokens = 110,
            usage = TokenUsage(input = 100, output = 10), allowedOnce = setOf("com.example.maps"),
            deniedApps = emptySet(), handOverOffered = emptySet(),
        )
        h.pilot.restore()
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.Interrupted), h.pilot.state.value)
        h.brain.thenActions(finishCall("Found it"))
        h.pilot.send("go on")
        h.settle()
        assertEquals(PilotState.Finished("Found it", true), h.pilot.state.value)
        assertTrue("- go on" in h.brain.steps.single().text)
    }

    @Test
    fun aMessageWhileWorkingIsReadByTheRunningTaskAndResetsNothing() = runTest {
        val h = Harness(this, PilotConfig(Harness.OWN, maxSteps = 3))
        val gate = CompletableDeferred<Unit>()
        h.brain.thenActions(openApp("Maps"))
            .then { gate.await(); actions(waitCall(1)) }
            .thenActions(waitCall(1)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertTrue(h.pilot.state.value is PilotState.Working)
        h.pilot.send("also check the hours")
        gate.complete(Unit)
        h.settle()
        // The message reached the model in the running task; the step limit still counts from the start.
        assertTrue(h.brain.steps.any { "- also check the hours" in it.text })
        assertEquals(PilotState.Paused(PauseReason.StepLimit), h.pilot.state.value)
    }

    @Test
    fun aMessageSentDuringAHandOverReachesTheNextStep() = runTest {
        val h = Harness(this)
        // The chat puts the message in before it ends the hand-over (ChatSession.send).
        h.ui.handBack = { h.pilot.send("다 됐어"); HandBack.DONE }
        h.brain.thenActions(openApp("Maps")).thenActions(handOverCall()).thenActions(tap(5, 5)).thenActions(finishCall())
        h.pilot.send("sign in")
        h.settle()
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
        assertTrue("- 다 됐어" in h.brain.steps[2].text, "the step right after the hand-back reads it")
        assertEquals(listOf("open com.example.maps", "tap 5,5"), h.device.actions)
    }

    @Test
    fun aMessageSentDuringTheSignInHandOverReachesTheNextStep() = runTest {
        val h = Harness(this)
        h.ui.handBack = { h.pilot.send("done, signed in"); HandBack.DONE }
        h.brain.thenActions(openApp("Maps"))
            .thenActions(typeText("a", "Type the password"))
            .thenActions(typeText("b", "Type the PIN"))
            .thenActions(finishCall())
        h.pilot.send("sign in")
        h.settle()
        assertEquals(listOf<HandOverRequest>(HandOverRequest.SecretStep), h.ui.handOvers)
        assertTrue("- done, signed in" in h.brain.steps.last().text)
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
    }
}
