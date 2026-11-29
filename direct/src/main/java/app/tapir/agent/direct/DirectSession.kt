package app.tapir.agent.direct

import android.accessibilityservice.AccessibilityService
import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.core.GesturePlan
import app.tapir.agent.direct.core.PauseReason
import app.tapir.agent.direct.core.Refusal
import app.tapir.agent.direct.core.StopReason
import app.tapir.agent.direct.internal.Engine
import app.tapir.agent.direct.model.GestureStroke
import app.tapir.agent.direct.model.ScreenSize
import app.tapir.agent.direct.model.ScreenSnapshot
import kotlinx.coroutines.flow.StateFlow

/**
 * One period of direct control, opened by [DirectControl.openSession] and ended by [close], the
 * user's stop tap, or the service going away. Paused by a user touch outside Tapir's panel, screen
 * off, keyguard, service interruption or [pause]; only [resume] continues.
 *
 * Every operation returns a typed result: Refused when the module will not do it (no session,
 * paused, a denied app is on screen, ...), Failed when it was attempted and did not work.
 * Suspend functions may be called from any thread; they are serialised. Coordinates are screen
 * pixels of the default display in its current rotation.
 *
 * Paths: tap/longPress/swipe/gesture are coordinate gestures (Tapir's panel lets them pass
 * through). The element operations use accessibility node actions when the element offers them
 * and fall back to a gesture at the element's center otherwise (reported as [ActionPath]).
 * Text always goes through ACTION_SET_TEXT. back/home/recents are global actions, launchApp an
 * intent.
 */
class DirectSession internal constructor(val id: Long) {
    /** False once the session ended (the AgentSurface "alive" equivalent). */
    val alive: StateFlow<Boolean> = Engine.aliveFlow(id)

    /** Current screen size, or null if the service is gone. */
    fun screenSize(): ScreenSize? = Engine.screenSize()

    suspend fun launchApp(packageName: String): DirectResult<Unit> = Engine.launchApp(id, packageName)

    suspend fun tap(x: Float, y: Float, holdMillis: Long = 50): DirectResult<Unit> = Engine.gesture(id, GesturePlan.tap(x, y, holdMillis))

    suspend fun longPress(x: Float, y: Float, holdMillis: Long = 800): DirectResult<Unit> = Engine.gesture(id, GesturePlan.tap(x, y, holdMillis))

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long = 300): DirectResult<Unit> =
        Engine.gesture(id, GesturePlan.swipe(x1, y1, x2, y2, durationMillis))

    /** Up to 10 strokes, each with its own start offset and duration, at most 30 s in total. */
    suspend fun gesture(strokes: List<GestureStroke>): DirectResult<Unit> = Engine.gesture(id, strokes)

    suspend fun back(): DirectResult<Unit> = Engine.globalAction(id, AccessibilityService.GLOBAL_ACTION_BACK)
    suspend fun home(): DirectResult<Unit> = Engine.globalAction(id, AccessibilityService.GLOBAL_ACTION_HOME)
    suspend fun recents(): DirectResult<Unit> = Engine.globalAction(id, AccessibilityService.GLOBAL_ACTION_RECENTS)

    /** Into the field that has input focus in the app (not Tapir's panel). See TextMode. */
    suspend fun enterText(text: String, mode: TextMode = TextMode.INSERT): DirectResult<TextOutcome> = Engine.enterText(id, text, mode)

    /**
     * Edits the text of the field that has input focus in the app in place: [plan] (run on the
     * module's worker thread) sees the field's content and returns the change, or null for none.
     * The content goes nowhere else. See [FieldChangeRun][app.tapir.agent.direct.core.FieldChangeRun].
     */
    suspend fun editFocusedText(plan: (FieldContent) -> FieldChange?): DirectResult<FieldChangeOutcome> = Engine.editFocusedText(id, plan)

    /**
     * Enter on the field that has input focus in the app: its editor action (search, go, send,
     * done) through ACTION_IME_ENTER. Refused with NoFocusedField without a focused field, and
     * with ActionUnsupported when the field does not offer it.
     */
    suspend fun imeEnter(): DirectResult<Unit> = Engine.imeEnter(id)

    /** The structured element list. Valid for element operations until the next action or pause. */
    suspend fun readScreen(): DirectResult<ScreenSnapshot> = Engine.readScreen(id)

    suspend fun tapElement(snapshot: ScreenSnapshot, number: Int): DirectResult<ActionPath> = Engine.pressElement(id, snapshot, number, long = false)

    suspend fun longPressElement(snapshot: ScreenSnapshot, number: Int): DirectResult<ActionPath> = Engine.pressElement(id, snapshot, number, long = true)

    suspend fun scrollElement(snapshot: ScreenSnapshot, number: Int, direction: ScrollDirection): DirectResult<ActionPath> =
        Engine.scrollElement(id, snapshot, number, direction)

    /** Sets an element's text through its node; no focus or keyboard needed. */
    suspend fun setElementText(snapshot: ScreenSnapshot, number: Int, text: String, mode: TextMode = TextMode.REPLACE): DirectResult<TextOutcome> =
        Engine.setElementText(id, snapshot, number, text, mode)

    suspend fun capture(mode: CaptureMode = CaptureMode.AUTO): DirectResult<CapturedFrame> = Engine.capture(id, mode)

    /** Window shapes (kinds, packages, bounds, readability) for diagnostics. */
    suspend fun windows(): DirectResult<List<WindowSummary>> = Engine.windows(id)

    /** Pauses (app request); idempotent. */
    fun pause() {
        if (DirectControl.state.value.session.sessionId == id) Engine.pause(PauseReason.REQUESTED)
    }

    /** Explicitly continues after a pause; refused while the screen is off, locked, etc. */
    suspend fun resume(): DirectResult<Unit> =
        if (DirectControl.state.value.session.sessionId == id) Engine.resume(id) else DirectResult.Refused(Refusal.NoSession)

    /**
     * Hides the border, the panel (with its stop control) and the live log, and makes the panel
     * take no touches, while [concealed] (the host's own screen is in front and says everything
     * there); shows them again after. The session itself, its touch watching and its pause state
     * are not touched. Idempotent; any thread.
     */
    fun setConcealed(concealed: Boolean) {
        if (DirectControl.state.value.session.sessionId == id) Engine.withOverlay { it.setConcealed(concealed) }
    }

    /** Ends the session and removes the overlay. Idempotent, non-blocking. */
    fun close() = Engine.stop(id, StopReason.CLOSED_BY_APP)

    override fun toString() = "DirectSession($id)"
}
