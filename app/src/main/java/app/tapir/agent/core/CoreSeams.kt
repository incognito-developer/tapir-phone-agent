package app.tapir.agent.core

import android.graphics.Bitmap
import app.tapir.agent.adb.PairingState
import app.tapir.agent.direct.CapturedFrame
import app.tapir.agent.direct.FieldChange
import app.tapir.agent.direct.FieldChangeOutcome
import app.tapir.agent.direct.FieldContent
import app.tapir.agent.direct.ActionPath
import app.tapir.agent.direct.ScrollDirection
import app.tapir.agent.direct.TextMode
import app.tapir.agent.direct.TextOutcome
import app.tapir.agent.direct.WindowSummary
import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.core.PauseReason
import app.tapir.agent.direct.core.StopReason
import app.tapir.agent.direct.model.ScreenSize
import app.tapir.agent.direct.model.ScreenSnapshot
import app.tapir.agent.hand.elements.EditOutcome
import app.tapir.agent.hand.elements.FieldEdit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

// The core's only contact with :adb, :hand, :direct and Android. Real implementations live in
// AndroidSeams.kt; unit tests use fakes. None of these offers a general shell surface: the only
// thing ever sent over ADB is HandLauncher's command, built inside AdbGateway.startHand.

// ---- virtual screen ------------------------------------------------------------------------

/** The phone's own adbd. */
internal interface AdbGateway {
    /** Settings.Global adb_wifi_enabled; null if unreadable. */
    fun wirelessDebuggingEnabled(): Boolean?

    /** Settings.Global development_settings_enabled; null if unreadable. */
    fun developerOptionsEnabled(): Boolean?

    /**
     * Connects to adbd, sends the hand's launch command (HandLauncher.prepareLaunchCommand),
     * waits for the shell to return (the hand detaches itself) and closes the connection.
     * [onConnected] runs once the TLS connection is up. Throws AdbException (connect / pairing
     * problems) or [HandLaunchException].
     */
    suspend fun startHand(onConnected: () -> Unit)

    /** Deletes this app's ADB key, so the phone no longer accepts it (the user pairs again). */
    suspend fun forgetIdentity()
}

/** The launch shell ran but did not succeed. */
internal class HandLaunchException(message: String) : Exception(message)

internal sealed interface HandStatus {
    /** [idleExit]: the hand announced it exited for being idle (HandConnection.IDLE_EXIT_REASON_PREFIX). */
    data class Disconnected(val reason: String?, val idleExit: Boolean = false) : HandStatus
    data object Starting : HandStatus
    data object Connected : HandStatus
}

/**
 * HandConnection: the virtual-display backend's privileged helper. It hands out [AgentSurface]s;
 * nothing else in the core knows about virtual displays.
 */
internal interface HandGateway {
    /** Cold flow whose first value is the current status. */
    val status: Flow<HandStatus>
    val currentStatus: HandStatus

    fun launchFailed(reason: String)

    /** Asks the hand to release its displays and exit. */
    fun shutdown()

    /**
     * Creates an agent surface (a virtual display) on the attached hand. Throws if the hand
     * refuses, and [UnsafeSurfaceException] if what it returned must not be used.
     */
    suspend fun createSurface(spec: ScreenSpec, alwaysUnlocked: Boolean): AgentSurface
}

/** AdbPairing (the pairing foreground service of :adb). */
internal interface PairingGateway {
    val state: StateFlow<PairingState>
    fun start()
    fun stop()
}

// ---- direct control ------------------------------------------------------------------------

/** What the app sees of DirectControl's state. */
internal data class DirectGatewayState(
    /** The user turned Tapir's accessibility service on in Settings. */
    val enabledInSettings: Boolean,
    /** The system has bound it. */
    val connected: Boolean,
    /** Why the most recent session ended. */
    val lastStop: StopReason?,
)

/** DirectControl (the :direct module). The app never enables the service itself. */
internal interface DirectGateway {
    val state: StateFlow<DirectGatewayState>

    /** Opens a session (shows the border and stop control). */
    suspend fun openSession(): DirectResult<DirectOps>
}

/**
 * One open direct-control session (DirectSession plus the overlay state that belongs to it).
 * Every operation returns the module's typed result unchanged; [DirectSurface] maps them.
 */
internal interface DirectOps {
    val id: Long

    /** False once the session ended (stop control, service gone, [close]). */
    val alive: StateFlow<Boolean>

    /** Set while this session is paused. */
    val pauseReason: StateFlow<PauseReason?>

    /** The user is typing in Tapir's floating chat (its window has input focus). */
    val panelTyping: StateFlow<Boolean>

    fun screenSize(): ScreenSize?

