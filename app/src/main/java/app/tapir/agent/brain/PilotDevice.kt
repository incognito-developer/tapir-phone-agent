package app.tapir.agent.brain

import app.tapir.agent.core.ActionProblem
import app.tapir.agent.core.ActionResult
import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.AgentSurface
import app.tapir.agent.core.CoreEvent
import app.tapir.agent.core.CoreState
import app.tapir.agent.core.Driver
import app.tapir.agent.core.OpenScreenResult
import app.tapir.agent.core.PauseCause
import app.tapir.agent.core.ProtectedArea
import app.tapir.agent.core.FieldInput
import app.tapir.agent.core.ScreenItem
import app.tapir.agent.core.TapirCore
import app.tapir.agent.core.TapirHold
import app.tapir.agent.pilot.AppRef
import app.tapir.agent.pilot.Capture
import app.tapir.agent.pilot.Device
import app.tapir.agent.pilot.DeviceResult
import app.tapir.agent.pilot.FieldKind
import app.tapir.agent.pilot.LaunchableApp
import app.tapir.agent.pilot.ScreenBlock
import app.tapir.agent.core.BlockReason
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.RiskWords
import app.tapir.agent.pilot.ScreenSize
import app.tapir.agent.pilot.TextEditRequest
import app.tapir.agent.pilot.Screenshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext

/** One screenshot of the agent surface, encoded for the model. */
internal sealed interface Grab {
    /**
     * [black]: every sampled pixel was black (FLAG_SECURE, or nothing shown yet). [covered]:
     * packages whose small windows were painted over (direct control's option).
     */
    class Frame(val screenshot: Screenshot, val black: Boolean, val covered: List<String> = emptyList()) : Grab
    data class Problem(val problem: ActionProblem) : Grab
}

/** Takes and encodes a frame (Android: Bitmap → scaled → JPEG). A seam so [PilotDevice] is unit-tested. */
internal fun interface FrameGrabber {
    suspend fun grab(limits: ImageSizing.Limits?): Grab
}

/** Why the agent screen could not be opened, for the chat's pause message. */
internal sealed interface OpenProblem {
    data class NotSetUp(val mode: AgentMode, val suggestion: AgentMode?) : OpenProblem
    data class Failed(val mode: AgentMode, val problem: ActionProblem?) : OpenProblem
}

