package app.tapir.agent.pilot

/**
 * The conversation as `:pilot` talks to it. Texts passed in come from the model and are already in
 * the user's language; anything `:pilot` reports by type ([PauseReason], [ConfirmCause],
 * [HandOverRequest]) is worded by the integrator.
 *
 * The suspending calls wait for the user. `:pilot` may cancel one (the user typed a message
 * instead, or stopped the task); the UI then withdraws the question.
 */
interface TaskUi {
    /** A message from the agent. */
    fun say(text: String)

    /** A task card, started at the task's first screen action. */
    fun startTask(title: String): TaskCard

    /**
     * Asks [question]; [choices] may be empty (free answer). Returns the user's answer. A message
     * the user types meanwhile also answers it (this call is then cancelled).
     */
    suspend fun ask(question: String, choices: List<String>): String

    /**
     * Asks the user to approve one action. [ConfirmReply.APPROVED_FOR_TASK] only where
     * [ConfirmRequest.taskApproval] offers it (otherwise taken as [ConfirmReply.APPROVED]).
     * A typed message meanwhile denies it.
     */
    suspend fun confirm(request: ConfirmRequest): ConfirmReply

    /** The agent is about to use an app whose level is [AppLevel.ASK_EVERY_TIME]. */
    suspend fun askAppAccess(app: AppRef): AppAccess

    /**
     * Gives the screen to the user and returns when they hand it back ([HandBack.DONE]) or decline
     * ([HandBack.DECLINED]). Nothing is captured or sent to the Brain meanwhile.
     */
    suspend fun handOver(request: HandOverRequest): HandBack

    /** The task stopped for [reason] and can be continued ([Pilot.continueTask]) or stopped. */
    fun paused(reason: PauseReason)

    /** Running token count of the current task. */
    fun showUsage(usage: TokenUsage)

    /** A new request was not started for [reason] (e.g. a spending limit); nothing runs or waits. */
    fun refused(reason: PauseReason) {}

    /**
     * The user agreed to close [app] on the phone's screen to open it on the agent screen, and
     * that did not work: the user should close it there themselves (Recents) and try again.
     */
    fun couldNotCloseOnPhoneScreen(app: AppRef) {}

    /**
     * The agent can no longer see the screen because of [block]. Said once per block: not again
     * while the same block stays, again after the screen was seen or for another block.
     */
    fun screenBlocked(block: ScreenBlock) {}
}

/** One task card. Lines are in the user's language. */
interface TaskCard {
    /** Marks the current step done and starts [text] as the new current step. */
    fun step(text: String)

    /** Ends the card. [success] false: stopped, failed or abandoned. */
    fun finish(success: Boolean)
}

/**
 * An action held for the user's approval.
 *
 * @param description what the action does (the model's intent, in the user's language).
 * @param reason why it is risky according to the model; may be empty.
 * @param screenshot the screen the action was chosen on; null if none was captured.
 * @param focus where the action lands, for a crop of [screenshot]; null for actions without a
 *   place (typing). The UI crops; `:pilot` never decodes images.
 */
data class ConfirmRequest(
    val description: String,
    val reason: String,
    val causes: Set<ConfirmCause>,
    val app: AppRef?,
    val screenshot: Screenshot?,
    val focus: Region?,
    /** [ConfirmCause.CLOSE_ON_PHONE_SCREEN] only: [app] is what the phone's screen shows right now (null: not known). */
    val visibleOnPhone: Boolean? = null,
    /** "Approve for this task" is offered: such steps in [app] then run without asking until the task ends ([TaskApproval]). */
    val taskApproval: Boolean = false,
)

/** The user's answer to a [ConfirmRequest]. */
enum class ConfirmReply {
    APPROVED,

    /** Approved, and the rest of the task's coverable steps in the same app too ([TaskApproval]). */
    APPROVED_FOR_TASK,
    NOT_APPROVED,
}

enum class ConfirmCause {
    /** The model flagged the action as risky. */
    MODEL_FLAGGED,

    /** The action's wording matches a risky-action keyword (payment, send, delete, ...). */
    RISKY_WORDING,

    /** The app's level is [AppLevel.EXTRA_CONFIRM]. */
    APP_EXTRA_CONFIRM,

    /**
     * Not an action of the model's: [ConfirmRequest.app] is open on the phone's own screen, so it
     * cannot be opened on the agent screen unless it is closed there first (asked every time).
     * [ConfirmRequest.description] and [ConfirmRequest.reason] are empty; the UI words it.
     */
    CLOSE_ON_PHONE_SCREEN,
}

/**
 * A rectangle in fractions of the screen (0..1), with the exact [targetX]/[targetY] of a tap
 * (or a swipe's start) inside it.
 */
data class Region(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val targetX: Float,
    val targetY: Float,
)

/** The user's answer for an [AppLevel.ASK_EVERY_TIME] app. */
enum class AppAccess {
    /** Allowed for this task. */
    ONCE,

    /**
     * Allowed for the rest of the current conversation (its later tasks too), in memory only:
     * gone when another or a new conversation is opened, or the app's process ends. Not an app
     * level: the app stays "ask every time" in the settings.
     */
    CONVERSATION,

    /** Allowed from now on ([AppLevel.ALLOWED] is stored). */
    ALWAYS,

    /** Not in this task. */
    NO,
}

sealed interface HandOverRequest {
    /**
     * The model asks the user to do something on the screen ([message] is in the user's language).
     * [blockedBy]: the screen was blocked when the model asked (the likely reason), else null.
     */
    data class Requested(val message: String, val blockedBy: ScreenBlock? = null) : HandOverRequest

    /** The agent may not act in [app]; the user can do it themselves. */
    data class ForbiddenApp(val app: AppRef) : HandOverRequest

    /**
     * Tapir's own hand-over: two steps in a row were refused as a sign-in, password or code step,
     * so the user does that part (the UI words it).
     */
    data object SecretStep : HandOverRequest
}

enum class HandBack { DONE, DECLINED }
