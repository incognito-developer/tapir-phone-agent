package app.tapir.agent.overlay

import app.tapir.agent.chat.ChatSession
import app.tapir.agent.chat.ResumeOffer
import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.BlockReason
import app.tapir.agent.core.CoreState
import app.tapir.agent.core.PauseCause
import app.tapir.agent.direct.OverlayMode
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.WaitReason
import app.tapir.agent.ui.agentscreen.AgentScreenState
import app.tapir.agent.ui.agentscreen.BorderSignal
import app.tapir.agent.ui.chat.ChatItem
import app.tapir.agent.ui.floating.FloatingChatSize
import app.tapir.agent.ui.floating.PanelPending

/** The module's overlay size as the design's floating chat size; null while the panel is hidden. */
internal fun OverlayMode.toChatSize(): FloatingChatSize? = when (this) {
    OverlayMode.CAPSULE -> FloatingChatSize.Capsule
    OverlayMode.CHAT -> FloatingChatSize.Panel
    OverlayMode.HIDDEN -> null
}

internal fun FloatingChatSize.toOverlayMode(): OverlayMode = when (this) {
    FloatingChatSize.Capsule -> OverlayMode.CAPSULE
    FloatingChatSize.Panel -> OverlayMode.CHAT
}

/**
 * What direct control's border and capsule signal, from the core state, the conversation and the
 * pilot's state. Movement means the agent is working; colour appears only when the user is needed.
 *
 * - [BorderSignal.BLOCKED]: the agent cannot see the screen ([CoreState.ScreenActive.blocked]),
 *   unless the session is paused for a cause of its own the user should see (their touch, the
 *   lock screen): the same rule as [floatingStatus], so colour and status line agree.
 * - [BorderSignal.NEEDS_USER]: the session is paused (any cause), something waits for the user
 *   ([waitingForUser], which also covers a question without suggested answers), the pilot waits
 *   for the user in any other way (they took the screen) or the task is paused.
 * - [BorderSignal.RUNNING]: a task is in progress: the agent acts, the pilot works (also while
 *   it waits for the model), or the conversation's task is running.
 * - [BorderSignal.NONE]: no direct session, or one with no task.
 */
internal fun directSignal(state: CoreState, items: List<ChatItem>, pilot: PilotState? = null): BorderSignal {
    val active = (state as? CoreState.ScreenActive)?.takeIf { it.mode == AgentMode.DIRECT_CONTROL } ?: return BorderSignal.NONE
    if (active.blocked != null && (active.pause == null || active.pause == PauseCause.REQUESTED)) return BorderSignal.BLOCKED
    if (active.pause != null || waitingForUser(items, pilot) || pilot is PilotState.WaitingForUser || pilot is PilotState.Paused) {
        return BorderSignal.NEEDS_USER
    }
    if (active.agentBusy || pilot is PilotState.Working || items.any { it is ChatItem.Task && it.running }) return BorderSignal.RUNNING
    return BorderSignal.NONE
}

/** The floating chat's colours follow the signal: the agent screen state whose tone is the signal's. */
internal fun BorderSignal.chatScreenState(): AgentScreenState = when (this) {
    BorderSignal.RUNNING -> AgentScreenState.AgentActing
    // Amber (see AgentScreenState.tone); BLOCKED is drawn in red by FloatingChatState.blocked.
    BorderSignal.NEEDS_USER, BorderSignal.BLOCKED -> AgentScreenState.UserControl
    BorderSignal.NONE -> AgentScreenState.Idle
}

/** The floating chat's one status line, before it is put into words. */
internal sealed interface FloatingStatus {
    /** What the agent is doing right now (its own words). */
    data class Action(val text: String) : FloatingStatus
    data class Paused(val cause: PauseCause) : FloatingStatus
    /** The agent cannot see the screen ([CoreState.ScreenActive.blocked]); its own look, not "paused". */
    data class Blocked(val reason: BlockReason) : FloatingStatus
    /** The agent waits for the user's answer ([Await.ANSWER]); not the last step, which is over. */
    data object Waiting : FloatingStatus
    /** The screen is handed over ([Await.HAND_OVER]): the user acts, nothing is to be answered. */
    data object HandOver : FloatingStatus
    /** The task is paused and offers to continue. */
    data object TaskPaused : FloatingStatus
    /** The newest step of the latest task (running or just finished). */
    data class Step(val text: String) : FloatingStatus
    data object Idle : FloatingStatus
}

/**
 * What the agent does wins; then a block, unless the pause has its own cause the user should see
 * (their touch, the lock screen): a hand-over (a requested pause) because of a block reads as the
 * block, not as "paused". Then a hand-over: its own pause (a requested one) reads as the
 * hand-over, a pause of another cause (the lock screen) as that pause. Then a wait for the user's
 * answer and a paused task: never the last step as if it were still going on.
 */
