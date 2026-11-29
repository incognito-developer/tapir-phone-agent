package app.tapir.agent.direct.core

// Typed outcomes of every direct-control operation. A refusal is a decision (the module would not
// do it); a failure is something that was attempted and did not work. Neither ever carries screen
// text or entered text; package names are the only identifying data.

sealed interface DirectResult<out T> {
    data class Ok<T>(val value: T) : DirectResult<T>
    data class Refused(val refusal: Refusal) : DirectResult<Nothing>
    data class Failed(val failure: Failure, val detail: String? = null) : DirectResult<Nothing>

    val isOk: Boolean get() = this is Ok

    fun getOrNull(): T? = (this as? Ok)?.value
}

enum class PauseReason {
    /** A touch on the real screen that was not ours and not on Tapir's panel. */
    USER_TOUCH,
    /** Input injected by another accessibility service. */
    OTHER_INPUT,
    /** Our dispatched gesture was cancelled by the system (usually because the user touched). */
    GESTURE_INTERRUPTED,
    SCREEN_OFF,
    KEYGUARD,
    SERVICE_INTERRUPTED,
    /** App code asked for a pause. */
    REQUESTED,
}

enum class StopReason {
    CLOSED_BY_APP,
    /** The user tapped the stop control. */
    STOPPED_BY_USER,
    /** The service was unbound: disabled in Settings, crashed or killed. */
    SERVICE_DISCONNECTED,
    /** The on-screen overlay could not be shown, so the session could not run visibly. */
    OVERLAY_FAILED,
}

/** Why access to a package is refused. See DenyList for the packages in each category. */
enum class DenyCategory {
    PERMISSIONS,
    PACKAGE_INSTALLER,
    APP_STORE,
    SETTINGS,
    ACCESSIBILITY,
    SECURITY,
    DEVICE_ADMIN,
    ACCOUNTS_CREDENTIALS,
    SYSTEM_UI,
    SYSTEM_DIALOG,
    TAPIR_OWN,
    /** Resolved at runtime: the device's handler for a sensitive system intent. */
    SENSITIVE_HANDLER,
    /** Added by the host app. */
    HOST_EXTRA,
}

sealed interface Refusal {
    // ---- session ----
    data object NoSession : Refusal
    data object SessionAlreadyOpen : Refusal
    data object ServiceNotConnected : Refusal
    data object ScreenOff : Refusal
    data object Locked : Refusal
    data class SessionPaused(val reason: PauseReason) : Refusal
    data object OverlayNotShown : Refusal

    // ---- what is on screen ----
    /**
     * A window of a denied package is visible (or, for System UI, active). Nothing is read or done.
     * [coverable]: it is a small passive window ([SmallWindows]) that the host's option would
     * have covered instead; the option is off.
     */
    data class DeniedWindow(val packageName: String, val category: DenyCategory, val coverable: Boolean = false) : Refusal
    /** An app window whose package cannot be determined is visible; refused to fail closed. */
    data object UnknownWindow : Refusal
    /** launchApp of a denied package. */
    data class DeniedPackage(val packageName: String, val category: DenyCategory) : Refusal

    // ---- coordinate gestures ----
    /** The finger would land on a window of a denied package (e.g. the status bar). */
    data class TargetDenied(val packageName: String, val category: DenyCategory) : Refusal
    data object NoWindowAtPoint : Refusal
    /**
     * The user is typing in Tapir's panel. Coordinate gestures, back and app launches would take
     * window focus (and the keyboard) away from them, so they wait; node actions still work.
     */
    data object PanelHasInputFocus : Refusal
    data object OutOfBounds : Refusal

    // ---- elements and text ----
    /** The snapshot is not the latest one, or something was done or paused since it was taken. */
    data object StaleSnapshot : Refusal
    data class NoSuchElement(val number: Int) : Refusal
    /** The element is no longer where the snapshot saw it. */
    data object ElementChanged : Refusal
    data object NoFocusedField : Refusal
    data object NotEditable : Refusal
    /** The field does not support (or ignored) the accessibility set-text action. */
    data object FieldRejectedText : Refusal
    /**
     * The field is marked as a password: it is never typed into (empty or not, insert or
     * replace) nor edited. Passwords are the user's; its content is masked anyway.
     */
    data object PasswordInsertUnsupported : Refusal
    /** The element offers neither a node action nor a usable coordinate fallback. */
    data object ActionUnsupported : Refusal
}

enum class Failure {
    INVALID_ARGUMENT,
    GESTURE_REJECTED,
    NODE_ACTION_FAILED,
    GLOBAL_ACTION_FAILED,
    APP_NOT_FOUND,
    LAUNCH_FAILED,
    CAPTURE_FAILED,
    /** A window with FLAG_SECURE is on screen. Expected; the module does not work around it. */
    CAPTURE_SECURE_CONTENT,
    OVERLAY_FAILED,
    INTERNAL,
}
