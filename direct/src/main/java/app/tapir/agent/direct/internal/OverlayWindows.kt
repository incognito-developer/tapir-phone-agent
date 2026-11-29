package app.tapir.agent.direct.internal

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Choreographer
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
import android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
import android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
import android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
import android.view.WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
import android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
import android.widget.FrameLayout
import app.tapir.agent.direct.DirectOverlayContent
import app.tapir.agent.direct.OverlayMode
import app.tapir.agent.direct.OverlayState
import app.tapir.agent.direct.PanelRoom
import app.tapir.agent.direct.PanelController
import app.tapir.agent.direct.PlainOverlay
import app.tapir.agent.direct.core.OverlayCapture
import app.tapir.agent.direct.core.OverlayGeometry
import app.tapir.agent.direct.core.OverlayPart
import app.tapir.agent.direct.core.PanelPlacement
import app.tapir.agent.direct.core.PauseReason
import app.tapir.agent.direct.model.IntRect
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Tapir's overlay windows for one session (three, four with the host's live log), all TYPE_ACCESSIBILITY_OVERLAY (the only overlay
 * type an accessibility service gets without SYSTEM_ALERT_WINDOW; the platform treats it as a
 * trusted overlay, so touches passing through it are neither blocked by the Android 12+ untrusted
 * touch-occlusion rule nor flagged as obscured, whatever its opacity - verify on device).
 * Added in this order (later = higher z):
 *
 *  1. Watcher: 1x1 px at the display's top-left corner (inside the rounded corner), touchable,
 *     FLAG_WATCH_OUTSIDE_TOUCH: receives ACTION_OUTSIDE for every touch-down on windows below it.
 *     Never made non-touchable, so user touches are observed even while a gesture passes through.
 *  2. Border: full screen, FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE, purely visual.
 *  3. Panel: capsule / chat / stop-only, anchored bottom-center, draggable. Touchable;
 *     FLAG_NOT_FOCUSABLE except while the user types in it (only the host's text field asks
 *     for focus, see [PanelController.requestInputFocus]); FLAG_NOT_TOUCH_MODAL so touches
 *     outside it go to the app. Made FLAG_NOT_TOUCHABLE for exactly the duration of each
 *     dispatched gesture ([setPassThrough]), so the agent's gestures land on the app beneath.
 *     Kept above the keyboard ([PanelPlacement]).
 *  4. Live log (only if the host supplies one): wrap-content, FLAG_NOT_TOUCHABLE |
 *     FLAG_NOT_FOCUSABLE always, centred on the screen like subtitles, directly above the panel
 *     and moving up and down with it; shown in CAPSULE only. Overlay windows are ignored by the deny, target and small-window
 *     checks and never captured, and like panel and border it is made transparent for display
 *     captures ([OverlayCapture]).
 *
 * Every window root gets the session's view-tree owners ([OverlayOwners]) before it is added:
 * Compose creates a window's recomposer from the window's root view and looks the lifecycle
 * owner up from there (upwards only), so owners on a child view are not enough - that crashed
 * the border window ("ViewTreeLifecycleOwner not found from FrameLayout").
 *
 * Main thread only. Every window is removed by [remove]; nothing outlives the session.
 */