    suspend fun launchApp(packageName: String): DirectResult<Unit>
    suspend fun tap(x: Float, y: Float): DirectResult<Unit>
    suspend fun longPress(x: Float, y: Float): DirectResult<Unit>
    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long): DirectResult<Unit>
    suspend fun back(): DirectResult<Unit>

    /** Enter on the focused field (ACTION_IME_ENTER). */
    suspend fun imeEnter(): DirectResult<Unit>

    /** GLOBAL_ACTION_HOME. */
    suspend fun home(): DirectResult<Unit>

    /** Window shapes (kind, package, active/focused); no titles or content. */
    suspend fun windows(): DirectResult<List<WindowSummary>>
    suspend fun enterText(text: String, mode: TextMode): DirectResult<TextOutcome>

    /** DirectSession.editFocusedText: [plan] sees the focused field's content on the module's thread; it goes nowhere else. */
    suspend fun editFocusedText(plan: (FieldContent) -> FieldChange?): DirectResult<FieldChangeOutcome>
    suspend fun readScreen(): DirectResult<ScreenSnapshot>
    suspend fun tapElement(snapshot: ScreenSnapshot, number: Int, long: Boolean): DirectResult<ActionPath>
    suspend fun scrollElement(snapshot: ScreenSnapshot, number: Int, direction: ScrollDirection): DirectResult<ActionPath>
    suspend fun setElementText(snapshot: ScreenSnapshot, number: Int, text: String, mode: TextMode): DirectResult<TextOutcome>
    suspend fun capture(): DirectResult<CapturedFrame>
    fun pause()
    suspend fun resume(): DirectResult<Unit>

    /** Hides the overlay (border, panel, stop control, live log) while Tapir's own screen is in front. */
    fun setConcealed(concealed: Boolean) {}

    /** Ends the session and removes the overlay. Idempotent, non-blocking. */
    fun close()
}

// ---- the agent's surface -------------------------------------------------------------------

/**
 * What the agent acts through: one screen it may launch apps on, touch, type into, read and look
 * at. Implementations: [VirtualScreenSurface] (a virtual display made by the hand; never the main
 * display) and [DirectSurface] (the real screen, through the accessibility service).
 *
 * Coordinates are surface pixels (0..[width], 0..[height]). Every action answers with an
 * [ActionResult]; none throws for an expected outcome. Released surfaces answer
 * [ActionProblem.ScreenGone].
 */
internal interface AgentSurface {
    val mode: AgentMode

    /** For logs only. */
    val id: Int
    val width: Int
    val height: Int

    /** False once released or lost (the hand died, the direct session ended). */
    val alive: StateFlow<Boolean>

    /**
     * Non-null while the surface itself holds the agent back (direct control: paused by a touch,
     * the lock screen, ...). Always null for the virtual screen, where [Driver] says who drives.
     */
    val pause: StateFlow<PauseCause?>

    /** The user is busy with Tapir's own UI on this surface (direct: typing in the floating chat). */
    val userEngaged: StateFlow<Boolean>

    suspend fun launchApp(packageName: String): ActionResult<Unit>

    /**
     * Virtual screen only: closes [packageName]'s tasks on the phone's main screen (like swiping
     * them away in Recents; not a force-stop) after [launchApp] was refused with
     * [ActionProblem.LaunchRefused], so the launch can be tried again. Only once the user agreed.
     * Direct control: [ActionProblem.NotAvailable] (it works on the main screen itself).
     */
    suspend fun closeOnMainScreen(packageName: String): ActionResult<Unit> = ActionResult.NotDone(ActionProblem.NotAvailable)
    suspend fun tap(x: Float, y: Float): ActionResult<Unit>

