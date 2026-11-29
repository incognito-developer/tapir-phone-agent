package app.tapir.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentScreenNavigationTest {

    // --- opening: pill, task card, notification ---

    @Test
    fun opensStraightIntoPipOnApi33AndLater() {
        for (sdk in 33..36) {
            assertEquals(AgentScreenEntry.LAUNCH_INTO_PIP, agentScreenEntry(sdk, virtualScreenActive = true, view = AgentView.NONE, pipAllowed = true))
        }
    }

    @Test
    fun api31And32StartThenEnterPip() {
        for (sdk in 31..32) {
            assertEquals(AgentScreenEntry.START_THEN_ENTER_PIP, agentScreenEntry(sdk, virtualScreenActive = true, view = AgentView.NONE, pipAllowed = true))
        }
    }

    @Test
    fun pressingAgainWhileAViewIsUpExpandsIt() {
        for (sdk in 31..36) for (view in listOf(AgentView.PIP, AgentView.FULL)) {
            assertEquals(AgentScreenEntry.EXPAND, agentScreenEntry(sdk, virtualScreenActive = true, view = view, pipAllowed = true))
            assertEquals(AgentScreenEntry.EXPAND, agentScreenEntry(sdk, virtualScreenActive = true, view = view, pipAllowed = false))
        }
    }

    @Test
    fun pipOffForTapirOpensTheFullScreenAsBefore() {
        for (sdk in 31..36) {
            assertEquals(AgentScreenEntry.FULL_SCREEN, agentScreenEntry(sdk, virtualScreenActive = true, view = AgentView.NONE, pipAllowed = false))
        }
    }

    @Test
    fun noVirtualScreenMeansTheChat() {
        for (view in AgentView.entries) {
            assertEquals(AgentScreenEntry.CHAT, agentScreenEntry(36, virtualScreenActive = false, view = view, pipAllowed = true))
        }
    }

    // --- leaving the full screen with Back or the close button ---

    @Test
    fun backShrinksToPipWhenItCan() {
        assertEquals(LeaveFullScreen.SHRINK_TO_PIP, leaveFullScreen(virtualScreenActive = true, inPip = false, pipAllowed = true))
    }

    @Test
    fun backClosesTheViewWhenPipIsNotPossible() {
        assertEquals(LeaveFullScreen.CLOSE, leaveFullScreen(virtualScreenActive = true, inPip = false, pipAllowed = false))
        assertEquals(LeaveFullScreen.CLOSE, leaveFullScreen(virtualScreenActive = false, inPip = false, pipAllowed = true))
        assertEquals(LeaveFullScreen.CLOSE, leaveFullScreen(virtualScreenActive = true, inPip = true, pipAllowed = true))
    }

    // --- the PiP-only view ---

    @Test
    fun pipViewStaysWhileInPip() {
        assertEquals(PipViewStep.STAY, pipViewStep(virtualScreenActive = true, fullShowing = false, phase = PipViewPhase.IN_PIP, started = true))
    }

    @Test
    fun theFirstFramesBeforeThePipCallbackDecideNothing() {
        // The S22 case: started, not yet reported in PiP. It must neither close nor open the full screen.
        for (started in listOf(true, false)) {
            assertEquals(PipViewStep.STAY, pipViewStep(virtualScreenActive = true, fullShowing = false, phase = PipViewPhase.AWAITING_PIP, started = started))
        }
    }

    @Test
    fun onlyTheTimeoutWithoutPipHandsOffToTheFullScreen() {
        assertEquals(PipViewStep.HAND_OFF_TO_FULL, pipViewStep(virtualScreenActive = true, fullShowing = false, phase = PipViewPhase.PIP_NEVER_CAME, started = true))
        assertEquals(PipViewStep.CLOSE, pipViewStep(virtualScreenActive = true, fullShowing = false, phase = PipViewPhase.PIP_NEVER_CAME, started = false))
        assertTrue(PIP_CONFIRM_TIMEOUT_MILLIS >= 1_000)
    }

    @Test
    fun leavingPipWaitsForResumeOrStop() {
        assertEquals(PipViewStep.STAY, pipViewStep(virtualScreenActive = true, fullShowing = false, phase = PipViewPhase.LEFT_PIP, started = true))
    }

    @Test
    fun pipViewClosesWhenTheFullScreenIsUpOrTheScreenEnded() {
        for (phase in PipViewPhase.entries) {
            assertEquals(PipViewStep.CLOSE, pipViewStep(virtualScreenActive = true, fullShowing = true, phase = phase, started = true))
            assertEquals(PipViewStep.CLOSE, pipViewStep(virtualScreenActive = false, fullShowing = false, phase = phase, started = true))
        }
    }

    // --- dismissed vs expanded ---

    @Test
    fun draggedAwayIsADismissal() {
        val t = PipExitTracker()
        t.pipChanged(inPip = true, started = true)
        t.stopped() // the system stops it first
        assertEquals(PipExit.DISMISSED, t.pipChanged(inPip = false, started = false))
        assertFalse(t.resumed(inPipNow = false)) // opening Tapir later is not an expansion
    }

    @Test
    fun stoppedBeforeACallbackThatSaysStartedIsStillADismissal() {
        val t = PipExitTracker()
        t.pipChanged(inPip = true, started = true)
        t.stopped()
        assertEquals(PipExit.DISMISSED, t.pipChanged(inPip = false, started = true))
        assertFalse(t.resumed(inPipNow = false))
    }

    @Test
    fun leftWhileStartedThenResumedIsAnExpansionOnce() {
        val t = PipExitTracker()
        t.pipChanged(inPip = true, started = true)
        assertEquals(PipExit.UNDECIDED, t.pipChanged(inPip = false, started = true))
        assertTrue(t.resumed(inPipNow = false))
        assertFalse(t.resumed(inPipNow = false))
    }

    @Test
    fun leftWhileStartedThenStoppedIsNotAnExpansion() {
        val t = PipExitTracker()
        t.pipChanged(inPip = true, started = true)
        assertEquals(PipExit.UNDECIDED, t.pipChanged(inPip = false, started = true))
        t.stopped()
        assertFalse(t.resumed(inPipNow = false))
    }

    @Test
    fun aResumeThatOvertakesTheCallbackIsAnExpansionAndTheLateCallbackChangesNothing() {
        val t = PipExitTracker()
        t.pipChanged(inPip = true, started = true)
        assertTrue(t.resumed(inPipNow = false))
        assertEquals(PipExit.NONE, t.pipChanged(inPip = false, started = true))
        assertFalse(t.resumed(inPipNow = false))
    }

    @Test
    fun notInPipBeforeEverBeingInPipIsNothing() {
        val t = PipExitTracker()
        assertEquals(PipExit.NONE, t.pipChanged(inPip = false, started = true))
        assertFalse(t.resumed(inPipNow = false))
    }

    @Test
    fun resumedWhileStillInPipIsNotAnExpansion() {
        val t = PipExitTracker()
        t.pipChanged(inPip = true, started = true)
        assertFalse(t.resumed(inPipNow = true))
    }

    @Test
    fun screenOffAndOnInPipThenExpandedIsAnExpansion() {
        val t = PipExitTracker()
        t.pipChanged(inPip = true, started = true)
        t.stopped()
        t.started()
        assertEquals(PipExit.UNDECIDED, t.pipChanged(inPip = false, started = true))
        assertTrue(t.resumed(inPipNow = false))
    }

    // --- Home from the chat ---

    @Test
    fun homeFromTheChatShrinksToPipOnlyWithARunningScreenAndNoViewUp() {
        assertTrue(chatLeavesIntoPip(virtualScreenActive = true, view = AgentView.NONE, pipAllowed = true, openingAgentView = false))
        assertFalse(chatLeavesIntoPip(virtualScreenActive = false, view = AgentView.NONE, pipAllowed = true, openingAgentView = false))
        assertFalse(chatLeavesIntoPip(virtualScreenActive = true, view = AgentView.PIP, pipAllowed = true, openingAgentView = false))
        assertFalse(chatLeavesIntoPip(virtualScreenActive = true, view = AgentView.FULL, pipAllowed = true, openingAgentView = false))
        assertFalse(chatLeavesIntoPip(virtualScreenActive = true, view = AgentView.NONE, pipAllowed = false, openingAgentView = false))
        assertFalse(chatLeavesIntoPip(virtualScreenActive = true, view = AgentView.NONE, pipAllowed = true, openingAgentView = true))
    }

    // --- the invisible host ---

    @Test
    fun hostHandlesRequestsAndOpensFullScreenWhenBroughtBack() {
        assertEquals(PipHostStep.HANDLE_REQUEST, pipHostStep(hasRequest = true, hosting = false))
        assertEquals(PipHostStep.HANDLE_REQUEST, pipHostStep(hasRequest = true, hosting = true))
        assertEquals(PipHostStep.OPEN_FULL, pipHostStep(hasRequest = false, hosting = true))
        assertEquals(PipHostStep.FINISH, pipHostStep(hasRequest = false, hosting = false))
    }

    @Test
    fun theHostsRecentsCardOpensTheFullScreenOrJustGoesAway() {
        // Tapping the "Agent screen" card while the PiP window is up brings the host back with no
        // new request (a launch from history is never a request): the full agent screen opens.
        assertEquals(PipHostStep.OPEN_FULL, pipHostStep(hasRequest = false, hosting = true))
        // The card of a host the system recreated (no PiP window any more): it only goes away.
        assertEquals(PipHostStep.FINISH, pipHostStep(hasRequest = false, hosting = false))
    }

    @Test
    fun hostLeavesOnlyWhenItsPipWindowIsGoneAndItIsInTheBackground() {
        assertTrue(pipHostShouldFinish(hosting = true, pipViewShowing = false, hostInFront = false))
        assertFalse(pipHostShouldFinish(hosting = true, pipViewShowing = false, hostInFront = true)) // "full screen" brings it back first
        assertFalse(pipHostShouldFinish(hosting = true, pipViewShowing = true, hostInFront = false))
        assertFalse(pipHostShouldFinish(hosting = false, pipViewShowing = false, hostInFront = false))
    }

    // --- the tracker ---

    @Test
    fun trackerReportsWhichViewIsUp() {
        val t = AgentViewTracker()
        assertEquals(AgentView.NONE, t.view.value)
        t.pipView(showing = true)
        assertEquals(AgentView.PIP, t.view.value)
        assertTrue(t.pipViewShowing.value)
        t.fullScreen(started = true, inPip = false)
        assertEquals(AgentView.FULL, t.view.value)
        t.pipView(showing = false)
        assertFalse(t.pipViewShowing.value)
        assertEquals(AgentView.FULL, t.view.value)
        t.fullScreen(started = true, inPip = true)
        assertEquals(AgentView.PIP, t.view.value)
        t.fullScreen(started = false, inPip = false)
        assertEquals(AgentView.NONE, t.view.value)
    }

    @Test
    fun theChatAsPipCountsAsAPipView() {
        val t = AgentViewTracker()
        t.chatPip(inPip = true)
        assertEquals(AgentView.PIP, t.view.value)
        assertTrue(t.chatIsPip)
        assertFalse(t.pipViewShowing.value) // the host follows only its own PiP-only view
        t.chatPip(inPip = false)
        assertEquals(AgentView.NONE, t.view.value)
    }

    @Test
    fun trackerNeverGoesBelowZero() {
        val t = AgentViewTracker()
        t.pipView(showing = false)
        t.pipView(showing = true)
        assertEquals(AgentView.PIP, t.view.value)
    }
}
