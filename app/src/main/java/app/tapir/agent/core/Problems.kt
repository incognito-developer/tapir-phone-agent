package app.tapir.agent.core

/**
 * What an agent action on an [AgentSurface] came to. Both ways of working answer with this, so
 * the agent (and the chat) can explain any outcome in the user's language without knowing which
 * backend ran it. Never carries screen text or typed text.
 */
sealed interface ActionResult<out T> {
    data class Done<T>(val value: T) : ActionResult<T>
    data class NotDone(val problem: ActionProblem) : ActionResult<Nothing>

    val isDone: Boolean get() = this is Done

    fun valueOrNull(): T? = (this as? Done)?.value
    fun problemOrNull(): ActionProblem? = (this as? NotDone)?.problem

    companion object {
        val DONE: ActionResult<Unit> = Done(Unit)
    }
}

inline fun <T, R> ActionResult<T>.map(transform: (T) -> R): ActionResult<R> = when (this) {
    is ActionResult.Done -> ActionResult.Done(transform(value))
    is ActionResult.NotDone -> this
}

/**
 * Why an action was not done. Each case has a sentence in `ProblemTexts` (English and Korean).
 * Refusals by the direct-control module keep their meaning here; nothing in Tapir retries a
 * refusal by other means.
 */
sealed interface ActionProblem {
    // ---- the session ---------------------------------------------------------------------
    /** No agent screen / direct-control session exists. */
    data object NoScreen : ActionProblem

    /** The screen or session ended while the action was being done. */
    data object ScreenGone : ActionProblem

    /** The user is driving (took over the virtual screen). */
    data object UserInControl : ActionProblem

    /** Direct control is paused; only the user continues it. */
    data class Paused(val cause: PauseCause) : ActionProblem

    data object ScreenOff : ActionProblem
    data object Locked : ActionProblem

    /** Tapir's accessibility service is not running. */
    data object ServiceNotRunning : ActionProblem

    /** The border and stop control could not be shown, so nothing is done. */
    data object OverlayNotShown : ActionProblem

    /** A direct-control session was already open elsewhere in the process (should not happen). */
    data object SessionConflict : ActionProblem

    /** The user is typing in Tapir's floating chat; touches and app switches wait for them. */
    data object WaitingForYourTyping : ActionProblem

    // ---- what is on screen ---------------------------------------------------------------
    /**
     * A protected app or system screen is showing; nothing is read or done. [packageName]: the
     * app whose window it is, when known (direct control). [coverable]: only a small passive
     * window of it, which the "work around small windows" option would cover; the option is off.
     */
    data class ProtectedScreen(val area: ProtectedArea, val packageName: String? = null, val coverable: Boolean = false) : ActionProblem

    /** An app whose identity cannot be determined is on screen (fails closed). */
    data object UnknownScreen : ActionProblem

    /** The app to open is protected. */
    data class ProtectedApp(val area: ProtectedArea) : ActionProblem

    /** The touch would land on a protected area (e.g. the status bar). */
    data class ProtectedTarget(val area: ProtectedArea) : ActionProblem

    /** Nothing is on screen at that point. */
    data object NothingThere : ActionProblem

    /** The point or gesture is outside the screen. */
    data object OffScreen : ActionProblem

    // ---- elements and text ---------------------------------------------------------------
    /** The screen changed since it was read; read it again. */
    data object ScreenChanged : ActionProblem
    data object NoSuchElement : ActionProblem
    /** The element is no longer where the reading saw it. */
    data object ElementChanged : ActionProblem
    data object NoFocusedField : ActionProblem
    data object NotEditable : ActionProblem
    data object FieldRejectedText : ActionProblem
    data object PasswordInsertUnsupported : ActionProblem
    data object ActionUnsupported : ActionProblem
    /** The virtual screen's low-level key path cannot type these characters (e.g. Hangul). */
    data object TextNotTypeable : ActionProblem

    /** Virtual screen: something else (uiautomator, a test) holds the screen reader. Try again later. */
    data object ScreenReadingBusy : ActionProblem

    /** Virtual screen: the screen reader could not connect, or reports no windows for the screen. */
    data object ScreenReadingUnavailable : ActionProblem

    // ---- apps ----------------------------------------------------------------------------
    /** Tapir never opens itself. */
    data object OwnApp : ActionProblem
    /** Not installed, or no launcher activity. */
    data object NotLaunchable : ActionProblem
    /**
     * Android refused (virtual screen: the app is open on the phone's main screen in a launch mode
     * that would pull that task over). [visibleOnMain]: whether it is what the main screen shows
     * right now; null if not known.
     */
    data class LaunchRefused(val visibleOnMain: Boolean? = null) : ActionProblem
    data object LaunchFailed : ActionProblem

    // ---- other ---------------------------------------------------------------------------
    /** FLAG_SECURE content: expected, never worked around. */
    data object SecureContent : ActionProblem
    data object CaptureFailed : ActionProblem
    /** The system did not accept the touch. */
    data object GestureRejected : ActionProblem
    data object ActionFailed : ActionProblem
    data object InvalidRequest : ActionProblem
    /** This way of working cannot do that (yet). */
    data object NotAvailable : ActionProblem
    data object Failed : ActionProblem
}

/**
 * The agent should read the screen again and retry with the new reading: the reading is no
 * longer current, or the element moved. The same for both ways of working.
 */
val ActionProblem.readAgain: Boolean
    get() = this == ActionProblem.ScreenChanged || this == ActionProblem.ElementChanged

/** Why direct control paused. */
enum class PauseCause {
    /** The user touched the screen outside Tapir's chat. */
    YOUR_TOUCH,
    /** Another app injected input. */
    OTHER_INPUT,
    /** Tapir's own touch was interrupted (usually by the user's). */
    INTERRUPTED,
    SCREEN_OFF,
    LOCKED,
    SERVICE_INTERRUPTED,
    /** Tapir paused on the user's request. */
    REQUESTED,

    /**
     * Tapir's own screen came to the front during the task (any way: its button, the
     * notification, Recents, the launcher). Held by the core, not the module ([TapirCore]).
     */
    TAPIR_OPENED,
}

/** The kind of protected app or screen, for explanations (never the package name). */
enum class ProtectedArea {
    PERMISSIONS,
    INSTALLER,
    APP_STORE,
    SETTINGS,
    ACCESSIBILITY,
    SECURITY,
    DEVICE_ADMIN,
    ACCOUNTS,
    SYSTEM_UI,
    SYSTEM_DIALOG,
    TAPIR,
    SENSITIVE,
    EXCLUDED,
}
