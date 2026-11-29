package app.tapir.agent.direct

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.Settings
import app.tapir.agent.direct.core.DenyCategory
import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.core.SessionPhase
import app.tapir.agent.direct.core.StopReason
import app.tapir.agent.direct.core.TestTarget
import app.tapir.agent.direct.core.WindowKind
import app.tapir.agent.direct.internal.Engine
import app.tapir.agent.direct.model.IntRect
import kotlinx.coroutines.flow.StateFlow

/** Everything the UI needs to show about direct control. */
data class DirectState(
    /** Listed in Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES (the user turned it on). */
    val enabledInSettings: Boolean,
    /** The system has bound the service (it can act once a session is open). */
    val connected: Boolean,
    val session: SessionPhase,
    /** Why the most recent session ended. */
    val lastStop: StopReason?,
)

data class DirectConfig(
    /** Views for the border, panel and stop control. */
    val overlay: DirectOverlayContent = PlainOverlayContent,
    /** More packages the agent must never touch or read. */
    val extraDeniedPackages: Set<String> = emptySet(),
    /**
     * The host's own decision per package (true = the agent may not read or act in it now). Null:
     * the built-in list of sensitive system packages ([app.tapir.agent.direct.core.DenyList.standard])
     * applies. Set: only Tapir's own packages are refused by direct control itself and every
     * other package follows this function ([app.tapir.agent.direct.core.DenyList.hostDecides]).
     * Called often (every window of every check), possibly off the main thread: keep it cheap
     * and thread-safe.
     */
    val deniedByHost: ((packageName: String) -> Boolean)? = null,
    /**
     * Windows of the host's own package the agent may use anyway. Honoured only when the host app
     * is debuggable and only for the host's own package (lab builds); ignored otherwise.
     */
    val testTargets: Set<TestTarget> = emptySet(),
    /**
     * The host's option for small passive windows of denied packages (a wallet's handle on the
     * home screen; see [app.tapir.agent.direct.core.SmallWindows]): true = such a window does not
     * refuse the screen but is covered (never read, never a touch target, painted over in every
     * frame, listed in [CapturedFrame.covered]). Read at every screen check, possibly off the
     * main thread: keep it cheap and thread-safe. Default false: the module alone stays strict.
     */
    val coverSmallDeniedWindows: () -> Boolean = { false },
)

enum class TextMode {
    /** Replace the current selection, or append at the cursor / end. */
    INSERT,
    /** Replace the whole field content. */
    REPLACE,
}

enum class TextOutcome {
    /** The field now holds exactly the requested content. */
    APPLIED,
    /** The field accepted the text but changed it (length limit, formatting, filters). */
    APPLIED_CHANGED_BY_FIELD,
    /** Password field: accepted, not read back. */
    APPLIED_UNVERIFIED,
}

/**
 * The focused field as an edit planner sees it ([DirectSession.editFocusedText]): its text (""
 * while it shows its hint) and selection (-1: not reported). Holds the field's text: never log
 * it, never pass it on.
 */
class FieldContent(val text: String, val selectionStart: Int, val selectionEnd: Int) {
    override fun toString() = "FieldContent(${text.length} chars)"
}

/** What to write into the focused field: [text] (null: the text stays), then the selection [selectionStart]..[selectionEnd]. */
class FieldChange(val text: String?, val selectionStart: Int, val selectionEnd: Int) {
    override fun toString() = "FieldChange(text=${text?.length ?: "unchanged"}, selection=$selectionStart-$selectionEnd)"
}

/**
 * How [DirectSession.editFocusedText] went. [written]: false when the planner wrote nothing.
 * [exact]: the field holds exactly the planned text (false: it altered it). [selectionPlaced]:
 * the field took the planned cursor or selection (a selection-only change: and reports it back).
 */
data class FieldChangeOutcome(val written: Boolean, val exact: Boolean = true, val selectionPlaced: Boolean = true)

/** How an element operation was carried out. */
enum class ActionPath { NODE_ACTION, COORDINATE_GESTURE }

enum class ScrollDirection { UP, DOWN, LEFT, RIGHT }

enum class CaptureMode {
    /** API 34+: per-window capture composited without Tapir's windows (no flicker); else as below. */
    AUTO,
    /** Display capture with Tapir's overlay made transparent for the capture. */
    HIDE_OVERLAY,
}

