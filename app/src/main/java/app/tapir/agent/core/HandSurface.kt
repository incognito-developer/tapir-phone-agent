package app.tapir.agent.core

import android.graphics.Bitmap
import app.tapir.agent.hand.client.HandError
import app.tapir.agent.hand.elements.DenyList
import app.tapir.agent.hand.elements.EditOutcome
import app.tapir.agent.hand.elements.FieldEdit
import app.tapir.agent.hand.elements.ElementActionPath
import app.tapir.agent.hand.elements.ScreenElements
import app.tapir.agent.hand.elements.ScrollDirection
import app.tapir.agent.hand.elements.TextMode
import app.tapir.agent.hand.elements.TextOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive

/**
 * What [HandSurface] needs from one virtual screen (VirtualScreen in :hand). Throws the hand's
 * typed [HandError]s. A seam so the surface's rules are unit-tested off-device.
 */
internal interface HandScreenOps {
    val displayId: Int
    val width: Int
    val height: Int
    val alive: StateFlow<Boolean>

    suspend fun launchApp(packageName: String)

    /** Closes the package's tasks on the phone's main display (hand: removeTasksOnMainDisplay); how many. */
    suspend fun closeOnMainDisplay(packageName: String): Int
    suspend fun tap(x: Float, y: Float)

    /** Touch and hold (about 800 ms). */
    suspend fun longPress(x: Float, y: Float)
    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long)

    /** False: the hand did not inject the key. */
    suspend fun back(): Boolean

    /** KEYCODE_ENTER down and up on this display. False: the hand did not inject it. */
    suspend fun enter(): Boolean

    /** Key events for each character (virtual-keyboard characters only). */
    suspend fun typeKeys(text: String)

    suspend fun readElements(): ScreenElements
    suspend fun tapElement(reading: ScreenElements, number: Int, long: Boolean): ElementActionPath
    suspend fun scrollElement(reading: ScreenElements, number: Int, direction: ScrollDirection): ElementActionPath
    suspend fun setElementText(reading: ScreenElements, number: Int, text: String, mode: TextMode): TextOutcome
    suspend fun setFocusedText(text: String, mode: TextMode): TextOutcome

    /** VirtualScreen.editFocusedText: planned and written in the hand; no text comes back. */
    suspend fun editFocusedText(edit: FieldEdit): EditOutcome
    suspend fun capture(): Bitmap

    /** Package of the top activity of the topmost visible task on this display; null: nothing shown. */
    suspend fun topPackage(): String?
    fun release()
}

/**
 * [AgentSurface] over one virtual screen, with the same reading rules as [DirectSurface] so an
 * agent is written once:
 *
 *  - [readScreen] gives a numbered [ScreenReading]; element operations name it and are refused
 *    with [ActionProblem.ScreenChanged] once anything was done since (here and in the hand, which
 *    also counts the user's forwarded touches), so the agent reads again.
 *  - A tap on a point the latest reading shows as clickable becomes an element tap, a swipe that
 *    starts on a scrollable element an element scroll; text goes into the focused field through
 *    the hand's set-text path (any Unicode). Key events stay available only as the explicit
 *    low-level [typeKeys].
 *  - A protected or unidentifiable window refuses reading and element operations in the hand
 *    ([HandError.ScreenDenied] → [ActionProblem.ProtectedScreen] / [ActionProblem.UnknownScreen]).
 *    The hand does not check plain touches, keys and launches, so before each of those this
 *    class takes a fresh look and refuses the same way, as direct control does before every
 *    action. A refusal is passed on; nothing is retried by other means. Launching Tapir itself
 *    is refused up front ([ActionProblem.ProtectedApp]). The hand and [denyList] hold only
 *    Tapir's own packages: every other app follows the user's level, which the pilot checks
 *    (app in front before each touch, no frame in a forbidden app, no launch of one).
 *  - Never acts on display 0.
 *
 * Logs shapes and counts only.
 */
