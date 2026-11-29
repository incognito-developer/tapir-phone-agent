package app.tapir.agent.core

import app.tapir.agent.adb.PairingProblem

/**
 * The two ways Tapir works. Chosen by the user only ([ModeSetting]); Tapir never switches by
 * itself, because direct control takes over the real screen.
 */
enum class AgentMode {
    /** A background display driven by the shell-privileged hand (modules adb + hand). */
    VIRTUAL_SCREEN,

    /** The real screen, through Tapir's accessibility service (module direct). */
    DIRECT_CONTROL;

    val other: AgentMode get() = if (this == VIRTUAL_SCREEN) DIRECT_CONTROL else VIRTUAL_SCREEN
}

/**
 * Something the user has to do before a way of working can run, in the order it is asked for.
 *
 * Virtual screen: [NotificationPermission] -> [WirelessDebuggingOff] -> [NotPaired] / [Pairing]
 * -> [Connect]. Direct control: [AccessibilityDisclosure] -> [NotificationPermission] ->
 * [AccessibilityOff] / [AccessibilityNotRunning].
 */
sealed interface SetupNeed {
    /** Notifications are blocked (pairing code field; the ongoing notification of both modes). */
    data object NotificationPermission : SetupNeed

    /** [developerOptionsOn] is false when Developer options are hidden, null if unreadable. */
    data class WirelessDebuggingOff(val developerOptionsOn: Boolean?) : SetupNeed

    /** This app's key is not (or no longer) trusted. [problem]: why the last pairing run ended. */
    data class NotPaired(val reason: NotPairedReason, val problem: PairingProblem? = null) : SetupNeed

    /** The pairing service is running; [problem] says why the previous attempt failed, if it did. */
    data class Pairing(val step: PairingStep, val problem: PairingProblem? = null) : SetupNeed {
        val lastAttemptFailed: Boolean get() = problem != null
    }

    /** Paired, but the hand is not running: Connect starts it. */
    data object Connect : SetupNeed

    /**
     * Direct control: the user has not agreed to the accessibility disclosure yet (what the
     * service is used for and where its data goes). No direct session starts before that, even
     * with the service already on.
     */
    data object AccessibilityDisclosure : SetupNeed

    /** Tapir's accessibility service is off in Settings (only the user turns it on). */
    data object AccessibilityOff : SetupNeed

    /** It is on in Settings but the system has not bound it (just enabled, crashed, or blocked). */
    data object AccessibilityNotRunning : SetupNeed
}

enum class WorkingStep {
    /** Virtual screen: opening the TLS connection to adbd. */
    CONNECTING,

    /** Virtual screen: the launch command was sent; the hand is expected to attach. */
    STARTING_HAND,
}

/** Where one way of working stands, independent of whether a session is open. */
sealed interface BackendStatus {
    /** Only before the first evaluation. */
    data object Checking : BackendStatus

    data class Needs(val need: SetupNeed) : BackendStatus

    data class Working(val step: WorkingStep) : BackendStatus

    /** Can open a session now. */
    data object Ready : BackendStatus

    /**
     * Set up, not running, and starts again by itself when a task needs it. Virtual screen: the
     * hand exited after being idle (normal, not an error).
     */
    data object Resting : BackendStatus

    /** Something failed. [detail] is developer-facing English (for logs), never shown as is. */
    data class Error(val reason: ErrorReason, val detail: String? = null) : BackendStatus

    /** True if asking for a session now can work without the user doing anything first. */
    val canWorkNow: Boolean
        get() = this == Ready || this == Resting || this is Working || (this is Needs && need == SetupNeed.Connect)
}

/**
 * Where Tapir's runtime stands, for the selected [mode]. Exactly one of these at a time;
 * [TapirCore.state] publishes it.
 */
sealed interface CoreState {
    val mode: AgentMode

    /** No agent screen / session exists; [backend] says whether one can be opened. */
    data class NoScreen(override val mode: AgentMode, val backend: BackendStatus) : CoreState

    /**
     * An agent screen exists: the virtual display, or a direct-control session on the real
     * screen. [surfaceId] identifies it in logs (virtual screen: the display id, never 0).
     * [agentAction] is what the agent is doing right now (null when it is not acting).
     * [pause] is set while direct control is paused; then [driver] is [Driver.USER].
     * [blocked]: the agent's last look at the screen found something it may not read.
     * [tapir]: where a hold for Tapir's own screen ([PauseCause.TAPIR_OPENED]) stands.
     */
    data class ScreenActive(
        override val mode: AgentMode,
        val surfaceId: Int,
        val app: ScreenApp?,
        val driver: Driver,
        val agentAction: String?,
        val pause: PauseCause? = null,
        val blocked: BlockReason? = null,
        val tapir: TapirHold = TapirHold.NONE,
    ) : CoreState {
        val agentBusy: Boolean get() = agentAction != null
    }
}

/**
 * Why the agent can neither see nor act on the screen right now. Not a pause: nobody has to hand
 * anything back; it lasts until the agent looks again and the screen is clear (or the screen ends).
 */
