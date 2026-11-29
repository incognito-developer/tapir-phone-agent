package app.tapir.agent.ui.floating

import app.tapir.agent.ui.chat.ChatItem

/**
 * What the open panel shows below its messages: everything that waits for the user's answer,
 * wherever it is in the conversation (a later message must not hide a pending choice). Pure
 * (unit-tested).
 */
internal data class PanelPending(
    /** Every unanswered set of buttons, oldest first (a pause with a suggestion has two). */
    val choices: List<ChatItem.Choices>,
    /** The newest held action without an answer. */
    val confirm: ChatItem.Confirm?,
    /** The newest hand-over that waits. */
    val handOver: ChatItem.HandOver?,
) {
    val isEmpty: Boolean get() = choices.isEmpty() && confirm == null && handOver == null

    companion object {
        /** At most this many rows of buttons; the newest ones. */
        const val MAX_CHOICE_ROWS = 3

        /** Answered choices leave the conversation, so every Choices item still in it is pending. */
        fun of(items: List<ChatItem>): PanelPending = PanelPending(
            choices = items.filterIsInstance<ChatItem.Choices>().filter { it.choices.isNotEmpty() }.takeLast(MAX_CHOICE_ROWS),
            confirm = items.lastOrNull { it is ChatItem.Confirm && it.answer == null } as ChatItem.Confirm?,
            handOver = items.lastOrNull { it is ChatItem.HandOver && it.waiting } as ChatItem.HandOver?,
        )
    }
}

/**
 * The open panel's messages, drawn as in Tapir's chat screen: what the user and Tapir said, the
 * agent's thoughts, task cards, and held actions and hand-overs once dealt with (folded lines).
 * Not what still waits for an answer (that is [PanelPending], below the messages), nor buttons or
 * progress notes (the status line says what is going on). The newest [max], oldest first. Pure.
 */
internal fun panelMessages(items: List<ChatItem>, max: Int = PANEL_MESSAGES): List<ChatItem> =
    items.filter(::shownInPanel).takeLast(max)

private fun shownInPanel(item: ChatItem): Boolean = when (item) {
    is ChatItem.User, is ChatItem.Agent, is ChatItem.Thought, is ChatItem.Task -> true
    is ChatItem.Confirm -> item.answer != null
    is ChatItem.HandOver -> !item.waiting
    is ChatItem.Progress, is ChatItem.Choices -> false
}

/**
 * The compact answer view's messages: those from the item [from] on (the question said, or the
 * confirmation, shown once answered), so the answer shows too; nothing when [from] is not (or no
 * longer) in the conversation. Pure.
 */
internal fun compactMessages(items: List<ChatItem>, from: String?): List<ChatItem> {
    val at = from?.let { id -> items.indexOfFirst { it.id == id } } ?: -1
    return if (at < 0) emptyList() else panelMessages(items.subList(at, items.size))
}

/** How many items the panel keeps to scroll through. */
internal const val PANEL_MESSAGES = 20

/**
 * The panel's message area follows the newest message only while the user has not scrolled up:
 * true when the scroll position [value] is within [slack] px of the end [max]. Pure.
 */
internal fun followsNewest(value: Int, max: Int, slack: Int): Boolean = value >= max - slack

/** The message area's tallest share of the screen height; less in landscape, where it is short. */
internal fun messageAreaShare(landscape: Boolean): Float = if (landscape) 0.3f else 0.45f