enum class FrameMethod { WINDOW_COMPOSITE, DISPLAY_OVERLAY_HIDDEN, COALESCED }

/**
 * A frame for the model. Never contains Tapir's panel or border. [maskedRects] were painted
 * grey: the user's keyboard while they type in the panel, the panel itself if hiding it was not
 * confirmed in time, and the [covered] windows. Black areas are FLAG_SECURE content (expected)
 * or, for WINDOW_COMPOSITE, the wallpaper. The caller owns [bitmap].
 */
data class CapturedFrame(
    val bitmap: Bitmap,
    val method: FrameMethod,
    val maskedRects: List<IntRect>,
    /** Small windows of denied packages painted over in this frame (DirectConfig.coverSmallDeniedWindows). */
    val covered: List<CoveredWindow> = emptyList(),
)

/** A small window of a denied package that was covered: its package and screen bounds only. */
data class CoveredWindow(val packageName: String, val bounds: IntRect)

/** Window shape for diagnostics; no titles, no content. */
data class WindowSummary(
    val id: Int,
    val kind: WindowKind,
    val layer: Int,
    val bounds: IntRect,
    val packageName: String?,
    val active: Boolean,
    val focused: Boolean,
    /** Goes into the element list. */
    val readable: Boolean,
    val deniedCategory: DenyCategory?,
)

data class DirectDiagnostics(
    /** Our own ACTION_OUTSIDE events were seen carrying the accessibility-injection flag. */
    val injectedFlagTrusted: Boolean,
    /** Time from "make panel non-touchable" to dispatch of the last gesture, ms (-1: none yet). */
    val lastPassThroughSetupMillis: Long,
    /** How long the overlay was transparent for the last display capture, ms (-1: none yet). */
    val lastOverlayHiddenMillis: Long,
    val lastCaptureMethod: FrameMethod?,
    val deniedRuleCount: Int,
    val sensitiveHandlerCount: Int,
)

/**
 * Entry point for app code. The module never enables its own service: the user does that in
 * Settings ([openAccessibilitySettings]). Without an open session the service subscribes to no
 * events, reads nothing and does nothing.
 */
object DirectControl {
    val state: StateFlow<DirectState> get() = Engine.state

    /** The overlay's mode and focus; the host's panel UI renders from this. */
    val overlay: StateFlow<OverlayState> get() = Engine.overlayState

    /** Call once (e.g. in Application.onCreate). Takes effect for the next session. */
    fun configure(context: Context, config: DirectConfig = DirectConfig()) = Engine.configure(context, config)

    fun serviceComponent(context: Context) = ComponentName(context.packageName, DirectAccessibilityService::class.java.name)

    fun isEnabledInSettings(context: Context): Boolean = Engine.isEnabledInSettings(context)

    /**
     * Opens the system Accessibility settings, asking Settings to highlight this service (an
     * undocumented hint that is ignored where unsupported). Returns false if no settings
     * activity could be started. The user enables the service themselves.
     */
    fun openAccessibilitySettings(context: Context): Boolean {
        val key = serviceComponent(context).flattenToString()
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .putExtra(":settings:fragment_args_key", key)
            .putExtra(":settings:show_fragment_args", Bundle().apply { putString(":settings:fragment_args_key", key) })
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    /**
     * Opens a session: shows the overlay and starts accepting operations. Refused if the service
     * is not connected, a session is already open, the screen is off or the keyguard is showing.
     * Must be called while the user is not mid-touch (e.g. after their "start" tap has lifted).
     */
    suspend fun openSession(): DirectResult<DirectSession> = when (val r = Engine.openSession()) {
        is DirectResult.Ok -> DirectResult.Ok(DirectSession(r.value))
        is DirectResult.Refused -> r
        is DirectResult.Failed -> r
    }

    /** Switches the panel size (main thread or any; applied on main). */
    fun setOverlayMode(mode: OverlayMode) = Engine.withOverlay { it.setMode(mode) }

    fun releasePanelFocus() = Engine.withOverlay { it.releaseInputFocus() }

    fun diagnostics(): DirectDiagnostics = Engine.diagnostics()
}