/**
 * `:pilot`'s [Device] on the core's agent surface, for both ways of working (the virtual screen
 * and direct control; the user picks one, nothing here switches). The screen is opened on the
 * first screen action of a run. Coordinates are surface pixels; screenshots keep the surface's
 * size unless the model's limits need them smaller (then `:pilot`'s fractions still land on the
 * same spot).
 *
 * - Nothing is captured while the user drives or is busy in Tapir's own panel ([userInControl]),
 *   nor while Tapir's own screen holds a direct-control task ([screenAway]; [requestReturn] goes back).
 * - In an app whose level is Forbidden ([forbidden]: the user's level, or the forbidden default of
 *   sensitive and financial apps; Tapir itself always) no frame is taken: the model gets
 *   [Capture.Forbidden] naming the app, also when the module refuses a window of such an app.
 *   An app the user allowed, system settings and installers included, is captured like any other.
 * - What blocks the screen (or that nothing does) goes to the core ([TapirCore.setBlocked]) after
 *   every look, so the floating chat, the notification and the agent screen can say it.
 * - A virtual screen with no app on it is [Capture.Empty] (a normal state: fresh, or reopened
 *   after an interruption), answered after one short wait rather than as a failed capture.
 * - A window whose app cannot be identified is [Capture.Unidentified] (nothing captured), and so
 *   is a screen whose app in front stays unknown after a few short looks ([foreground]).
 * - Typing and text edits go ahead only after the focused field was checked; a field that could
 *   not be checked is not typed into ([FIELD_NOT_CHECKED]).
 * - The first capture of a direct session waits briefly for Tapir's own window to leave.
 * - If the screen goes away during a run it is not reopened behind the user's back: the run
 *   pauses (screen gone) and a continue opens it again.
 *
 * Core calls run on [main] (the core is main-thread only).
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class PilotDevice(
    private val core: TapirCore,
    private val frames: FrameGrabber,
    private val apps: suspend () -> List<LaunchableApp>,
    private val limits: () -> ImageSizing.Limits?,
    private val forbidden: suspend (packageName: String) -> Boolean,
    private val currentIntent: () -> String?,
    private val scope: CoroutineScope,
    private val main: CoroutineContext,
    /** Tapir's own package: its window is waited out at the start of a direct session. */
    private val ownPackage: String? = null,
    /** Diagnostics: shapes and counts only. */
    private val log: (String) -> Unit = {},
    /** An app's name for the model and the chat; null: not known (the package is used). */
    private val appLabel: suspend (packageName: String) -> String? = { p -> apps().firstOrNull { it.packageName == p }?.label },
) : Device {
    override val userInControl: StateFlow<Boolean> = core.surface
        .flatMapLatest { s -> if (s == null) flowOf(false) else s.userEngaged }
        .let { engaged -> combine(core.state, engaged) { st, e -> userHolds(st) || e } }
        .stateIn(scope, SharingStarted.Eagerly, false)

    override val screenAway: StateFlow<Boolean> = core.state
        .map { (it as? CoreState.ScreenActive)?.tapir == TapirHold.IN_FRONT }
        .stateIn(scope, SharingStarted.Eagerly, false)

    override fun requestReturn() {
        scope.launch(main) { core.returnFromTapir() }
    }

    /** The user drives the screen itself (not only Tapir's panel): see [userDrives]. */
    override val userDriving: StateFlow<Boolean> = core.state
        .map(::userDrives)
        .stateIn(scope, SharingStarted.Eagerly, userDrives(core.state.value))

    private val _openProblem = MutableStateFlow<OpenProblem?>(null)

    /** Why the last attempt to open the screen failed (null after a success). */
    val openProblem: StateFlow<OpenProblem?> = _openProblem

    /** The screen closed during the current run; it is reopened only when the run is continued. */
    private var lostDuringRun = false
    private var running = false

    init {
        scope.launch {
            core.events.collect { e -> if (e is CoreEvent.ScreenClosed && running) lostDuringRun = true }
        }
    }

    /** Follows the pilot so a lost screen is reopened only by the user's continue. */
    fun follow(state: StateFlow<PilotState>, scope: CoroutineScope) {
        scope.launch {
            state.collect { s ->
                val now = s is PilotState.Working || s is PilotState.WaitingForUser
                if (!now) lostDuringRun = false
                // A finished or paused run does not look again: an old block would stay on show.
                if (!now) withContext(main) { core.setBlocked(null) }
                running = now
            }
        }
    }

    override suspend fun screenSize(): ScreenSize? {
        val d = surface() ?: return null
        return ScreenSize(d.width, d.height).takeIf { it.width > 0 && it.height > 0 }
    }

    override suspend fun capture(): Capture {
        if (userInControl.value) return Capture.UserInControl
        val d = surface() ?: return Capture.ScreenGone
        val c = if (d.mode == AgentMode.DIRECT_CONTROL && d !== settled) {
            settled = d
            firstDirectCapture(d)
        } else {
            look(d).capture
        }
        if (c != Capture.UserInControl && c != Capture.ScreenGone) {
            val reason = ScreenBlock.of(c)?.toReason()
            onMain { core.setBlocked(reason) }
        }
        return c
    }

    /** The direct-control surface whose start has been waited out (see [firstDirectCapture]). */
    private var settled: AgentSurface? = null

    /**
     * When a direct session starts while Tapir's chat is in front, the chat steps aside
     * (MainActivity moves its task back) without anyone waiting for it, so the first capture
     * could still see Tapir's own window and be refused. So before the first capture of a
     * session: wait (at most [TAPIR_LEAVE_MILLIS]) until no Tapir activity is started, then, if
     * Tapir's own window is still what the capture finds, look again a few times
     * ([TAPIR_LEAVE_RETRIES] x [TAPIR_LEAVE_POLL_MILLIS]). After that it goes on as always.
     * Only Tapir's own window is waited for; every other answer is used at once.
     */
    private suspend fun firstDirectCapture(d: AgentSurface): Capture {
        val shown = core.uiShown.value
        val left = !shown || withTimeoutOrNull(TAPIR_LEAVE_MILLIS) { core.uiShown.first { !it } } != null
        var tries = 1
        while (true) {
            val r = look(d)
            if (!r.tapirInFront || tries > TAPIR_LEAVE_RETRIES || userInControl.value) {
                if (shown || tries > 1) log("direct start: tapir ui ${if (!shown) "not shown" else if (left) "left" else "still shown"}, tries=$tries, tapir in front=${r.tapirInFront}")
                return r.capture
            }
            tries++
            delay(TAPIR_LEAVE_POLL_MILLIS)
        }
    }

    /** One capture; [tapirInFront]: it was refused because Tapir's own app is what is in front. */
    private class Look(val capture: Capture, val tapirInFront: Boolean = false)

    private suspend fun look(d: AgentSurface): Look {
        val pkg = when (val fg = foreground(d)) {
            is ActionResult.Done -> fg.value ?: return if (d.mode == AgentMode.VIRTUAL_SCREEN) Look(emptyScreen()) else unknownApp(null)
            is ActionResult.NotDone -> return when (val p = fg.problem) {
                ActionProblem.NoScreen, ActionProblem.ScreenGone -> Look(Capture.ScreenGone)
                ActionProblem.UserInControl, ActionProblem.WaitingForYourTyping, is ActionProblem.Paused -> Look(Capture.UserInControl)
                is ActionProblem.ProtectedScreen -> Look(
                    Capture.Forbidden(p.packageName?.let { appRef(it) }, smallWindow = p.coverable),
                    tapirInFront = p.area == ProtectedArea.TAPIR,
                )
                // The screen cannot be worked on at all: as a capture that fails for these.
                ActionProblem.ScreenOff, ActionProblem.Locked, ActionProblem.ServiceNotRunning -> {
                    _openProblem.value = OpenProblem.Failed(core.mode.value, p)
                    Look(Capture.ScreenGone)
                }
                else -> unknownApp(p)
            }
        }
        if (forbidden(pkg)) return Look(Capture.Forbidden(appRef(pkg)), tapirInFront = pkg == ownPackage)
        var tries = 0
        while (true) {
            if (userInControl.value) return Look(Capture.UserInControl)
            when (val g = frames.grab(limits())) {
                is Grab.Frame -> return Look(if (g.black) Capture.Secure else Capture.Frame(g.screenshot, g.covered.map { appRef(it) }))
                is Grab.Problem -> when (val p = g.problem) {
                    ActionProblem.NoScreen, ActionProblem.ScreenGone -> return Look(Capture.ScreenGone)
                    ActionProblem.UserInControl, ActionProblem.WaitingForYourTyping, is ActionProblem.Paused -> return Look(Capture.UserInControl)
                    ActionProblem.UnknownScreen -> return Look(Capture.Unidentified)
                    is ActionProblem.ProtectedScreen -> return Look(
                        Capture.Forbidden(p.packageName?.let { appRef(it) }, smallWindow = p.coverable),
                        tapirInFront = p.area == ProtectedArea.TAPIR,
                    )
                    ActionProblem.SecureContent -> return Look(Capture.Secure)
                    else -> {
                        if (++tries >= CAPTURE_TRIES) return Look(Capture.ScreenGone.also { _openProblem.value = OpenProblem.Failed(core.mode.value, p) })
                        delay(CAPTURE_RETRY_MILLIS)
                    }
                }
            }
        }
    }

    /**
     * Which app is in front of [d], asked again briefly ([FOREGROUND_TRIES] x
     * [FOREGROUND_RETRY_MILLIS]) while the answer is unknown: the lookup failed for a reason that
     * may pass (a window opening or closing, the screen access busy), or direct control found no
     * app window. A virtual screen with no task answers Done(null) at once: that is known (empty).
     * The final answer may still be unknown: then nothing is captured or done ([unknownApp]).
     */
    private suspend fun foreground(d: AgentSurface): ActionResult<String?> {
        var tries = 1
        while (true) {
            val r = onMain { core.foregroundApp() }
            if (!unknown(d, r) || tries >= FOREGROUND_TRIES || userInControl.value) return r
            tries++
            delay(FOREGROUND_RETRY_MILLIS)
        }
    }

    private fun unknown(d: AgentSurface, r: ActionResult<String?>): Boolean = when (r) {
        is ActionResult.Done -> r.value == null && d.mode == AgentMode.DIRECT_CONTROL
        is ActionResult.NotDone -> when (r.problem) {
            ActionProblem.NoScreen, ActionProblem.ScreenGone, ActionProblem.UserInControl, ActionProblem.WaitingForYourTyping,
            is ActionProblem.Paused, is ActionProblem.ProtectedScreen, ActionProblem.ScreenOff, ActionProblem.Locked,
            ActionProblem.ServiceNotRunning -> false
            else -> true
        }
    }

    /**
     * The app in front is not known ([foreground]): nothing is captured, so no frame reaches the
     * model, and the screen shows as blocked by a window Tapir cannot identify. The run is not
     * stopped here; the model is told to wait and look again (bounded by the task's limits).
     */
    private fun unknownApp(problem: ActionProblem?): Look {
        log("foreground app unknown (${problem?.javaClass?.simpleName ?: "no app window"}): nothing captured")
        return Look(Capture.Unidentified)
    }

    /**
     * The virtual screen's task list is empty (the hand read it and found no task). An empty
     * display renders no frame, so one short wait instead of [CAPTURE_TRIES] full timeouts; a
     * frame with something on it is still passed on (pixels win over the task list), a black one
     * or none is [Capture.Empty].
     */
    private suspend fun emptyScreen(): Capture {
        if (userInControl.value) return Capture.UserInControl
        return when (val g = withTimeoutOrNull(EMPTY_WAIT_MILLIS) { frames.grab(limits()) }) {
            is Grab.Frame -> if (g.black) Capture.Empty else Capture.Frame(g.screenshot)
            is Grab.Problem -> when (g.problem) {
                ActionProblem.NoScreen, ActionProblem.ScreenGone -> Capture.ScreenGone
                ActionProblem.UserInControl, ActionProblem.WaitingForYourTyping, is ActionProblem.Paused -> Capture.UserInControl
                else -> Capture.Empty
            }
            null -> Capture.Empty
        }
    }

    override suspend fun tap(x: Float, y: Float) = act { core.agentTap(x, y, currentIntent()) }

    override suspend fun longPress(x: Float, y: Float) = act { core.agentLongPress(x, y, currentIntent()) }

    override suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long) =
        act { core.agentSwipe(x1, y1, x2, y2, durationMillis, currentIntent()) }

    /**
     * Into the focused field, any Unicode, through the field's own set-text path (the way both
     * surfaces type); a line break is typed as a line break. At the cursor, replacing selected
     * text; with [replace] the whole content becomes [text] (empty: cleared). A focused password
     * field is refused: Tapir leaves passwords to the user. The result says what kind of field
     * it was, when known.
     */
    override suspend fun typeText(text: String, replace: Boolean): DeviceResult {
        val field = when (val f = focusedField(checkLabel = true)) {
            is FieldLook.Stop -> return f.result
            is FieldLook.Field -> f
        }
        val r = act { core.agentText(text, replace, currentIntent()) }
        val note = when {
            replace && text.isEmpty() -> CLEARED_FIELD
            field.multiLine == false -> TYPED_SINGLE_LINE
            field.multiLine == true -> TYPED_MULTI_LINE
            else -> null
        }
        return if (r == DeviceResult.Done && note != null) DeviceResult.Noted(note) else r
    }

    /**
     * Edits the focused field's text where the field is (planned and written in the hand, or on
     * the accessibility service's thread): the field's text stays there, only what the edit came
     * to comes back ([TextEditing]). Behind the same password gate as typing.
     */
    override suspend fun editText(edit: TextEditRequest): DeviceResult {
        when (val f = focusedField(checkLabel = true)) {
            is FieldLook.Stop -> return f.result
            is FieldLook.Field -> Unit
        }
        if (userDriving.value) return DeviceResult.UserInControl
        surface() ?: return DeviceResult.ScreenGone
        val r = onMain { core.agentEditText(TextEditing.fieldEdit(edit), currentIntent()) }
        return TextEditing.result(edit, r)
    }

    /**
     * Enter on the focused field: its action (single-line), a new line (multi-line), or whatever
     * a web page does. Refused in a password field, like typing (logins are the user's). The
     * result says what kind of field it was, when known: Enter in a multi-line field submits nothing.
     */
    override suspend fun pressEnter(): DeviceResult {
        val field = when (val f = focusedField()) {
            is FieldLook.Stop -> return f.result
            is FieldLook.Field -> f
        }
        return when (val r = act { core.agentEnter(currentIntent()) }) {
            DeviceResult.Done -> when (field.multiLine) {
                false -> DeviceResult.Noted(ENTER_SINGLE_LINE)
                true -> DeviceResult.Noted(ENTER_MULTI_LINE)
                null -> r
            }
            DeviceResult.Failed(DeviceMapping.reason(ActionProblem.NoFocusedField)) -> DeviceResult.Failed(NO_FIELD_FOR_ENTER)
            DeviceResult.Failed(DeviceMapping.reason(ActionProblem.ActionUnsupported)) -> DeviceResult.Failed(
                when (field.multiLine) {
                    false -> "$NO_ENTER_IN_FIELD $IN_SINGLE_LINE"
                    true -> "$NO_ENTER_IN_FIELD $IN_MULTI_LINE"
                    null -> NO_ENTER_IN_FIELD
                },
            )
            else -> r
        }
    }

    private sealed interface FieldLook {
        /** Do not type or press Enter: [result] says why. */
        data class Stop(val result: DeviceResult) : FieldLook

        /** Go on. [multiLine]: the focused field's kind (null: none focused, or unknown). */
        data class Field(val multiLine: Boolean?) : FieldLook
    }

    /**
     * One reading before typing, editing or Enter: a focused password field, no screen or the user
     * holding it stop it; with [checkLabel] (typing and editing) also a focused field whose own
     * label says it is for a password, code or card number ([SecretFields]), and a reading that
     * failed: what could not be checked is not typed into ([FIELD_NOT_CHECKED]). Otherwise the
     * focused field's kind, for the note afterwards.
     */
    private suspend fun focusedField(checkLabel: Boolean = false): FieldLook {
        surface() ?: return FieldLook.Stop(DeviceResult.ScreenGone)
        return when (val look = onMain { core.readScreen() }) {
            is ActionResult.Done -> {
                val focused = look.value.items.filter { it.focused && it.editable }
                when {
                    look.value.items.any { it.focused && it.password } -> FieldLook.Stop(DeviceResult.SecretField(PASSWORD_FIELD))
                    checkLabel && focused.any(SecretFields::looksSecret) -> FieldLook.Stop(DeviceResult.SecretField(SECRET_FIELD))
                    // Only a single focused field says anything; several (rare) are not guessed between.
                    else -> FieldLook.Field(focused.singleOrNull()?.multiLine)
                }
            }
            is ActionResult.NotDone -> when (val r = DeviceMapping.result(look.problem)) {
                DeviceResult.ScreenGone, DeviceResult.UserInControl -> FieldLook.Stop(r)
                else -> when {
                    // Typing or editing: the field could not be checked, so nothing is written.
                    checkLabel -> FieldLook.Stop(
                        if (look.problem is ActionProblem.ProtectedScreen || look.problem == ActionProblem.UnknownScreen) r
                        else DeviceResult.Failed(FIELD_NOT_CHECKED),
                    )
                    // Enter writes nothing: the surface's own checks decide.
                    else -> FieldLook.Field(null)
                }
            }
        }
    }

    /**
     * The focused field's kind, from one reading ([FieldKinds]); null without a screen, when the
     * reading fails, or unless exactly one editable field is focused. Asked by `:pilot` only for
     * typing worded as part of a sign-in; the typing itself is then checked as always.
     */
    override suspend fun focusedFieldKind(): FieldKind? {
        surface() ?: return null
        val look = onMain { core.readScreen() } as? ActionResult.Done ?: return null
        val focused = look.value.items.filter { it.focused && it.editable }.singleOrNull() ?: return null
        return FieldKinds.of(focused)
    }

    override suspend fun back() = act { core.agentBack(currentIntent()) }

    /**
     * The virtual screen has none (no launcher is shown there, and Home is not sent: see
     * HandSurface.home): home is left out of the model's tools while it is the chosen way of
     * working. The chosen mode, not the surface: before the first action there is no surface yet.
     */
    override fun noHomeScreen(): String? = if (core.mode.value == AgentMode.VIRTUAL_SCREEN) NO_HOME_ON_VIRTUAL_SCREEN else null

    override suspend fun home(): DeviceResult {
        val d = surface() ?: return DeviceResult.ScreenGone
        if (d.mode == AgentMode.VIRTUAL_SCREEN) return DeviceResult.Failed(NO_HOME_ON_VIRTUAL_SCREEN)
        return act { core.agentHome(currentIntent()) }
    }

    override suspend fun openApp(packageName: String): DeviceResult {
        val label = apps().firstOrNull { it.packageName == packageName }?.label ?: packageName
        var refused: ActionProblem.LaunchRefused? = null
        val r = act { core.launchApp(packageName, label, currentIntent()).also { refused = (it as? ActionResult.NotDone)?.problem as? ActionProblem.LaunchRefused } }
        // Open on the phone's own screen: `:pilot` asks the user whether to close it there.
        return refused?.let { DeviceResult.OpenOnPhoneScreen(it.visibleOnMain) } ?: r
    }

    override suspend fun closeOnPhoneScreen(packageName: String): DeviceResult {
        if (packageName == ownPackage) return DeviceResult.Failed(DeviceMapping.reason(ActionProblem.OwnApp))
        return when (val r = act { core.closeOnMainScreen(packageName, currentIntent()) }) {
            DeviceResult.Done -> r.also { log("virtual: closed an app on the phone's screen") }
            else -> r.also { log("virtual: closing an app on the phone's screen failed") }
        }
    }

    override suspend fun launchableApps(): List<LaunchableApp> = apps()

    /** Null when not known after [foreground]'s retries (or no app is open): `:pilot` then refuses touches and typing. */
    override suspend fun foregroundApp(): String? {
        val d = onMain { core.surface.value } ?: return null
        return (foreground(d) as? ActionResult.Done)?.value
    }

    /**
     * Only the user driving the screen stops an action here. Their typing focus in Tapir's panel
     * does not: the surface waits a moment for it to go (an answer button in the panel lets it
     * go) and refuses if it stays, so an approved step is not dropped on the spot.
     */
    private suspend fun act(block: suspend () -> ActionResult<Unit>): DeviceResult {
        if (userDriving.value) return DeviceResult.UserInControl
        surface() ?: return DeviceResult.ScreenGone
        return when (val r = onMain { block() }) {
            is ActionResult.Done -> DeviceResult.Done
            is ActionResult.NotDone -> DeviceMapping.result(r.problem)
        }
    }

    /** The agent surface, opened now if this run has none yet; null: none (see [openProblem]). */
    private suspend fun surface(): AgentSurface? = onMain {
        core.surface.value?.let { return@onMain it }
        if (lostDuringRun) return@onMain null
        when (val r = core.openScreen()) {
            OpenScreenResult.Opened -> {
                _openProblem.value = null
                core.surface.value
            }
            is OpenScreenResult.NotSetUp -> {
                _openProblem.value = OpenProblem.NotSetUp(core.mode.value, r.suggestion)
                null
            }
            is OpenScreenResult.Failed -> {
                _openProblem.value = OpenProblem.Failed(core.mode.value, r.problem)
                null
            }
        }
    }

    private suspend fun <T> onMain(block: suspend () -> T): T = withContext(main) { block() }

    private suspend fun appRef(packageName: String) = AppRef(packageName, appLabel(packageName) ?: packageName)

    companion object {
        const val NO_HOME_ON_VIRTUAL_SCREEN = "There is no home screen on Tapir's virtual screen; use open_app."
        const val PASSWORD_FIELD = "The focused field is a password field. Tapir never types passwords; use hand_over so the user types it."
        const val SECRET_FIELD = "The focused field looks like a password, code or card field. Tapir never types into these; " +
            "use hand_over so the user does it."
        const val FIELD_NOT_CHECKED = "Tapir could not check the focused field, so nothing was typed. Wait a moment and try again."
        const val NO_FIELD_FOR_ENTER ="There is no focused input field to press Enter in. Tap the field first."
        const val NO_ENTER_IN_FIELD = "The focused field does not take Enter; to send or submit, tap the button on the screen."
        const val IN_SINGLE_LINE = "(It is a single-line field.)"
        const val IN_MULTI_LINE = "(It is a multi-line field.)"
        const val CLEARED_FIELD = "cleared the field"
        const val TYPED_SINGLE_LINE = "typed into a single-line field (press_enter runs its action, e.g. search or go)"
        const val TYPED_MULTI_LINE =
            "typed into a multi-line field (press_enter adds a new line here; to send or submit, tap the button on the screen)"
        const val ENTER_SINGLE_LINE = "pressed Enter in a single-line field (it runs the field's action, e.g. search or go)"
        // Not "it added a line" as a fact: through ACTION_IME_ENTER (direct control) a multi-line
        // field runs its editor action, which is usually nothing, sometimes Send. Check the screen.
        const val ENTER_MULTI_LINE =
            "pressed Enter in a multi-line field: there it adds a new line (or does nothing) rather than submit; " +
                "check the screen, and to send or submit, tap the button on the screen"
        private const val CAPTURE_TRIES = 3
        private const val CAPTURE_RETRY_MILLIS = 500L

        /** Looks at which app is in front while that is unknown ([foreground]), and the pause between them. */
        const val FOREGROUND_TRIES = 3
        const val FOREGROUND_RETRY_MILLIS = 150L

        /** How long an empty virtual screen gets to show a frame. */
        const val EMPTY_WAIT_MILLIS = 800L

        /** Start of a direct session: how long Tapir's own activity gets to stop. */
        const val TAPIR_LEAVE_MILLIS = 1_500L

        /** Then: extra looks while Tapir's own window is still what the capture finds. */
        const val TAPIR_LEAVE_RETRIES = 4
        const val TAPIR_LEAVE_POLL_MILLIS = 125L

        /** Virtual screen: the user took it over. Direct control: the session is held (touch, hand-over, lock, Tapir's screen). */
        fun userHolds(s: CoreState): Boolean {
            val a = s as? CoreState.ScreenActive ?: return false
            return a.driver == Driver.USER || a.pause != null
        }

        /**
         * [userHolds], except while Tapir's own screen holds the task in front or is going back
         * from it: the user is in Tapir then, not on the app's screen, so an approval given
         * there may carry to the same action once back ([app.tapir.agent.pilot.HeldApproval]).
         * Once Tapir's screen left without going back the user may be using the app: driving.
         */
        fun userDrives(s: CoreState): Boolean {
            val a = s as? CoreState.ScreenActive ?: return false
            return userHolds(s) && a.tapir != TapirHold.IN_FRONT && a.tapir != TapirHold.RETURNING
        }
    }
}

