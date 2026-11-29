package app.tapir.agent.direct

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.TextView
import app.tapir.agent.direct.core.PauseReason
import kotlinx.coroutines.flow.StateFlow

/**
 * Size of Tapir's floating panel. The module sizes and places the window; what is drawn in
 * CAPSULE and CHAT is the host's panel view (it observes [PanelController.state]).
 */
enum class OverlayMode {
    /** Small status capsule (host content visible, not focusable). */
    CAPSULE,
    /** Compact chat panel; may take input focus so the user can type. */
    CHAT,
    /** Host content gone; only the stop control remains on screen. */
    HIDDEN,
}

data class OverlayState(
    /** The overlay windows exist (a session is open). */
    val shown: Boolean,
    val mode: OverlayMode,
    /** The panel window has (or is about to get) input focus: the user is typing in it. */
    val inputFocused: Boolean,
    /** Set while a session is paused, so the host UI can say why and offer to resume. */
    val pausedBecause: PauseReason?,
    /** The room the panel has on screen, for the host to keep its content within; null until known. */
    val room: PanelRoom? = null,
)

/**
 * Where the panel can be, in screen pixels: the screen's height, the system bars' insets at the
 * top and bottom, the keyboard's top edge while one is up (ours or the app's; null: none), and
 * the gap the module keeps below the panel ([margin]).
 */
data class PanelRoom(val screenHeight: Int, val topInset: Int, val bottomInset: Int, val keyboardTop: Int?, val margin: Int)

/** Handed to the host's panel view; main thread only. */
interface PanelController {
    val state: StateFlow<OverlayState>

    fun setMode(mode: OverlayMode)

    /**
     * Makes the panel window focusable so the user's keyboard can type into it (CHAT only).
     * The host calls it when the user presses its text field, and only then: the module never
     * does it for other touches on the panel (buttons must not take focus from the app).
     * While the panel has input focus the app underneath has lost window focus; see the report.
     */
    fun requestInputFocus()

    /** Gives window focus back to the app underneath (also done on Back, collapse and outside taps). */
    fun releaseInputFocus()

    /** Drags the panel by (dx, dy) screen pixels; it stays anchored to the bottom and on screen. */
    fun moveBy(dx: Int, dy: Int)

    /** Ends the session, as the stop control does. */
    fun stopSession()
}

/**
 * What the overlay looks like. The module owns the windows, their flags, focus, pass-through and
 * the stop behaviour; the host (designer) supplies the views. All calls on the main thread with
 * the accessibility service's context (use it, or a ContextThemeWrapper around it, for views).
 */
interface DirectOverlayContent {
    /**
     * Full-screen, never touchable, never focusable layer (the glowing border). Null for none.
     * Its window root carries the same owners as the panel's, so a ComposeView works here too.
     */
    fun createBorder(context: Context): View? = PlainOverlay.border(context)

    /**
     * The panel content, e.g. a ComposeView. Lifecycle, ViewModelStore and SavedStateRegistry
     * owners are installed on every overlay window's root, so ComposeView works without an Activity
     * (an OnBackPressedDispatcherOwner is not provided: Back while typing releases focus).
     * Shown in CAPSULE and CHAT, GONE in HIDDEN. Null: the panel is only the stop control.
     */
    fun createPanel(context: Context, controller: PanelController): View? = null

    /**
     * The stop affordance. The module wraps it and handles taps itself (one tap stops the
     * session), so it needs no listener; it stays visible in every mode.
     */
    fun createStopControl(context: Context): View = PlainOverlay.stopControl(context)

    /**
     * The live log: a few lines of what is happening, floating directly above the panel while
     * it is a capsule (shown in CAPSULE only, GONE in CHAT and HIDDEN). Its window is never
     * touchable or focusable, wraps its content, is centred on the screen directly above the
     * panel and moves up and down with it, and is hidden for every capture like the panel. The view sizes itself (wrap content;
     * draw nothing when there is nothing to say). Its window root carries the session's owners,
     * so a ComposeView works. Null: no log.
     */
    fun createLog(context: Context): View? = null

    /** Gravity of the stop control inside the panel window. */
    val stopControlGravity: Int get() = Gravity.TOP or Gravity.END

    val initialMode: OverlayMode get() = OverlayMode.CAPSULE

    /** Distance of the panel from the bottom (above the navigation bar), px. */
    fun bottomMarginPx(context: Context): Int = PlainOverlay.dp(context, 24)

    /** Called on every pause / resume / mode change. */
    fun onStateChanged(state: OverlayState, stopControl: View, border: View?) = PlainOverlay.onStateChanged(state, stopControl, border)
}

/** Deliberately plain defaults; the designer replaces them. */
object PlainOverlayContent : DirectOverlayContent

object PlainOverlay {
    fun dp(context: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()

    fun border(context: Context): View = View(context).apply {
        background = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(dp(context, 3), Color.rgb(255, 120, 0))
        }
    }

    fun stopControl(context: Context): View = TextView(context).apply {
        text = context.getString(R.string.tapir_direct_stop)
        setTextColor(Color.WHITE)
        textSize = 14f
        gravity = Gravity.CENTER
        minHeight = dp(context, 48)
        minWidth = dp(context, 72)
        setPadding(dp(context, 14), 0, dp(context, 14), 0)
        background = GradientDrawable().apply {
            setColor(Color.rgb(200, 30, 30))
            cornerRadius = dp(context, 24).toFloat()
        }
    }

    fun onStateChanged(state: OverlayState, stopControl: View, border: View?) {
        val paused = state.pausedBecause != null
        stopControl.alpha = if (paused) 0.7f else 1f
        border?.alpha = if (paused) 0.4f else 1f
    }
}