internal class HandSurface(
    private val ops: HandScreenOps,
    private val log: CoreLog,
    private val denyList: DenyList,
) : AgentSurface {
    override val mode = AgentMode.VIRTUAL_SCREEN
    override val id: Int get() = ops.displayId
    override val width: Int get() = ops.width
    override val height: Int get() = ops.height
    override val alive: StateFlow<Boolean> get() = ops.alive
    override val pause: StateFlow<PauseCause?> = MutableStateFlow(null)
    override val userEngaged: StateFlow<Boolean> = MutableStateFlow(false)

    /** The latest reading and the hand's list behind it; null once anything may have changed it. */
    private var latest: Pair<ScreenReading, ScreenElements>? = null
    private var nextReadingId = 1L

    override suspend fun launchApp(packageName: String): ActionResult<Unit> {
        denyList.match(packageName)?.let { return ActionResult.NotDone(ActionProblem.ProtectedApp(areaForHand(it.category))) }
        return acting("launch", gate = true) { ops.launchApp(packageName) }
    }

    override suspend fun closeOnMainScreen(packageName: String): ActionResult<Unit> {
        // Same rule as launching: never Tapir's own packages (the hand refuses them too).
        denyList.match(packageName)?.let { return ActionResult.NotDone(ActionProblem.ProtectedApp(areaForHand(it.category))) }
        latest = null
        val r = call("close on main display") { ops.closeOnMainDisplay(packageName) }
        if (r is ActionResult.Done) log.info("virtual close on main display: tasks=${r.value}")
        return when (r) {
            is ActionResult.Done -> ActionResult.DONE
            is ActionResult.NotDone -> r
        }
    }

    override suspend fun tap(x: Float, y: Float): ActionResult<Unit> {
        val current = latest
        val item = current?.first?.itemAt(x, y) { it.clickable }
        if (current != null && item != null) return tapElement(current.first, item.number)
        return acting("tap", gate = true) { ops.tap(x, y) }
    }

    override suspend fun longPress(x: Float, y: Float): ActionResult<Unit> {
        val current = latest
        val item = current?.first?.itemAt(x, y) { it.clickable }
        if (current != null && item != null) return tapElement(current.first, item.number, long = true)
        return acting("long press", gate = true) { ops.longPress(x, y) }
    }

    override suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long): ActionResult<Unit> {
        val current = latest
        val item = current?.first?.itemAt(x1, y1) { it.scrollable }
        val way = DirectSurface.scrollWayFor(x1, y1, x2, y2)
        if (current != null && item != null && way != null) return scrollElement(current.first, item.number, way)
        return acting("swipe", gate = true) { ops.swipe(x1, y1, x2, y2, durationMillis) }
    }

    /**
     * Not offered: the hand injects keys with this display's id, but nothing shows that Android
     * keeps a Home key there (it could bring up the phone's own launcher), so it is not sent.
     */
    override suspend fun home(): ActionResult<Unit> = ActionResult.NotDone(ActionProblem.NotAvailable)

    /** Task list only: no reading, so the latest reading stays usable. */
    override suspend fun foregroundApp(): ActionResult<String?> = call("foreground") { ops.topPackage() }

    /** Into the focused field, any Unicode; the hand checks the screen itself. */
    override suspend fun text(text: String, replace: Boolean): ActionResult<Unit> =
        acting("text", gate = false) { ops.setFocusedText(text, if (replace) TextMode.REPLACE else TextMode.INSERT) }

    /** In the hand, which checks the screen itself and keeps the field's text; the log has the outcome's kind only. */
    override suspend fun editText(edit: FieldEdit): ActionResult<EditOutcome> {
        val r = acting("edit", gate = false) { ops.editFocusedText(edit) }
        (r as? ActionResult.Done)?.value?.let { log.info("virtual edit ${ops.displayId}: ${it.result} matches=${it.matches}") }
        return r
    }

    /** The explicit low-level path: key events, virtual-keyboard characters only. */
    suspend fun typeKeys(text: String): ActionResult<Unit> = acting("keys", gate = true) { ops.typeKeys(text) }

    override suspend fun back(): ActionResult<Unit> {
        val r = acting("back", gate = true) { ops.back() }
        return if (r is ActionResult.Done && !r.value) ActionResult.NotDone(ActionProblem.ActionFailed) else r.map { }
    }

    /** A real key press: the focused field runs its editor action, as with a hardware keyboard. */
    override suspend fun enter(): ActionResult<Unit> {
        val r = acting("enter", gate = true) { ops.enter() }
        return if (r is ActionResult.Done && !r.value) ActionResult.NotDone(ActionProblem.ActionFailed) else r.map { }
    }

    override suspend fun readScreen(): ActionResult<ScreenReading> {
        latest = null
        val r = call("read") { ops.readElements() }
        if (r !is ActionResult.Done) return r as ActionResult.NotDone
        val reading = r.value.toReading(nextReadingId++, r.value.foregroundPackage)
        log.info("virtual read ${ops.displayId}: elements=${reading.items.size} truncated=${reading.truncated}")
        latest = reading to r.value
        return ActionResult.Done(reading)
    }

    override suspend fun tapElement(reading: ScreenReading, number: Int, long: Boolean): ActionResult<Unit> {
        val elements = elementsFor(reading) ?: return ActionResult.NotDone(ActionProblem.ScreenChanged)
        return acting("tap element", gate = false) { ops.tapElement(elements, number, long) }
    }

    override suspend fun scrollElement(reading: ScreenReading, number: Int, way: ScrollWay): ActionResult<Unit> {
        val elements = elementsFor(reading) ?: return ActionResult.NotDone(ActionProblem.ScreenChanged)
        val direction = when (way) {
            ScrollWay.UP -> ScrollDirection.UP
            ScrollWay.DOWN -> ScrollDirection.DOWN
            ScrollWay.LEFT -> ScrollDirection.LEFT
            ScrollWay.RIGHT -> ScrollDirection.RIGHT
        }
        return acting("scroll element", gate = false) { ops.scrollElement(elements, number, direction) }
    }

    /** Replaces the field's content, as in direct control. */
    override suspend fun setElementText(reading: ScreenReading, number: Int, text: String): ActionResult<Unit> {
        val elements = elementsFor(reading) ?: return ActionResult.NotDone(ActionProblem.ScreenChanged)
        return acting("element text", gate = false) { ops.setElementText(elements, number, text, TextMode.REPLACE) }
    }

    override suspend fun capture(): ActionResult<Bitmap> = call("capture") { ops.capture() }

    /** The core switches the driver; the user's touches make the reading stale in the hand too. */
    override fun holdForUser() {
        latest = null
    }

    override suspend fun continueAfterPause(): ActionResult<Unit> {
        latest = null
        return ActionResult.DONE
    }

    override fun release() {
        latest = null
        ops.release()
    }

    private fun elementsFor(reading: ScreenReading): ScreenElements? =
        latest?.takeIf { it.first.id == reading.id }?.second

    /**
     * One action. It makes the latest reading unusable (the hand refuses it too). [gate]: the hand
     * does not check the screen for this call, so look first and refuse on a protected or
     * unidentifiable window. If the look itself fails for another reason (accessibility busy or
     * unavailable), the action goes ahead as it always did: that is not a refusal.
     */
    private suspend fun <T> acting(what: String, gate: Boolean, block: suspend () -> T): ActionResult<T> {
        latest = null
        if (gate) {
            val look = call("look before $what") { ops.readElements() }
            val problem = look.problemOrNull()
            if (problem != null && problem.isScreenRefusal()) {
                log.info("virtual $what ${ops.displayId}: refused (${problem.javaClass.simpleName})")
                return ActionResult.NotDone(problem)
            }
        }
        return call(what, block)
    }

    private suspend fun <T> call(what: String, block: suspend () -> T): ActionResult<T> {
        if (ops.displayId == MAIN_DISPLAY) {
            log.warn("refusing to act on the main display")
            return ActionResult.NotDone(ActionProblem.Failed)
        }
        return try {
            ActionResult.Done(block())
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            ActionResult.NotDone(ActionProblem.ScreenGone)
        } catch (e: Exception) {
            // Kind and code only (a denial's message names a package; never logged here).
            log.warn("virtual $what ${ops.displayId}: ${e.javaClass.simpleName} (code ${(e as? HandError)?.code})")
            ActionResult.NotDone(problemForHandFailure(e))
        }
    }

    private companion object {
        /** android.view.Display.DEFAULT_DISPLAY */
        const val MAIN_DISPLAY = 0
    }
}

/** A refusal because of what is on screen (passed on, never worked around). */
internal fun ActionProblem.isScreenRefusal(): Boolean =
    this is ActionProblem.ProtectedScreen || this == ActionProblem.UnknownScreen