internal class OverlayWindows(
    private val service: AccessibilityService,
    private val content: DirectOverlayContent,
    private val callbacks: Callbacks,
    private val stateFlow: StateFlow<OverlayState>,
) : PanelController {

    interface Callbacks {
        fun onOutsideTouch(eventTime: Long, injected: Boolean)
        fun onPanelDown(eventTime: Long)
        /** [released]: lost because Tapir let go of it ([releaseInputFocus]), not because the user moved it. */
        fun onPanelFocusChanged(focused: Boolean, released: Boolean)
        fun onStopTapped()
        fun onGeometryChanged(geometry: OverlayGeometry)
        fun onOverlayState(mode: OverlayMode, inputFocused: Boolean, room: PanelRoom?)
    }

    private val wm = service.getSystemService(WindowManager::class.java)
    private val owners = OverlayOwners()

    private val watcher = WatcherView(service)
    private val borderRoot = FrameLayout(service)
    private val panelRoot = PanelRoot(service)
    private val stopFrame = StopFrame(service)
    private val logRoot = FrameLayout(service)
    private var border: View? = null
    private var logContent: View? = null
    private var panelContent: View? = null
    private var stopControl: View? = null

    private val watcherLp = baseParams(1, 1, FLAG_NOT_FOCUSABLE or FLAG_NOT_TOUCH_MODAL or FLAG_WATCH_OUTSIDE_TOUCH or
        FLAG_LAYOUT_IN_SCREEN or FLAG_LAYOUT_NO_LIMITS).apply {
        gravity = Gravity.TOP or Gravity.START
        title = "TapirDirectWatcher"
    }
    private val borderLp = baseParams(MATCH, MATCH, FLAG_NOT_FOCUSABLE or FLAG_NOT_TOUCHABLE or
        FLAG_LAYOUT_IN_SCREEN or FLAG_LAYOUT_NO_LIMITS).apply { title = "TapirDirectBorder" }
    private val panelLp = baseParams(WRAP, WRAP, 0).apply {
        gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        fitInsetsTypes = WindowInsets.Type.systemBars()
        softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        title = "TapirDirectPanel"
    }
    private val logLp = baseParams(WRAP, WRAP, FLAG_NOT_FOCUSABLE or FLAG_NOT_TOUCHABLE or
        FLAG_LAYOUT_IN_SCREEN or FLAG_LAYOUT_NO_LIMITS).apply {
        gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        title = "TapirDirectLog"
    }

    private var added = false
    private var removed = false
    private var mode = content.initialMode
    private var wantsFocus = false
    private var windowFocused = false
    private var passThrough = false
    /** The host's own screen is in front: nothing of the overlay shows or takes touches ([setConcealed]). */
    private var concealed = false
    private var dragX = 0
    private var dragY = 0
    /** The IME inset above the panel frame's bottom, from the window insets (second source). */
    private var insetLift = 0
    /** The keyboard's top edge on screen, from the accessibility window list (first source). */
    private var imeTop: Int? = null
    private var lastPlacement: PanelPlacement.Placement? = null
    private var lastPanelHeight = 0
    private var lastPanelWidth = 0
    private val bottomMargin = content.bottomMarginPx(service)
    private val logGap = PlainOverlay.dp(service, 6)

    override val state: StateFlow<OverlayState> get() = stateFlow

    /** Every view this class may add to the window manager, in z order (bottom first). */
    private val roots: List<View> get() = listOf(watcher, borderRoot, panelRoot, logRoot)
    private val addedRoots = ArrayList<View>()

    /** Adds the windows. Throws if the window manager refuses (the session must then not run). */
    fun show() {
        check(!removed)
        // Before any content is added or attached: lifecycle CREATED now, RESUMED once added.
        roots.forEach(owners::installOn)
        border = content.createBorder(service)?.also { borderRoot.addView(it, FrameLayout.LayoutParams(MATCH, MATCH)) }
        val stop = content.createStopControl(service)
        stopControl = stop
        stopFrame.addView(stop, FrameLayout.LayoutParams(WRAP, WRAP))
        panelContent = content.createPanel(service, this)?.also {
            panelRoot.addView(it, FrameLayout.LayoutParams(WRAP, WRAP))
        }
        panelRoot.addView(stopFrame, FrameLayout.LayoutParams(WRAP, WRAP, content.stopControlGravity))
        logContent = content.createLog(service)?.also { logRoot.addView(it, FrameLayout.LayoutParams(WRAP, WRAP)) }
        applyMode()
        panelLp.flags = panelFlags()
        panelLp.y = bottomMargin

        try {
            val windows = listOf(watcher to watcherLp, borderRoot to borderLp, panelRoot to panelLp) +
                if (logContent != null) listOf(logRoot to logLp) else emptyList()
            for ((root, lp) in windows) {
                wm.addView(root, lp)
                addedRoots += root
                added = true
            }
        } catch (e: RuntimeException) {
            remove()
            throw e
        }
        owners.resume()
        panelRoot.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            // A taller or shorter panel (capsule <-> chat) needs a new place above the keyboard.
            if (panelRoot.height != lastPanelHeight || panelRoot.width != lastPanelWidth) {
                lastPanelHeight = panelRoot.height
                lastPanelWidth = panelRoot.width
                updatePanel()
            } else {
                publishGeometry()
            }
        }
        watcher.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> publishGeometry() }
        logRoot.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> publishGeometry() }
        panelRoot.setOnApplyWindowInsetsListener { v, insets -> onInsets(insets); v.onApplyWindowInsets(insets) }
        publishState()
    }

    /** Suspends until the panel and border have drawn once (the user can see the session). */
    suspend fun awaitShown(timeoutMillis: Long): Boolean =
        withTimeoutOrNull(timeoutMillis) { awaitCommit(listOfNotNull(panelRoot, borderRoot)); true } ?: false

    // ---- PanelController ------------------------------------------------------------------

    override fun setMode(mode: OverlayMode) {
        if (removed || this.mode == mode) return
        this.mode = mode
        if (mode != OverlayMode.CHAT) wantsFocus = false
        applyMode()
        updatePanel()
        publishState()
    }

    override fun requestInputFocus() {
        if (removed || mode != OverlayMode.CHAT || wantsFocus) return
        wantsFocus = true
        updatePanel()
        publishState()
    }

    override fun releaseInputFocus() {
        if (removed || !wantsFocus) return
        wantsFocus = false
        insetLift = 0
        updatePanel()
        publishState()
    }

    override fun moveBy(dx: Int, dy: Int) {
        if (removed) return
        val size = Engine.screenSizeOrNull(service)
        dragX += dx
        dragY -= dy // gravity BOTTOM: y grows upwards
        if (size != null) {
            val halfW = size.width / 2
            dragX = dragX.coerceIn(-halfW, halfW)
            dragY = dragY.coerceIn(-bottomMargin, (size.height - panelRoot.height - bottomMargin).coerceAtLeast(0))
        }
        updatePanel()
    }

    override fun stopSession() = callbacks.onStopTapped()

    // ---- engine hooks ---------------------------------------------------------------------

    /**
     * Makes the panel non-touchable (on = true) and suspends until that is in effect, or restores
     * it. The platform gives no callback for "the input system has the new window flags": the
     * flag change is sent with the next relayout, which is followed by a frame commit, then the
     * window manager pushes input-window info with its next transaction. We wait for the commit
     * plus two vsyncs. False if that did not happen within [timeoutMillis].
     */
    suspend fun setPassThrough(on: Boolean, timeoutMillis: Long = 250): Boolean {
        if (removed) return !on
        if (passThrough == on) return true
        passThrough = on
        updatePanel()
        if (!on) return true
        return withTimeoutOrNull(timeoutMillis) { awaitCommit(listOf(panelRoot)); true } ?: false
    }

    /** Restores touchability immediately (gesture callbacks; not suspending). */
    fun endPassThrough() {
        if (removed || !passThrough) return
        passThrough = false
        updatePanel()
    }

    /**
     * Makes panel and border fully transparent and suspends until a frame without them has been
     * committed plus two vsyncs (false if not confirmed within [timeoutMillis]). The windows stay attached,
     * keep focus and keep handling touches (the stop control works while invisible).
     */
    suspend fun setHiddenForCapture(timeoutMillis: Long = 200): Boolean {
        if (removed) return true
        val views = OverlayCapture.HIDDEN.map(::viewOf)
        views.forEach { it.alpha = 0f }
        // A window that draws nothing (the live log while it is gone or empty) commits no frame.
        val drawing = views.filter { it === panelRoot || it === borderRoot || draws(it) }
        return withTimeoutOrNull(timeoutMillis) { awaitCommit(drawing); true } ?: false
    }

    /** Undoes [setHiddenForCapture]; not suspending, so it also runs from cancelled callers. */
    fun restoreAfterCapture() {
        OverlayCapture.HIDDEN.forEach { viewOf(it).alpha = 1f }
    }

    private fun viewOf(part: OverlayPart): View = when (part) {
        OverlayPart.BORDER -> borderRoot
        OverlayPart.PANEL -> panelRoot
        OverlayPart.LOG -> logRoot
    }

    private fun draws(v: View) = v.isAttachedToWindow && v.visibility == View.VISIBLE && v.width > 0 && v.height > 0

    /**
     * The keyboard's top edge on screen from the accessibility window list (already checked for
     * plausibility, see [PanelPlacement.imeTop]); null: no keyboard window, or none believable.
     */
    fun onKeyboardWindow(top: Int?) {
        if (removed || imeTop == top) return
        imeTop = top
        updatePanel()
        publishState()
    }

    /**
     * Hides border, panel and log (INVISIBLE: they keep their size and place) and makes the panel
     * window non-touchable and non-focusable while [on]; the watcher stays as it is. Restores
     * them after. Main thread.
     */
    fun setConcealed(on: Boolean) {
        if (removed || concealed == on) return
        concealed = on
        if (on) wantsFocus = false
        val shown = if (on) View.INVISIBLE else View.VISIBLE
        borderRoot.visibility = shown
        panelRoot.visibility = shown
        applyMode()
        updatePanel()
        publishState()
        DLog.i("overlay ${if (on) "concealed" else "shown again"}")
    }

    fun onSessionState(pausedBecause: PauseReason?) {
        if (removed) return
        // Paused, the panel takes the user's touches whatever a gesture's callback still does.
        if (pausedBecause != null) endPassThrough()
        val stop = stopControl ?: return
        content.onStateChanged(stateFlow.value.copy(pausedBecause = pausedBecause), stop, border)
    }

    fun remove() {
        if (removed) return
        removed = true
        for (v in roots.asReversed()) {
            if (v.isAttachedToWindow || v in addedRoots) runCatching { wm.removeViewImmediate(v) }
        }
        owners.destroy()
        callbacks.onGeometryChanged(OverlayGeometry.NONE)
    }

    // ---- internals ------------------------------------------------------------------------

    private fun panelFlags(): Int {
        var f = FLAG_NOT_TOUCH_MODAL
        if (!wantsFocus || concealed) f = f or FLAG_NOT_FOCUSABLE
        if (passThrough || concealed) f = f or FLAG_NOT_TOUCHABLE
        return f
    }

    private fun applyMode() {
        panelContent?.visibility = if (mode == OverlayMode.HIDDEN) View.GONE else View.VISIBLE
        // The log only beside the capsule: the chat shows the messages itself.
        logRoot.visibility = when {
            mode != OverlayMode.CAPSULE -> View.GONE
            concealed -> View.INVISIBLE
            else -> View.VISIBLE
        }
    }

    private fun updatePanel() {
        if (removed) return
        panelLp.flags = panelFlags()
        panelLp.x = dragX
        panelLp.y = placePanel()
        if (panelRoot.isAttachedToWindow) runCatching { wm.updateViewLayout(panelRoot, panelLp) }
        placeLog()
        publishGeometry()
    }

    /** The live log centred on the screen, directly above the panel. */
    private fun placeLog() {
        if (logRoot !in addedRoots || !logRoot.isAttachedToWindow) return
        val y = PanelPlacement.logY(barInsets(), panelRoot.height, panelLp.y, logGap)
        if (logLp.y == y) return
        logLp.y = y
        runCatching { wm.updateViewLayout(logRoot, logLp) }
    }

    /**
     * The panel's y: the user's drag offset, and with a keyboard on screen (ours or the app's)
     * at least above it, by the keyboard window's top edge or the IME inset, whichever says more.
     */
    private fun placePanel(): Int {
        val screen = Engine.screenSizeOrNull(service) ?: return bottomMargin + dragY + insetLift
        val p = PanelPlacement.place(
            screenHeight = screen.height,
            insets = barInsets(),
            imeTop = imeTop,
            insetLift = insetLift,
            panelHeight = panelRoot.height,
            margin = bottomMargin,
            dragY = dragY,
        )
        val last = lastPlacement
        if (last == null || last.source != p.source || (p.source != PanelPlacement.Source.NONE && last.y != p.y)) {
            // Numbers only. Without a keyboard the drag moves y all the time; that is not logged.
            DLog.i("panel lift: source=${p.source.name.lowercase()} imeTop=${imeTop ?: "-"} inset=$insetLift y=${p.y} (was ${last?.y ?: "-"}) panel=${panelRoot.height} screen=${screen.height}")
        }
        lastPlacement = p
        return p.y
    }

    /**
     * The system bars' insets the panel window's frame leaves out (its fitInsetsTypes). Read off
     * the full-screen border window (the panel's own insets are relative to that smaller frame,
     * so they read 0), else off the window metrics.
     */
    private fun barInsets(): PanelPlacement.Insets {
        val i = borderRoot.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars())
            ?: runCatching { wm.currentWindowMetrics.windowInsets.getInsets(WindowInsets.Type.systemBars()) }.getOrNull()
            ?: return PanelPlacement.Insets.NONE
        return PanelPlacement.Insets(i.left, i.top, i.right, i.bottom)
    }

    private fun onInsets(insets: WindowInsets) {
        // Second source for the keyboard: the IME inset, if the platform gives this accessibility
        // overlay one (not confirmed on device; the window list is the first source). The panel's
        // frame already leaves the navigation bar out, which the IME inset includes.
        val ime = insets.getInsets(WindowInsets.Type.ime()).bottom
        val nav = insets.getInsets(WindowInsets.Type.navigationBars()).bottom
        val lift = if (insets.isVisible(WindowInsets.Type.ime())) (ime - nav).coerceAtLeast(0) else 0
        if (lift != insetLift) {
            insetLift = lift
            updatePanel()
        }
        // Also on rotation and bar changes (the state is only published when it differs).
        publishState()
    }

    /** The room the panel has now (see [PanelRoom]); the keyboard by whichever source says it is higher. */
    private fun room(): PanelRoom? {
        val screen = Engine.screenSizeOrNull(service) ?: return null
        val bars = barInsets()
        val byInsets = insetLift.takeIf { it > 0 }?.let { screen.height - bars.bottom - it }
        val keyboardTop = listOfNotNull(imeTop, byInsets).minOrNull()
        return PanelRoom(screen.height, bars.top, bars.bottom, keyboardTop, bottomMargin)
    }

    private fun publishState() {
        callbacks.onOverlayState(mode, wantsFocus || windowFocused, room())
        stopControl?.let { content.onStateChanged(stateFlow.value, it, border) }
    }

    private fun publishGeometry() {
        if (removed) return
        callbacks.onGeometryChanged(
            OverlayGeometry(
                panelBounds = screenRect(panelRoot),
                panelInputFocused = wantsFocus || windowFocused,
                watcherBounds = screenRect(watcher) ?: IntRect(0, 0, 1, 1),
                logBounds = if (logRoot.visibility == View.VISIBLE) screenRect(logRoot) else null,
            ),
        )
    }

    private fun screenRect(v: View): IntRect? {
        if (!v.isAttachedToWindow || v.width == 0 || v.height == 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return IntRect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    private suspend fun awaitCommit(views: List<View>) {
        for (v in views) {
            suspendCancellableCoroutine { c ->
                v.viewTreeObserver.registerFrameCommitCallback { if (c.isActive) c.resume(Unit) }
                v.invalidate()
            }
        }
        repeat(2) { awaitVsync() }
    }

    private suspend fun awaitVsync() = suspendCancellableCoroutine { c ->
        Choreographer.getInstance().postFrameCallback { if (c.isActive) c.resume(Unit) }
    }

    private fun baseParams(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(
        w, h, TYPE_ACCESSIBILITY_OVERLAY, flags, PixelFormat.TRANSLUCENT,
    ).apply {
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        fitInsetsTypes = 0
    }

    // ---- views ----------------------------------------------------------------------------

    /** Sees ACTION_OUTSIDE for touches elsewhere; a direct touch on its pixel counts the same. */
    private inner class WatcherView(context: Context) : View(context) {
        init { setBackgroundColor(Color.TRANSPARENT) }

        @SuppressLint("ClickableViewAccessibility")
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            val a = event.actionMasked
            if (a == MotionEvent.ACTION_OUTSIDE || a == MotionEvent.ACTION_DOWN) {
                callbacks.onOutsideTouch(event.eventTime, (event.flags and FLAG_IS_ACCESSIBILITY_EVENT) != 0)
            }
            return true
        }
    }

    /**
     * The panel window's root: reports its own touches, focus and Back; hosts content + stop.
     * A touch never makes the panel focusable by itself: only the host's text field asks for
     * that ([requestInputFocus]), so buttons, the handle and scrolling neither take window focus
     * nor close the app's keyboard.
     */
    private inner class PanelRoot(context: Context) : FrameLayout(context) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) callbacks.onPanelDown(event.eventTime)
            return super.dispatchTouchEvent(event)
        }

        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            windowFocused = hasWindowFocus
            // Still wanted: the focus went to another window (the user tapped the app, or an
            // activity started); do not take it back. Not wanted any more: Tapir let go of it.
            val released = !hasWindowFocus && !wantsFocus
            if (!hasWindowFocus && wantsFocus) releaseInputFocus() else publishState()
            callbacks.onPanelFocusChanged(hasWindowFocus, released)
            publishGeometry()
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (super.dispatchKeyEvent(event)) return true
                if (event.action == KeyEvent.ACTION_UP) releaseInputFocus()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
    }

    /** Wraps the stop view: takes every touch inside it; a click (also via accessibility) stops. */
    private inner class StopFrame(context: Context) : FrameLayout(context) {
        init {
            isClickable = true
            contentDescription = context.getString(app.tapir.agent.direct.R.string.tapir_direct_stop)
            setOnClickListener { callbacks.onStopTapped() }
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = true
    }

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        /** MotionEvent.FLAG_IS_ACCESSIBILITY_EVENT (hidden, @TestApi): input injected by an accessibility service. */
        const val FLAG_IS_ACCESSIBILITY_EVENT = 0x800
    }
}