internal fun floatingStatus(state: CoreState, items: List<ChatItem>, pilot: PilotState? = null): FloatingStatus {
    val active = (state as? CoreState.ScreenActive)?.takeIf { it.mode == AgentMode.DIRECT_CONTROL }
    active?.agentAction?.let { return FloatingStatus.Action(it) }
    active?.blocked?.takeIf { active.pause == null || active.pause == PauseCause.REQUESTED }?.let { return FloatingStatus.Blocked(it) }
    val await = awaiting(items, pilot)
    if (await == Await.HAND_OVER && (active?.pause == null || active.pause == PauseCause.REQUESTED)) return FloatingStatus.HandOver
    active?.pause?.let { return FloatingStatus.Paused(it) }
    when (await) {
        Await.ANSWER -> return FloatingStatus.Waiting
        Await.HAND_OVER -> return FloatingStatus.HandOver
        Await.GO_AHEAD -> return FloatingStatus.TaskPaused
        Await.NONE -> if (pilot is PilotState.Paused) return FloatingStatus.TaskPaused
    }
    val task = items.lastOrNull { it is ChatItem.Task } as? ChatItem.Task
    task?.steps?.lastOrNull()?.let { return FloatingStatus.Step(it.text) }
    return FloatingStatus.Idle
}

/** The direct-control session is paused, for any cause (the capsule then offers to continue). */
internal fun directPaused(state: CoreState): Boolean =
    (state as? CoreState.ScreenActive)?.takeIf { it.mode == AgentMode.DIRECT_CONTROL }?.pause != null

/**
 * The conversation as the floating chat shows it: without the plain stop button (the module's
 * stop control is the one stop there) and the give-back button (the continue control stands in
 * for it, see [app.tapir.agent.chat.ResumeOffer]).
 */
internal fun floatingItems(items: List<ChatItem>): List<ChatItem> =
    items.filterNot { it.id == ChatSession.STOP_ITEM || it.id == ChatSession.HAND_BACK_ITEM }

/** What the agent waits for from the user, as direct control's overlay shows it ([awaiting]). */
internal enum class Await {
    NONE,

    /** Only a paused task's go-ahead: its continue choice. */
    GO_AHEAD,

    /** An answer: a question (with or without suggested answers), a confirmation or an app-access request. */
    ANSWER,

    /**
     * A hand-over: nothing to answer; the user does something on the screen, then says they are
     * done. Waits for the user as much as [ANSWER] does (the border, [waitingForUser]).
     */
    HAND_OVER,
}

/** The pilot's waits that need the user's answer; [WaitReason.USER_IN_CONTROL] is not one (the user took the screen). */
private val ANSWER_WAITS = setOf(WaitReason.QUESTION, WaitReason.CONFIRMATION, WaitReason.APP_ACCESS)

/**
 * The one definition of "waits for the user" on direct control's overlay: the pilot waits for an
 * answer ([ANSWER_WAITS]: this covers a question without suggested answers, which leaves nothing
 * to tap), or the open panel offers something to answer ([PanelPending] over [floatingItems]),
 * wherever it is in the conversation; a hand-over (the pilot's, or a waiting card) is
 * [Await.HAND_OVER]. A paused task's continue choice alone is [Await.GO_AHEAD].
 * Answered choices leave the conversation and a paused task's choices leave it once the task goes
 * on or ends ([app.tapir.agent.chat.ChatSession]); an answered confirmation or a finished
 * hand-over never counts. The border, the capsule and the live log all follow this.
 */
internal fun awaiting(items: List<ChatItem>, pilot: PilotState? = null): Await {
    if (pilot is PilotState.WaitingForUser && pilot.reason == WaitReason.HAND_OVER) return Await.HAND_OVER
    if (pilot is PilotState.WaitingForUser && pilot.reason in ANSWER_WAITS) return Await.ANSWER
    val pending = PanelPending.of(floatingItems(items))
    if (pending.confirm != null) return Await.ANSWER
    if (pending.handOver != null) return Await.HAND_OVER
    if (pending.choices.any { row -> row.choices.none { it.id == ChatSession.SYS_CONTINUE } }) return Await.ANSWER
    return if (pending.choices.isNotEmpty()) Await.GO_AHEAD else Await.NONE
}

internal fun waitingForUser(items: List<ChatItem>, pilot: PilotState? = null): Boolean = awaiting(items, pilot) != Await.NONE

/** The pilot asks a question (with or without suggested answers): the live log keeps it in view ([LiveLog]). */
internal fun asksQuestion(pilot: PilotState?): Boolean =
    pilot is PilotState.WaitingForUser && pilot.reason == WaitReason.QUESTION

/** What the live log's waiting line says ([waitingLine]). */
internal enum class WaitingLine {
    /** Something to answer in the chat: "Needs your answer. Open the chat." */
    OPEN_CHAT,

    /** A hand-over: the user's turn on the screen, then the done button. */
    HAND_OVER,
}

/**
 * The live log's waiting line for [await], or none. [statusShown]: the log says the stopped
 * capsule's status ([logShowsStatus]); a paused task's go-ahead is then the capsule's own continue
 * control, which the status says, not "open the chat". Pure (unit-tested).
 */
internal fun waitingLine(await: Await, statusShown: Boolean): WaitingLine? = when (await) {
    Await.ANSWER -> WaitingLine.OPEN_CHAT
    Await.HAND_OVER -> WaitingLine.HAND_OVER
    Await.GO_AHEAD -> if (statusShown) null else WaitingLine.OPEN_CHAT
    Await.NONE -> null
}

/**
 * Whether the live log says the capsule's status: while the capsule shows buttons only (it offers
 * to continue, [offer]), except for a hand-over, whose reason and waiting lines say it all (the
 * log keeps to three entries). Pure (unit-tested).
 */
internal fun logShowsStatus(offer: ResumeOffer?): Boolean = offer != null && offer !is ResumeOffer.HandOverDone
