package app.tapir.agent.chat

import app.tapir.agent.ui.chat.ChatItem
import app.tapir.agent.ui.chat.Choice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which continue control direct control's floating chat offers in which state. */
class ResumeOfferTest {
    private val stop = ChatItem.Choices(ChatSession.STOP_ITEM, listOf(Choice(ChatSession.SYS_STOP, "Stop")))
    private val giveBack = ChatItem.Choices(ChatSession.HAND_BACK_ITEM, listOf(Choice(ChatSession.SYS_HAND_BACK, "Give back", primary = true)))
    private val pauseChoices = ChatItem.Choices(
        "c4",
        listOf(Choice(ChatSession.SYS_CONTINUE, "Continue", primary = true), Choice(ChatSession.SYS_STOP, "Stop")),
    )
    private val said = ChatItem.Agent("a5", "Paused: too many steps.")

    @Test
    fun nothingIsOfferedWhileTheTaskRunsOrNothingRuns() {
        assertNull(ResumeOffer.of(screenPaused = false, items = emptyList()))
        assertNull(ResumeOffer.of(screenPaused = false, items = listOf(said, stop)))
        // A question is answered with its own buttons, not "continue".
        val question = ChatItem.Choices("q1", listOf(Choice("ask:0", "Yes", primary = true), Choice("ask:1", "No")))
        assertNull(ResumeOffer.of(screenPaused = false, items = listOf(question)))
    }

    @Test
    fun aPausedScreenAlwaysOffersToGoOnWhateverThePilotDoes() {
        // The user's touch paused the session while the pilot was still working: no give-back item yet.
        assertEquals(ResumeOffer.HandBack, ResumeOffer.of(screenPaused = true, items = listOf(said, stop)))
        // The pilot waits for the screen: the give-back item and the stop item, in either order.
        assertEquals(ResumeOffer.HandBack, ResumeOffer.of(screenPaused = true, items = listOf(said, giveBack, stop)))
        assertEquals(ResumeOffer.HandBack, ResumeOffer.of(screenPaused = true, items = listOf(said, stop, giveBack)))
        // No task at all (it finished, the session idles).
        assertEquals(ResumeOffer.HandBack, ResumeOffer.of(screenPaused = true, items = emptyList()))
    }

    @Test
    fun aPausedTaskOffersItsContinueChoiceWhereverItIs() {
        assertEquals(ResumeOffer.ContinueTask("c4"), ResumeOffer.of(screenPaused = false, items = listOf(said, pauseChoices)))
        // Not the last item any more: something was said after it.
        val later = listOf(said, pauseChoices, ChatItem.Agent("a6", "Also: the key looks wrong."))
        assertEquals(ResumeOffer.ContinueTask("c4"), ResumeOffer.of(screenPaused = false, items = later))
        // With the screen paused too: continuing the task also resumes the screen (onUserRequest).
        assertEquals(ResumeOffer.ContinueTask("c4"), ResumeOffer.of(screenPaused = true, items = later))
        // A mode suggestion before it does not hide it.
        val suggestion = ChatItem.Choices("c3", listOf(Choice(ChatSession.SYS_MODE + "DIRECT_CONTROL", "Use it", primary = true), Choice(ChatSession.SYS_DECLINE, "Not now")))
        assertEquals(ResumeOffer.ContinueTask("c4"), ResumeOffer.of(screenPaused = false, items = listOf(suggestion, pauseChoices)))
    }

    @Test
    fun aWaitingHandOverIsFinishedFirst() {
        val waiting = ChatItem.HandOver("h2", "Your turn", "Log in", waiting = true)
        assertEquals(ResumeOffer.HandOverDone("h2"), ResumeOffer.of(screenPaused = true, items = listOf(waiting, stop)))
        assertEquals(ResumeOffer.HandOverDone("h2"), ResumeOffer.of(screenPaused = false, items = listOf(waiting)))
        // Done already: the paused screen is what is left.
        assertEquals(ResumeOffer.HandBack, ResumeOffer.of(screenPaused = true, items = listOf(waiting.copy(waiting = false))))
    }
}
