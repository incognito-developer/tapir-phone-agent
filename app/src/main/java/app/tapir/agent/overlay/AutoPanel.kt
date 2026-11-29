package app.tapir.agent.overlay

import app.tapir.agent.direct.OverlayMode
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.WaitReason
import app.tapir.agent.ui.chat.ChatItem
import app.tapir.agent.ui.floating.PanelPending

/**
 * Opens direct control's panel by itself when the agent starts waiting for an answer, and puts
 * it back to the capsule when that wait is over. Decides only (open, close later, close, leave);
 * the caller sets the mode. Pure and single-threaded (unit-tested); one per overlay session.
 *
 * - Opens (from the capsule) for a question, a confirmation or an app-access request
 *   ([Wait.opens]); not for a hand-over (the user has to use the screen, not the chat) and not
 *   for a pause because the user touched the screen (not a wait: they have it).
 * - Opening only changes the mode: the panel stays unfocusable, so no keyboard comes up and the
 *   user is not "typing" (the core would hold the agent back for that).
 * - A panel it opened goes back to the capsule [ANSWER_SHOWN_MILLIS] after the wait ends
 *   (answered, withdrawn, task stopped), so the answer is seen first. Not when the user opened
 *   the panel themself, nor once they did something in it that shows they want it open:
 *   scrolled its messages, sent a message that was not the answer, or are typing.
 * - The user collapsing the panel while a wait is open: not opened again for that wait.
 * - A new wait while the panel is still open from the previous one keeps it open and keeps it
 *   marked as opened by itself.
 * - A panel it opened shows a compact answer view ([compact]): what waits, from [compactFrom] on
 *   (the question, or the confirmation), without the history. The user expanding it to the whole
 *   conversation wants it open: it is not closed by itself then.
 */
internal class AutoPanel {
    /**
     * What waits: [key] tells one wait from the next; [opens]: one the panel opens for;
     * [anchor]: the conversation item it starts at (the question said, the confirmation).
     */
    data class Wait(val key: String, val opens: Boolean, val anchor: String? = null)

    enum class Act { LEAVE, OPEN, CLOSE_LATER, CLOSE }

    /** The panel is open because this opened it, and the user has not taken it over. */
    var openedByItself = false
        private set
    private var kept = false
    private var expanded = false
    private var anchor: String? = null
    private var closing = false

    /** The compact answer view: opened by itself and not expanded by the user. */
    val compact: Boolean get() = openedByItself && !expanded

    /** Where the compact view starts in the conversation; null: nothing before what is pending. */
    val compactFrom: String? get() = anchor.takeIf { compact }
    private var wait: String? = null
    private var dismissed: String? = null

    /**
     * What waits now ([of]), with the panel in [mode]. [shown]: the overlay is on screen (not
     * hidden while Tapir's own screen is in front); a wait that starts meanwhile counts once it is.
     */
    fun onWait(now: Wait?, mode: OverlayMode, shown: Boolean = true): Act {
        if (now == null) {
            val ended = wait != null
            wait = null
            if (ended && openedByItself && !kept && mode == OverlayMode.CHAT) {
                closing = true
                return Act.CLOSE_LATER
            }
            return Act.LEAVE
        }
        if (!shown || now.key == wait) return Act.LEAVE
        wait = now.key
        closing = false
        if (mode == OverlayMode.CAPSULE && now.opens && now.key != dismissed) {
            openedByItself = true
            kept = false
            expanded = false
            anchor = now.anchor
            return Act.OPEN
        }
        // Still open from the previous wait: the compact view moves on to this one.
        if (mode == OverlayMode.CHAT && openedByItself) anchor = now.anchor
        return Act.LEAVE
    }

    /** The panel's mode changed (by the user, the module or this). */
    fun onMode(mode: OverlayMode) {
        if (mode != OverlayMode.CAPSULE) return
        // Collapsed while a wait is open: the user has seen it and decided.
        wait?.let { dismissed = it }
        openedByItself = false
        kept = false
        expanded = false
        anchor = null
        closing = false
    }

    /** The user expanded the compact view to the whole conversation. */
    fun onUserExpanded() {
        expanded = true
        kept = true
    }

    /** [ANSWER_SHOWN_MILLIS] after [Act.CLOSE_LATER]. [typing]: the panel's text field has focus. */
    fun onCloseDue(mode: OverlayMode, typing: Boolean): Act {
        val close = closing && openedByItself && !kept && !typing && wait == null && mode == OverlayMode.CHAT
        closing = false
        if (typing) kept = true
        if (!close) return Act.LEAVE
        openedByItself = false
        return Act.CLOSE
    }

    /** The user scrolled the panel's messages. */
    fun onUserScrolled() {
        kept = true
    }

    /** The user sent a message from the panel; [answer]: it answers the question that waited. */
    fun onUserSent(answer: Boolean) {
        if (!answer) kept = true
    }

    companion object {
        /** How long the answer shows before a panel that opened by itself closes. */
        const val ANSWER_SHOWN_MILLIS = 1_500L

        /**
         * What waits for the user's answer ([awaiting]), or null. The key changes with each new
         * question (what the agent said last and its buttons), confirmation, request or hand-over.
         */
        fun of(items: List<ChatItem>, pilot: PilotState?): Wait? {
            // Every wait for the user's answer, a hand-over included (it opens nothing, below).
            if (awaiting(items, pilot).let { it != Await.ANSWER && it != Await.HAND_OVER }) return null
            val pending = PanelPending.of(floatingItems(items))
            val said = items.lastOrNull { it is ChatItem.Agent }?.id
            val rows = pending.choices.joinToString(",") { it.id }
            val reason = (pilot as? PilotState.WaitingForUser)?.reason
            return when {
                reason == WaitReason.CONFIRMATION || pending.confirm != null -> Wait("c:${pending.confirm?.id}", opens = true, anchor = pending.confirm?.id)
                reason == WaitReason.HAND_OVER || pending.handOver != null -> Wait("h:${pending.handOver?.id}", opens = false)
                reason == WaitReason.QUESTION -> Wait("q:$said:$rows", opens = true, anchor = said)
                reason == WaitReason.APP_ACCESS -> Wait("a:$said:$rows", opens = true, anchor = said)
                // Buttons the chat offers by itself (not the agent's question): shown, not opened for.
                else -> Wait("o:$rows", opens = false)
            }
        }
    }
}
