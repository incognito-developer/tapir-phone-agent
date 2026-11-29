package app.tapir.agent.chat

import app.tapir.agent.ui.chat.ChatItem

/**
 * The one way on direct control's floating chat to get a stopped task going again (the capsule's
 * continue control: a play button, or "I'm done" in words for a hand-over; the panel's continue
 * button), or none. Pure (unit-tested); [ChatSession.resume]
 * carries it out.
 *
 * Nothing that waits for the user may be left without it: a waiting hand-over, a paused task's
 * continue choice (wherever it is in the conversation) and a paused screen each have one. The
 * first of these that applies wins.
 */
internal sealed interface ResumeOffer {
    /** A hand-over waits: the user is done ([ChatSession.onHandOverDone]). */
    data class HandOverDone(val itemId: String) : ResumeOffer

    /** The task paused and offers to continue: the [ChatSession.SYS_CONTINUE] choice of [itemId]. */
    data class ContinueTask(val itemId: String) : ResumeOffer

    /**
     * Direct control's screen is paused (any cause) and nothing above applies: give it back and
     * let the task go on, as [ChatSession.SYS_HAND_BACK] does.
     */
    data object HandBack : ResumeOffer

    companion object {
        /** [screenPaused]: the direct-control session is paused. [items]: the whole conversation. */
        fun of(screenPaused: Boolean, items: List<ChatItem>): ResumeOffer? {
            items.lastOrNull { it is ChatItem.HandOver && it.waiting }?.let { return HandOverDone(it.id) }
            items.lastOrNull { it is ChatItem.Choices && it.choices.any { c -> c.id == ChatSession.SYS_CONTINUE } }
                ?.let { return ContinueTask(it.id) }
            return if (screenPaused) HandBack else null
        }
    }
}