sealed interface BlockReason {
    /**
     * A window of an app that is Forbidden for Tapir is on screen. [label]: its name (null: not
     * known, [packageName] is shown); both null: which app is not known. [smallWindow]: only a
     * small passive window of it, which the "work around small windows" option would cover; the
     * option is off.
     */
    data class ForbiddenApp(val packageName: String?, val label: String?, val smallWindow: Boolean = false) : BlockReason

    /** A window whose app cannot be identified. */
    data object UnknownWindow : BlockReason

    /** The app protects this screen from capture (FLAG_SECURE). */
    data object ProtectedScreen : BlockReason
}

/** The selected backend's status, or null while a screen exists. */
val CoreState.backendStatus: BackendStatus? get() = (this as? CoreState.NoScreen)?.backend

enum class NotPairedReason {
    /** No successful pairing recorded on this installation (or the user forgot it). */
    NEVER_PAIRED,

    /** adbd rejected our key (pairing expired after days without a connection, or was removed). */
    KEY_REJECTED,

    /** The pairing service gave up (the pairing dialog never appeared or the code never came). */
    PAIRING_TIMED_OUT,

    /** The user stopped pairing. */
    PAIRING_CANCELLED,
}

enum class PairingStep {
    WAITING_FOR_DIALOG,
    WAITING_FOR_CODE,
    EXCHANGING,
}

/** Who drives the agent screen. The agent acts only while it is [AGENT]. */
enum class Driver { AGENT, USER }

/**
 * Why [BackendStatus.Error]. [autoRecoverable]: the core may retry on its own (once, when Tapir
 * is visible); every other reason waits for an explicit retry.
 */
enum class ErrorReason(val autoRecoverable: Boolean) {
    /** The hand went away unexpectedly (it dies with adbd); its agent screen was destroyed with it. */
    HAND_LOST(true),
    CONNECT_FAILED(false),
    CONNECT_TIMEOUT(false),

    /** Wireless debugging looks on, but its connect service could not be found (Wi-Fi?). */
    SERVICE_NOT_FOUND(false),
    HAND_START_FAILED(false),
    IDENTITY_UNAVAILABLE(false),
    UNSUPPORTED(false),
    UNEXPECTED(false),
}

/** The app last launched on the agent screen. */
data class ScreenApp(val packageName: String, val label: String)

/** One-off things that happened, for the conversation. */
sealed interface CoreEvent {
    data class ScreenClosed(val mode: AgentMode, val cause: ScreenCloseCause) : CoreEvent

    /** The user asked to continue direct control, but it cannot continue yet. */
    data class ResumeRefused(val problem: ActionProblem) : CoreEvent

    /**
     * Going back from Tapir's screen, the app that was in front when it came forward
     * ([packageName]; null: not known) could not be brought back. The session stays paused.
     */
    data class ReturnFailed(val packageName: String?) : CoreEvent
}

/**
 * A direct-control task held because Tapir's own screen came to the front
 * ([PauseCause.TAPIR_OPENED]), and where that stands.
 */
enum class TapirHold {
    NONE,

    /** Tapir's screen is in front: the user is in Tapir. The overlay is hidden. */
    IN_FRONT,

    /** Going back to the app (Tapir steps aside, the app is checked and brought forward). */
    RETURNING,

    /** Tapir's screen left without going back (Home, Recents, another app): still paused, overlay shown. */
    LEFT,
}

enum class ScreenCloseCause {
    /** Stop was pressed (agent screen, notification, PiP, or direct control's stop control). */
    STOPPED,

    /** Virtual screen: the hand died; the display went with it. */
    HAND_LOST,

    /** Virtual screen: the display disappeared while the hand stayed. */
    DISPLAY_LOST,

    /** Direct control: the accessibility service went away (turned off, crashed). */
    SERVICE_LOST,

    /** Direct control: the border and stop control could not stay on screen. */
    OVERLAY_FAILED,

    /** Direct control ended by itself after a short while with nothing to do. */
    IDLE,

    /**
     * Virtual screen: closed because Tapir's windows were closed with no task in progress, or the
     * task was left waiting ([AgentWindows]). Unlike [STOPPED] it does not stop the task: a paused
     * one stays paused.
     */
    WINDOWS_CLOSED,

    /** The user chose the other way of working. */
    MODE_CHANGED,
}

sealed interface OpenScreenResult {
    data object Opened : OpenScreenResult

    /**
     * Setup is incomplete (or a connection attempt failed); [state] says what is missing.
     * [suggestion]: the other way of working, if it could work now. Only a suggestion: the user
     * must accept it.
     */
    data class NotSetUp(val state: CoreState, val suggestion: AgentMode? = null) : OpenScreenResult

    data class Failed(val reason: ScreenFailure, val problem: ActionProblem? = null) : OpenScreenResult
}

enum class ScreenFailure {
    /** The backend refused or failed to create the screen / session ([OpenScreenResult.Failed.problem] may say why). */
    CREATE_FAILED,

    /** The foreground service could not start (app not in the foreground); the display was released. */
    NO_FOREGROUND_SERVICE,

    /** The backend's surface broke its safety rules (e.g. the main display); released. Should never happen. */
    UNSAFE_DISPLAY,
}
