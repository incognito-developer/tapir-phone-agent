package app.tapir.agent.chat

import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.CoreState
import app.tapir.agent.core.PauseCause
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.WaitReason
import app.tapir.agent.ui.chat.ChatItem

/**
 * The bar fixed above the chat's input while a task is paused and only needs the user's go-ahead:
 * why it paused, then Continue and End task. Pure (unit-tested).
 *
 * Shown for [ResumeOffer]'s continue cases: a paused task's continue choice, or any pause of a
 * direct-control session while a task is in progress. Never while a confirmation, a question
 * (with or without suggested answers), an app-access request or a hand-over waits: those are
 * answered where they are. While it shows, the pause's own Continue / Stop buttons, the give-back
 * button and the plain stop button are left out of the conversation ([hides]); the input stays.
 */
internal data class PauseBar(val reason: Reason, val offer: ResumeOffer) {
    sealed interface Reason {
        /** The task's own pause: the words Tapir said when it paused. */
        data class Said(val text: String) : Reason

        /** Direct control's session is paused for [cause]. */
        data class Direct(val cause: PauseCause) : Reason
    }

    /** An item the conversation leaves out while the bar shows. */
    fun hides(item: ChatItem): Boolean =
        item.id == ChatSession.STOP_ITEM || item.id == ChatSession.HAND_BACK_ITEM ||
            (offer is ResumeOffer.ContinueTask && item.id == offer.itemId)

    companion object {
        fun of(state: CoreState, pilot: PilotState, items: List<ChatItem>): PauseBar? {
            val directPause = (state as? CoreState.ScreenActive)?.takeIf { it.mode == AgentMode.DIRECT_CONTROL }?.pause
            val inProgress = pilot is PilotState.Working || pilot is PilotState.WaitingForUser || pilot is PilotState.Paused
            if (!inProgress) return null
            // Something to answer where it is.
            if (pilot is PilotState.WaitingForUser && pilot.reason != WaitReason.USER_IN_CONTROL) return null
            if (items.any { it is ChatItem.Confirm && it.answer == null }) return null
            if (items.any { it is ChatItem.HandOver && it.waiting }) return null
            val offer = ResumeOffer.of(directPause != null, items) ?: return null
            return when (offer) {
                is ResumeOffer.HandOverDone -> null
                is ResumeOffer.ContinueTask -> {
                    val at = items.indexOfFirst { it.id == offer.itemId }
                    val said = items.subList(0, at.coerceAtLeast(0)).lastOrNull { it is ChatItem.Agent } as ChatItem.Agent?
                    val reason = said?.text?.let { Reason.Said(it) } ?: directPause?.let { Reason.Direct(it) } ?: return null
                    PauseBar(reason, offer)
                }
                ResumeOffer.HandBack -> PauseBar(Reason.Direct(directPause ?: return null), offer)
            }
        }
    }
}