/** The pilot's block as the core shows it. Pure. */
internal fun ScreenBlock.toReason(): BlockReason = when (this) {
    is ScreenBlock.ForbiddenApp -> app.let { a -> BlockReason.ForbiddenApp(a?.packageName, a?.label?.takeIf { it != a.packageName }, smallWindow) }
    ScreenBlock.Unidentified -> BlockReason.UnknownWindow
    ScreenBlock.Protected -> BlockReason.ProtectedScreen
}

/** [ActionProblem] → what `:pilot` tells the model. Short English sentences. Pure (unit-tested). */
internal object DeviceMapping {
    fun result(p: ActionProblem): DeviceResult = when (p) {
        ActionProblem.NoScreen, ActionProblem.ScreenGone -> DeviceResult.ScreenGone
        ActionProblem.UserInControl, ActionProblem.WaitingForYourTyping -> DeviceResult.UserInControl
        is ActionProblem.Paused -> when (p.cause) {
            PauseCause.SCREEN_OFF -> failed("The phone's screen is off. Ask the user to turn it on.")
            PauseCause.LOCKED -> failed("The phone is locked. Ask the user to unlock it.")
            PauseCause.SERVICE_INTERRUPTED -> failed("Tapir's accessibility service is not running; the user must turn it on in Settings.")
            else -> DeviceResult.UserInControl
        }
        // Refused by the surface itself: the same kind as the field check before typing.
        ActionProblem.PasswordInsertUnsupported -> DeviceResult.SecretField(PilotDevice.PASSWORD_FIELD)
        else -> failed(reason(p))
    }

