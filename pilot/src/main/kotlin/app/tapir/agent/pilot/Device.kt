package app.tapir.agent.pilot

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The agent screen (a virtual display or the real screen) as `:pilot` uses it. Coordinates are
 * screen pixels (0..[ScreenSize.width], 0..[ScreenSize.height]). No call throws for an expected
 * outcome. Implementations open the screen lazily on the first action if they need to.
 */
interface Device {
    /** Null when there is no agent screen. */
    suspend fun screenSize(): ScreenSize?

    /** The screen as it is now, never downscaled by `:pilot`. */
    suspend fun capture(): Capture

    suspend fun tap(x: Float, y: Float): DeviceResult
    suspend fun longPress(x: Float, y: Float): DeviceResult
    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long): DeviceResult

    /**
     * Types into the focused field: at the cursor, replacing selected text; with [replace], the
     * field's whole content becomes [text] (empty: the field is cleared).
     */
    suspend fun typeText(text: String, replace: Boolean = false): DeviceResult

    /**
     * Edits the focused field's text where the field is. Nothing of the field's text comes back:
     * the result says only done, not found, how many matches, not supported here, or refused.
     */
    suspend fun editText(edit: TextEditRequest): DeviceResult = DeviceResult.Failed("Editing text is not available here.")

    /** Presses Enter on the focused field (its editor action: search, go, send, done). */
    suspend fun pressEnter(): DeviceResult
    suspend fun back(): DeviceResult
    suspend fun home(): DeviceResult

    /**
     * Why this screen has no home screen to go to (Tapir's virtual screen), as a short English
     * sentence for the model; null when [home] works here. Read at the start of every run: while
     * it is non-null, home is left out of the tools and the rules for that run. A home call the
     * model makes anyway is answered with it, not run, and [home] is not called. Default: null.
     */
    fun noHomeScreen(): String? = null

    suspend fun openApp(packageName: String): DeviceResult

    /**
     * Closes [packageName]'s tasks on the phone's own screen (like swiping them away in Recents;
     * nothing is force-stopped), after [openApp] answered [DeviceResult.OpenOnPhoneScreen].
     * `:pilot` calls it only after the user agreed, each time. Never for Tapir itself.
     */
    suspend fun closeOnPhoneScreen(packageName: String): DeviceResult = DeviceResult.Failed("That is not available here.")

    /** Apps with a launcher entry. */
    suspend fun launchableApps(): List<LaunchableApp>

    /** Package in the foreground of the agent screen; null when unknown. */
    suspend fun foregroundApp(): String?

    /**
     * True while the user drives the agent screen (took it over, or direct control is paused for
     * them). While it is true `:pilot` captures nothing, calls no Brain and acts on nothing.
     */
    val userInControl: StateFlow<Boolean>

    /**
     * True while the user really drives the screen (took it over, or direct control is paused for
     * them), as opposed to only being busy in Tapir's own panel, which [userInControl] includes.
     * By default the same as [userInControl] (then nothing counts as panel-only).
     */
    val userDriving: StateFlow<Boolean> get() = userInControl

    /**
     * True while Tapir's own screen is in front and holds the task for that (direct control; then
     * [userInControl] is true too): the user reads or writes in Tapir's chat. `:pilot` may still
     * answer the user from the latest screenshot then (it says that is the screen from before),
     * but it runs no screen action: it asks to go back first ([requestReturn]). Default: never.
     */
    val screenAway: StateFlow<Boolean> get() = NEVER_AWAY

    /**
     * Back from Tapir's own screen to the app that was in front when it came forward ([screenAway]);
     * [userInControl] turns false once that app is in front again. Idempotent. Default: nothing.
     */
    fun requestReturn() {}

    /**
     * What the focused input field is for, as the device itself says it: read only when typing
     * or editing is worded as part of a sign-in ([SecretSteps]). Null when not known (no screen
     * reading, not exactly one focused field, or a field that does not say). Default: null.
     */
    suspend fun focusedFieldKind(): FieldKind? = null
}

/** The focused field's kind ([Device.focusedFieldKind]). */
enum class FieldKind {
    /** An address field (a browser's address bar, a URL field): its input type says URI. */
    ADDRESS,

    /** A search field: its own label (hint or description) says search, and nothing about signing in. */
    SEARCH,

    /** An e-mail address field (its input type says so). Never an address field. */
    EMAIL,

    /** Any other field whose kind is known. */
    OTHER,
}

private val NEVER_AWAY: StateFlow<Boolean> = MutableStateFlow(false)

/**
 * An edit of the focused field's text ([Device.editText]); it carries only what the model wrote.
 * Like type_text's text, that is never logged: toString() prints lengths.
 */
