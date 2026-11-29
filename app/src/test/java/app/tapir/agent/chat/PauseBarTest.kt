package app.tapir.agent.chat

import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.CoreState
import app.tapir.agent.core.Driver
import app.tapir.agent.core.PauseCause
import app.tapir.agent.pilot.PauseReason
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.WaitReason
import app.tapir.agent.ui.chat.ChatItem
import app.tapir.agent.ui.chat.Choice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PauseBarTest {
    private fun direct(pause: PauseCause?) =
        CoreState.ScreenActive(AgentMode.DIRECT_CONTROL, 41, null, if (pause != null) Driver.USER else Driver.AGENT, null, pause)

    private val pauseChoices = ChatItem.Choices(
        "c9",
        listOf(Choice(ChatSession.SYS_CONTINUE, "Continue", primary = true), Choice(ChatSession.SYS_STOP, "Stop task")),
    )
    private val holding = PilotState.WaitingForUser(WaitReason.USER_IN_CONTROL)

    @Test
    fun aPausedTaskShowsWhatTapirSaidAndHidesItsButtons() {
        val items = listOf(ChatItem.User("u", "go"), ChatItem.Agent("a", "Several steps didn't work."), pauseChoices)
        val bar = PauseBar.of(direct(null), PilotState.Paused(PauseReason.FailureLimit), items)!!
        assertEquals(PauseBar.Reason.Said("Several steps didn't work."), bar.reason)
        assertEquals(ResumeOffer.ContinueTask("c9"), bar.offer)
        assertTrue(bar.hides(pauseChoices))
        assertFalse(bar.hides(items[1]))
    }

    @Test
    fun aDirectPauseShowsItsCause() {
        val handBack = ChatItem.Choices(ChatSession.HAND_BACK_ITEM, listOf(Choice(ChatSession.SYS_HAND_BACK, "Give back")))
        val stop = ChatItem.Choices(ChatSession.STOP_ITEM, listOf(Choice(ChatSession.SYS_STOP, "Stop task")))
        val bar = PauseBar.of(direct(PauseCause.TAPIR_OPENED), holding, listOf(ChatItem.User("u", "go"), handBack, stop))!!
        assertEquals(PauseBar.Reason.Direct(PauseCause.TAPIR_OPENED), bar.reason)
        assertEquals(ResumeOffer.HandBack, bar.offer)
        assertTrue(bar.hides(handBack) && bar.hides(stop))
    }

    @Test
    fun notWhileSomethingWaitsToBeAnswered() {
        val paused = direct(PauseCause.TAPIR_OPENED)
        assertNull(PauseBar.of(paused, PilotState.WaitingForUser(WaitReason.QUESTION), emptyList()))
        assertNull(PauseBar.of(paused, PilotState.WaitingForUser(WaitReason.CONFIRMATION), listOf(ChatItem.Confirm("k", "Pay"))))
        assertNull(PauseBar.of(paused, PilotState.WaitingForUser(WaitReason.HAND_OVER), listOf(ChatItem.HandOver("h", "Log in", "", waiting = true))))
        assertNull(PauseBar.of(paused, PilotState.WaitingForUser(WaitReason.APP_ACCESS), emptyList()))
    }

    @Test
    fun notWithoutATaskNorWhenNothingIsPaused() {
        assertNull(PauseBar.of(direct(PauseCause.TAPIR_OPENED), PilotState.Idle, emptyList()))
        assertNull(PauseBar.of(direct(null), PilotState.Working(3, null), emptyList()))
        assertNull(PauseBar.of(CoreState.NoScreen(AgentMode.DIRECT_CONTROL, app.tapir.agent.core.BackendStatus.Ready), PilotState.Working(3, null), emptyList()))
    }
}