    fun reason(p: ActionProblem): String = when (p) {
        ActionProblem.ScreenOff -> "The phone's screen is off. Ask the user to turn it on."
        ActionProblem.Locked -> "The phone is locked. Ask the user to unlock it."
        ActionProblem.ServiceNotRunning -> "Tapir's accessibility service is not running; the user must turn it on in Settings."
        ActionProblem.OverlayNotShown -> "Direct control could not show its border, so nothing was done."
        ActionProblem.SessionConflict -> "Another control session is open. Try again."
        is ActionProblem.ProtectedScreen -> (
            p.packageName?.let { "A window of $it, an app that is set to Forbidden for Tapir, is on the screen" }
                ?: "A protected screen is showing (${area(p.area)})"
            ) + ", so nothing was done. Tapir may not read or act on this screen while it is there; ask the user (ask_user) or use hand_over."
        ActionProblem.UnknownScreen -> "A window Tapir cannot identify is in front (often one that is still opening or closing), so nothing was done. " +
            "Wait a moment (wait) and look again, or ask the user (ask_user)."
        is ActionProblem.ProtectedApp -> "This app is protected (${area(p.area)}). Tapir may not open it."
        is ActionProblem.ProtectedTarget -> "That spot is protected (${area(p.area)}). Choose another target."
        ActionProblem.NothingThere -> "Nothing is at that point on the screen."
        ActionProblem.OffScreen -> "That point is outside the screen."
        ActionProblem.ScreenChanged, ActionProblem.ElementChanged, ActionProblem.NoSuchElement ->
            "The screen changed while acting. Look at the new screenshot and try again."
        ActionProblem.NoFocusedField -> "No text field is focused. Tap the field first."
        ActionProblem.NotEditable -> "The focused element does not take text. Tap a text field first."
        ActionProblem.FieldRejectedText -> "The field did not accept the text."
        ActionProblem.PasswordInsertUnsupported -> PilotDevice.PASSWORD_FIELD
        ActionProblem.ActionUnsupported -> "This element does not support that action."
        ActionProblem.TextNotTypeable -> "These characters cannot be typed here."
        ActionProblem.ScreenReadingBusy -> "Screen access is busy. Wait a moment and try again."
        ActionProblem.ScreenReadingUnavailable -> "Tapir cannot access this screen right now. Try again."
        ActionProblem.OwnApp -> "Tapir cannot open or act in itself."
        ActionProblem.NotLaunchable -> "That app cannot be opened."
        is ActionProblem.LaunchRefused ->
            "The app is open on the phone's own screen, so it cannot be opened on the agent screen. " +
                "Ask the user to close it there (swipe it away in Recents) and then try open_app again."
        ActionProblem.LaunchFailed -> "The app did not open."
        ActionProblem.SecureContent -> "The screen is protected from capture."
        ActionProblem.CaptureFailed -> "The screenshot failed."
        ActionProblem.GestureRejected -> "The system did not accept the touch."
        ActionProblem.InvalidRequest -> "That action was not valid."
        ActionProblem.NotAvailable -> "That action is not available here."
        ActionProblem.ActionFailed, ActionProblem.Failed -> "The action did not work."
        ActionProblem.NoScreen, ActionProblem.ScreenGone -> "The screen is gone."
        ActionProblem.UserInControl, ActionProblem.WaitingForYourTyping, is ActionProblem.Paused -> "The user has the screen."
    }

