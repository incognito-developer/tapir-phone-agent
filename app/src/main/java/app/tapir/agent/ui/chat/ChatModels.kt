package app.tapir.agent.ui.chat

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap

/** What the chat screen can show. The app's logic maps its own state onto these. */
@Immutable
sealed interface ChatItem {
    val id: String

    /** Something the user said. */
    data class User(override val id: String, val text: String) : ChatItem

    /**
     * Something Tapir said. Plain text, no bubble. [detail]: an extra muted, selectable line
     * under it (e.g. what the model service said when a task paused), shown verbatim.
     */
    data class Agent(override val id: String, val text: String, val detail: String? = null) : ChatItem

    /** One line saying what the agent is doing on its screen. [active] spins the marker. */
    data class Progress(override val id: String, val text: String, val active: Boolean) : ChatItem

    /**
     * A task the agent is carrying out, told step by step in plain sentences. While [running]
     * the card shows the latest steps and, where there is an agent screen, a live preview of
     * it; when finished it folds to one line the user can open again.
     */
    data class Task(
        override val id: String,
        val title: String,
        val steps: List<TaskStep>,
        val running: Boolean,
        /** A quiet line under a finished task, e.g. what it cost ("12k tokens · about $0.04"). */
        val footnote: String? = null,
    ) : ChatItem

    /** The agent's reasoning for a step: one folded line that opens on tap. */
    data class Thought(override val id: String, val text: String) : ChatItem

    /**
     * The agent is about to do something that needs the user's yes first (pay, send, delete…).
     * [action] says what it wants to do, [reason] why it was held, [target] is the piece of the
     * screen it is about to tap. [answer] is null while it waits; after that the card folds.
     */
    data class Confirm(
        override val id: String,
        val action: String,
        val reason: String? = null,
        val appLabel: String? = null,
        val target: ImageBitmap? = null,
        val answer: ConfirmAnswer? = null,
        /** Button labels when the plain approve / don't would not fit the question; null: those. */
        val approveLabel: String? = null,
        val denyLabel: String? = null,
        /** "Approve for this task" is offered as well ([app.tapir.agent.pilot.ConfirmRequest.taskApproval]). */
        val offerTask: Boolean = false,
    ) : ChatItem

    /**
     * The agent stopped at something only the user may do (logging in, a fingerprint, a
     * protected screen). While [waiting] the card asks the user to take the screen; nothing
     * is captured or sent meanwhile. [reason]: why, in a few words, for direct control's live
     * log while it waits ([app.tapir.agent.chat.ChatTexts.handOverReason]); null: none to say.
     */
    data class HandOver(
        override val id: String,
        val title: String,
        val body: String,
        val waiting: Boolean,
        val reason: String? = null,
    ) : ChatItem

    /** Buttons that appear only when the user has to decide something. */
    /** [note]: a small line shown under the buttons while they wait (e.g. that only they answer). */
    data class Choices(override val id: String, val choices: List<Choice>, val note: String? = null) : ChatItem
}

enum class ConfirmAnswer { Approved, ApprovedForTask, Denied }

@Immutable
data class TaskStep(val text: String, val done: Boolean)

@Immutable
data class Choice(val id: String, val label: String, val primary: Boolean = false)

enum class TapirTab { Chat, History, Notifications, Settings }
