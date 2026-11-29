package app.tapir.agent.pilot

/** What the pilot is doing, for the UI. */
sealed interface PilotState {
    /** Nothing to do (also after a plain reply or a stopped task). */
    data object Idle : PilotState

    /** [step] counts the task's steps from 1; [intent] is the current action's status line (null while the model thinks). */
    data class Working(val step: Int, val intent: String?) : PilotState

    data class WaitingForUser(val reason: WaitReason) : PilotState

    /** The task is kept and can be continued. */
    data class Paused(val reason: PauseReason) : PilotState

    data class Finished(val summary: String, val success: Boolean) : PilotState
}

enum class WaitReason {
    QUESTION,
    CONFIRMATION,
    APP_ACCESS,
    HAND_OVER,

    /** The user took the screen without being asked; the task continues when they give it back. */
    USER_IN_CONTROL,
}

/** Why a task stopped before it finished. Every reason can be continued. */
sealed interface PauseReason {
    /**
     * The Brain call failed. [detail] is the Brain's own description ([BrainResult.Failed.detail]:
     * for a cloud model the error kind, HTTP status and the provider's redacted message), shown
     * to the user verbatim so the cause can be seen; null when there is none.
     */
    data class BrainFailed(val failure: BrainFailure, val detail: String? = null) : PauseReason
    data object StepLimit : PauseReason
    data object TimeLimit : PauseReason
    data object FailureLimit : PauseReason
    data object TokenBudget : PauseReason

    /**
     * An overall spending limit set outside the task ([Pilot]'s `spendGate`) is reached. Continue
     * works again once the gate allows it (a raised limit, or the day or cycle has rolled over).
     */
    data class SpendingLimit(val limit: SpendLimit) : PauseReason

    /** The same action had no visible effect again and again. */
    data object Repeating : PauseReason

    /**
     * The screen changed shape (turned, or was resized) between the look and the touch, twice in
     * a row: no aimed action could run ([ScreenShape]).
     */
    data object ScreenTurning : PauseReason

    /** The model answered without choosing an action, twice; [text] is what it wrote, if anything. */
    data class NoAction(val text: String) : PauseReason

    /** The model declined to continue; [text] is its explanation, if any. */
    data class Refused(val text: String) : PauseReason

    /** The agent screen went away. */
    data object ScreenGone : PauseReason

    /**
     * A sign-in, password or code step was refused again right after the user had done such a
     * step on Tapir's hand-over, with nothing run in between.
     */
    data object SecretStep : PauseReason

    /** Restored from [TaskStore] after the app was interrupted. */
    data object Interrupted : PauseReason

    /**
     * The task waited for the user and was left behind ([Pilot.pauseWaiting]: the app saw no
     * window of its own for a while); what it waited for was withdrawn unanswered.
     */
    data object LeftWaiting : PauseReason
}

/** Which overall limit stops work: today's or the current monthly cycle's, tokens or money. */
enum class SpendLimit { TODAY_TOKENS, TODAY_MONEY, CYCLE_TOKENS, CYCLE_MONEY }

/** How a task ended, for its record. */
enum class TaskOutcome {
    SUCCESS,
    FAILED,

    /** The user stopped it while it was working or waiting for them. */
    STOPPED,

    /** It was paused and then ended without being continued ([TaskEnd.pauseReason] says why it paused). */
    PAUSED,

    /** An internal error ended it. */
    ERROR,
}

/**
 * One task's measurements when it ends. Of the request only [title]; nothing of the screens or
 * the apps.
 *
 * @param startedAtMillis when the task started ([Clock] time; 0 if unknown).
 * @param workedMillis working time across continues; time waiting for the user does not count.
 * @param steps steps taken.
 * @param title the task card's title (first line of the request, cut to 60 characters); null when
 *   no screen action ran, so there was no card.
 */
data class TaskEnd(
    val startedAtMillis: Long,
    val workedMillis: Long,
    val steps: Int,
    val usage: TokenUsage,
    val outcome: TaskOutcome,
    val pauseReason: PauseReason? = null,
    val title: String? = null,
)