    private fun area(a: ProtectedArea): String = a.name.lowercase().replace('_', ' ')

    private fun failed(reason: String) = DeviceResult.Failed(reason)
}

/**
 * A focused field whose own label says it is for a password, a code or a card number. Compared
 * here, on the phone, against [RiskWords.VALUE]; the label is never sent to the model or logged,
 * and the result is only yes or no. The label is what both ways of reading the screen give for a
 * field: its hint (an empty field's shown hint included) and its content description. The field's
 * text is its content, not its label, and is not looked at. Pure (unit-tested).
 */
internal object SecretFields {
    fun looksSecret(item: ScreenItem): Boolean =
        listOfNotNull(item.hint, item.description).any { RiskWords.VALUE.match(it) != null }
}

/**
 * What a focused field is for ([PilotDevice.focusedFieldKind]), from what the device says of it:
 * its input type first (the URI variation is an address field, an e-mail variation never is),
 * else its own label (hint or content description) saying search, with no sign-in, e-mail, ID
 * or secret wording in it. A password field is never an address or search field. The label is
 * compared here only and never sent or logged. Pure (unit-tested).
 */
internal object FieldKinds {
    fun of(item: ScreenItem): FieldKind? = when {
        item.password -> FieldKind.OTHER
        item.input == FieldInput.EMAIL -> FieldKind.EMAIL
        item.input == FieldInput.ADDRESS -> FieldKind.ADDRESS
        labelSaysSearch(item) -> FieldKind.SEARCH
        item.input == FieldInput.OTHER -> FieldKind.OTHER
        else -> null
    }

    private fun labelSaysSearch(item: ScreenItem): Boolean {
        val labels = listOfNotNull(item.hint, item.description)
        return labels.any { SEARCH.match(it) != null } && labels.none {
            '@' in it || RiskWords.LOGIN.match(it) != null || RiskWords.VALUE.match(it) != null || RiskWords.IDENTITY.match(it) != null
        }
    }

    private val SEARCH = RiskWords(listOf("search(es|ing)?", "검색"))
}