    /** Touch and hold one point for about a second. */
    suspend fun longPress(x: Float, y: Float): ActionResult<Unit>
    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long): ActionResult<Unit>

    /** Into the focused field: at the cursor, replacing a selection; [replace]: the whole content becomes [text] ("" clears it). */
    suspend fun text(text: String, replace: Boolean = false): ActionResult<Unit>

    /**
     * Edits the focused field's text where the field is ([FieldEdit]; both surfaces plan it with
     * FieldEdits). Nothing of the field's text comes back, only the [EditOutcome].
     */
    suspend fun editText(edit: FieldEdit): ActionResult<EditOutcome> = ActionResult.NotDone(ActionProblem.NotAvailable)

    /** Enter on the focused field: its editor action (search, go, send, done). */
    suspend fun enter(): ActionResult<Unit>
    suspend fun back(): ActionResult<Unit>

    /**
     * The system Home action. Direct control: the accessibility global action. Virtual screen:
     * [ActionProblem.NotAvailable] (a Home key there could not be shown to stay on that display).
     */
    suspend fun home(): ActionResult<Unit>

    /**
     * Package of the app in front on this surface; Done(null) when nothing is shown or it cannot
     * be told. Reads no screen content and does not count as an action.
     */
    suspend fun foregroundApp(): ActionResult<String?>

    /**
     * The numbered element list, the same shape and rules for both backends: element operations
     * take the latest reading only, and any action since makes it stale
     * ([ActionProblem.ScreenChanged]; [ActionProblem.readAgain]).
     */
    suspend fun readScreen(): ActionResult<ScreenReading>
    suspend fun tapElement(reading: ScreenReading, number: Int, long: Boolean = false): ActionResult<Unit>
    suspend fun scrollElement(reading: ScreenReading, number: Int, way: ScrollWay): ActionResult<Unit>
    suspend fun setElementText(reading: ScreenReading, number: Int, text: String): ActionResult<Unit>

    /** The newest frame (caller owns it). Black where an app uses FLAG_SECURE; that is expected. */
    suspend fun capture(): ActionResult<Bitmap>

    /**
     * Direct control: packages whose small windows were painted over in the last [capture] (the
     * user's "work around small windows of forbidden apps" option). Empty otherwise.
     */
    val coveredInLastCapture: List<String> get() = emptyList()

    /** Holds the agent back (direct: pauses the session). Virtual screen: no-op (the core switches the driver). */
    fun holdForUser()

    /** Lets the agent continue after [pause] (direct: resumes; may be refused, e.g. while locked). */
    suspend fun continueAfterPause(): ActionResult<Unit>

    /** Direct control: hides its overlay while Tapir's own screen is in front. Virtual screen: nothing. */
    fun setConcealed(concealed: Boolean) {}

    /** Idempotent, non-blocking. */
    fun release()
}

/** The backend produced a surface that breaks its safety rules (it was released). */
internal class UnsafeSurfaceException(message: String) : Exception(message)

/** The backend could not create a surface; [problem] says why in user terms. */
internal class SurfaceUnavailableException(val problem: ActionProblem, message: String) : Exception(message)

internal data class ScreenSpec(val width: Int, val height: Int, val densityDpi: Int)

// ---- Android environment -------------------------------------------------------------------

internal interface CoreEnvironment {
    val ownPackageName: String
    fun notificationsEnabled(): Boolean
    fun isPaired(): Boolean
    fun setPaired(paired: Boolean)
    fun screenSpec(): ScreenSpec

    /** Calls [onChange] (main thread) when Wireless debugging / Developer options change. */
    fun observeSettings(onChange: () -> Unit)
}

/** Keeps the user informed (and the process working) while an agent screen exists. */
internal fun interface ScreenSessionListener {
    /**
     * A screen of [mode] was just published. False if what it needs could not be started (the
     * virtual screen's foreground service); the screen is then released.
     */
    fun onSessionStarted(mode: AgentMode): Boolean
}

internal interface CoreLog {
    fun info(message: String)
    fun warn(message: String, error: Throwable? = null)

    companion object {
        val NONE = object : CoreLog {
            override fun info(message: String) = Unit
            override fun warn(message: String, error: Throwable?) = Unit
        }
    }
}

/**
 * Internal switches. [alwaysUnlocked] maps to VirtualScreen.Options.alwaysUnlocked (apps on the
 * agent screen keep running while the phone is locked); unverified on devices, so off.
 * [directIdleEndMillis]: a direct-control session with nothing in flight ends after this long.
 */
internal data class CoreConfig(
    val alwaysUnlocked: Boolean = false,
    val handAttachTimeoutMillis: Long = 15_000,
    val reconnectDelayMillis: Long = 2_000,
    val directIdleEndMillis: Long = 30_000,
    /** How long a direct action waits for the user's typing focus to go before answering WaitingForYourTyping. */
    val panelFocusWaitMillis: Long = 1_500,
    /** Going back from Tapir's screen: how long Tapir gets to leave the front. */
    val returnLeaveMillis: Long = 1_500,
    /** Then how long the remembered app gets to be in front (after being brought forward). */
    val returnAppMillis: Long = 2_000,
    val returnPollMillis: Long = 200,
    /** While a window shows the virtual screen: how often its task list is read for [TapirCore.noAppShown]. */
    val contentCheckMillis: Long = 1_000,
    /** How long one such read may take; after that it counts as not known (the picture shows). */
    val contentCheckTimeoutMillis: Long = 2_000,
    /** How long "no app" must stand before the windows say so (no placeholder between two apps). */
    val emptySettleMillis: Long = 1_500,
    /** Reads go on this long after the last such window left, so one handing over to another does not start again. */
    val contentWatchLingerMillis: Long = 5_000,
)