sealed interface TextEditRequest {
    /** Replace [find] with [replaceWith] (empty: delete it). */
    data class Replace(val find: String, val replaceWith: String, val occurrence: Occurrence) : TextEditRequest {
        override fun toString() = "Replace(find=${find.length} chars, with=${replaceWith.length} chars, $occurrence)"
    }

    /** Select the whole text, so that the next type_text replaces it. */
    data object SelectAll : TextEditRequest

    /** [count] applies to LEFT and RIGHT. */
    data class MoveCursor(val to: CursorTarget, val count: Int) : TextEditRequest

    /** [count] characters before the cursor, or the selection if there is one. */
    data class Delete(val count: Int) : TextEditRequest
}

/** Which match of [TextEditRequest.Replace.find]. */
sealed interface Occurrence {
    /** It must match exactly one place. */
    data object Only : Occurrence
    data object All : Occurrence

    /** 1-based. */
    data class Nth(val n: Int) : Occurrence
}

enum class CursorTarget { START, END, LEFT, RIGHT }

data class ScreenSize(val width: Int, val height: Int)

/**
 * Why the agent can neither see nor act on the screen: something on it that Tapir may not read.
 * Not a pause; it lasts until the screen changes.
 */
sealed interface ScreenBlock {
    /** See [Capture.Forbidden]. */
    data class ForbiddenApp(val app: AppRef?, val smallWindow: Boolean = false) : ScreenBlock

    /** A window whose app cannot be identified ([Capture.Unidentified]). */
    data object Unidentified : ScreenBlock

    /** The app protects this screen from capture ([Capture.Secure]). */
    data object Protected : ScreenBlock

    companion object {
        /** The block a capture shows; null for a frame or an empty screen; [Capture.UserInControl] and [Capture.ScreenGone] say nothing. */
        fun of(c: Capture): ScreenBlock? = when (c) {
            is Capture.Forbidden -> ForbiddenApp(c.app, c.smallWindow)
            Capture.Unidentified -> Unidentified
            Capture.Secure -> Protected
            is Capture.Frame, Capture.Empty, Capture.UserInControl, Capture.ScreenGone -> null
        }
    }
}

data class LaunchableApp(val packageName: String, val label: String)

/** An encoded image (PNG, JPEG, ...) with its pixel size. */
class Screenshot(val bytes: ByteArray, val mediaType: String, val width: Int, val height: Int) {
    override fun toString(): String = "Screenshot($mediaType, ${width}x$height, ${bytes.size} bytes)"
}

sealed interface Capture {
    /**
     * [covered]: apps whose small windows (a handle, a floating button) were painted over in
     * [screenshot] because Tapir may not use them; the model is told not to touch there.
     */
    data class Frame(val screenshot: Screenshot, val covered: List<AppRef> = emptyList()) : Capture

    /** The frame is black: the app protects this screen from capture (FLAG_SECURE). */
    data object Secure : Capture

    /**
     * Nothing was captured: a window of [app], which is set to Forbidden for Tapir, is on the
     * screen (null: which app is not known). [smallWindow]: it is only a small passive window
     * (a handle, a floating button) that the integrator's option could cover; the option is off.
     */
    data class Forbidden(val app: AppRef?, val smallWindow: Boolean = false) : Capture

    /**
     * Nothing was captured: a window whose app cannot be identified is in front (often one that
     * is still opening or closing). Fails closed like [Secure], but says what happened.
     */
    data object Unidentified : Capture

    data object UserInControl : Capture

    /**
     * The agent screen is there but shows nothing: no app is open on it (a fresh virtual screen,
     * or one reopened after an interruption). A normal state, not a failure.
     */
    data object Empty : Capture

    /** There is no agent screen (any more). */
    data object ScreenGone : Capture
}

sealed interface DeviceResult {
    data object Done : DeviceResult

    /** Done; [note] is a short English sentence for the model about the result (never shown to the user). */
    data class Noted(val note: String) : DeviceResult

    /** Not done; [reason] is a short English sentence for the model (never shown to the user). */
    data class Failed(val reason: String) : DeviceResult

    /**
     * Not done: the focused field is a password field, or looks like one for a password, code or
     * card number. [reason] is a short English sentence for the model; it names a kind of field
     * only, never what the field says.
     */
    data class SecretField(val reason: String) : DeviceResult

    data object UserInControl : DeviceResult
    data object ScreenGone : DeviceResult

    /**
     * [Device.openApp] only: not opened, because the app is open on the phone's own screen and
     * opening it on the agent screen would pull the user's task over. [visibleNow]: it is what
     * the phone's screen shows right now (null: not known).
     */
    data class OpenOnPhoneScreen(val visibleNow: Boolean?) : DeviceResult
}
