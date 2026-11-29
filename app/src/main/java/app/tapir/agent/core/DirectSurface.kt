package app.tapir.agent.core

import android.graphics.Bitmap
import app.tapir.agent.direct.ScrollDirection
import app.tapir.agent.direct.TextMode
import app.tapir.agent.direct.WindowSummary
import app.tapir.agent.direct.core.WindowKind
import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.core.Refusal
import app.tapir.agent.direct.model.ScreenSnapshot
import app.tapir.agent.hand.elements.EditOutcome
import app.tapir.agent.hand.elements.FieldEdit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/**
 * [AgentSurface] over one direct-control session: the real screen, through Tapir's accessibility
 * service. The module enforces the deny list, pauses on the user's touch and refuses on the lock
 * screen; this class only maps its typed results ([problemFor]) and never retries a refusal by
 * other means.
 *
 * Element operations are preferred over coordinates: a tap on a point that the latest reading
 * shows as a clickable element becomes a node click, a swipe that starts on a scrollable element
 * becomes a node scroll, and text always goes through the field's set-text action. If the reading
 * is no longer current the module refuses ([ActionProblem.ScreenChanged]) and the agent reads
 * again; nothing falls back to coordinates after a refusal.
 *
 * Before touches, back and app launches it waits briefly ([CoreConfig.panelFocusWaitMillis]) for
 * the user's typing focus in the floating chat to go (it goes right after they send), because the
 * module refuses those while the user types; it never takes the focus away from the user.
 *
 * Logs shapes and counts only.
 */
internal class DirectSurface(
    private val ops: DirectOps,
    private val scope: CoroutineScope,
    private val log: CoreLog,
    private val config: CoreConfig,
) : AgentSurface {
    override val mode = AgentMode.DIRECT_CONTROL
    override val id: Int = ops.id.toInt()
    override val width: Int get() = ops.screenSize()?.width ?: 0
    override val height: Int get() = ops.screenSize()?.height ?: 0
    override val alive: StateFlow<Boolean> get() = ops.alive
    override val userEngaged: StateFlow<Boolean> get() = ops.panelTyping

    private val _pause = MutableStateFlow(ops.pauseReason.value?.let(::pauseCauseFor))
    override val pause: StateFlow<PauseCause?> = _pause.asStateFlow()
    private val follow: Job = scope.launch { ops.pauseReason.collect { r -> _pause.value = r?.let(::pauseCauseFor) } }

    /** The latest reading and the module snapshot behind it; null once anything may have changed it. */
    private var latest: Pair<ScreenReading, ScreenSnapshot>? = null
    private var nextReadingId = 1L

    override suspend fun launchApp(packageName: String): ActionResult<Unit> =
        acting("launch") { ops.launchApp(packageName) }.toUnitAction()

    override suspend fun tap(x: Float, y: Float): ActionResult<Unit> {
        val current = latest
        val item = current?.first?.itemAt(x, y) { it.clickable }
        if (current != null && item != null) {
            // The element path: a node click where the app offers one (no finger on the screen).
            return tapElement(current.first, item.number)
        }
        return acting("tap") { ops.tap(x, y) }.toUnitAction()
    }

    override suspend fun longPress(x: Float, y: Float): ActionResult<Unit> {
        val current = latest
        val item = current?.first?.itemAt(x, y) { it.clickable }
        if (current != null && item != null) return tapElement(current.first, item.number, long = true)
        return acting("long press") { ops.longPress(x, y) }.toUnitAction()
    }

    override suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long): ActionResult<Unit> {
        val current = latest
        val item = current?.first?.itemAt(x1, y1) { it.scrollable }
        val way = scrollWayFor(x1, y1, x2, y2)
        if (current != null && item != null && way != null) return scrollElement(current.first, item.number, way)
        return acting("swipe") { ops.swipe(x1, y1, x2, y2, durationMillis) }.toUnitAction()
    }

    override suspend fun text(text: String, replace: Boolean): ActionResult<Unit> =
        acting("text") { ops.enterText(text, if (replace) TextMode.REPLACE else TextMode.INSERT) }.toUnitAction()

    /** Planned on the module's thread over the field's content ([DirectFieldEdit]); the log has the outcome's kind only. */
    override suspend fun editText(edit: FieldEdit): ActionResult<EditOutcome> {
        val run = DirectFieldEdit(edit)
        val r = run.outcome(acting("edit") { ops.editFocusedText(run::plan) })
        (r as? ActionResult.Done)?.value?.let { log.info("direct edit: ${it.result} matches=${it.matches}") }
        return r
    }

    override suspend fun enter(): ActionResult<Unit> = acting("enter") { ops.imeEnter() }.toUnitAction()

    override suspend fun back(): ActionResult<Unit> = acting("back") { ops.back() }.toUnitAction()

    override suspend fun home(): ActionResult<Unit> = acting("home") { ops.home() }.toUnitAction()

    /** The active application window's package (window shapes only; the reading stays usable). */
    override suspend fun foregroundApp(): ActionResult<String?> = when (val r = ops.windows()) {
        is DirectResult.Ok -> ActionResult.Done(foregroundOf(r.value))
        is DirectResult.Refused -> ActionResult.NotDone(problemFor(r.refusal))
        is DirectResult.Failed -> ActionResult.NotDone(problemFor(r.failure))
    }

    override suspend fun readScreen(): ActionResult<ScreenReading> {
        val r = ops.readScreen()
        log.info("direct read: ${r.shape()}${(r as? DirectResult.Ok)?.value?.let { " elements=${it.elements.size}" } ?: ""}")
        return when (r) {
            is DirectResult.Ok -> {
                val reading = r.value.toReading(nextReadingId++)
                latest = reading to r.value
                ActionResult.Done(reading)
            }
            is DirectResult.Refused -> {
                latest = null
                ActionResult.NotDone(problemFor(r.refusal))
            }
            is DirectResult.Failed -> {
                latest = null
                ActionResult.NotDone(problemFor(r.failure))
            }
        }
    }

    override suspend fun tapElement(reading: ScreenReading, number: Int, long: Boolean): ActionResult<Unit> {
        val snapshot = snapshotFor(reading) ?: return ActionResult.NotDone(ActionProblem.ScreenChanged)
        return acting("tap element") { ops.tapElement(snapshot, number, long) }.toUnitAction()
    }

    override suspend fun scrollElement(reading: ScreenReading, number: Int, way: ScrollWay): ActionResult<Unit> {
        val snapshot = snapshotFor(reading) ?: return ActionResult.NotDone(ActionProblem.ScreenChanged)
        val direction = when (way) {
            ScrollWay.UP -> ScrollDirection.UP
            ScrollWay.DOWN -> ScrollDirection.DOWN
            ScrollWay.LEFT -> ScrollDirection.LEFT
            ScrollWay.RIGHT -> ScrollDirection.RIGHT
        }
        return acting("scroll element") { ops.scrollElement(snapshot, number, direction) }.toUnitAction()
    }

    override suspend fun setElementText(reading: ScreenReading, number: Int, text: String): ActionResult<Unit> {
        val snapshot = snapshotFor(reading) ?: return ActionResult.NotDone(ActionProblem.ScreenChanged)
        return acting("element text", waitForPanel = false) { ops.setElementText(snapshot, number, text, TextMode.REPLACE) }.toUnitAction()
    }

    override suspend fun capture(): ActionResult<Bitmap> {
        val r = ops.capture()
        val frame = (r as? DirectResult.Ok)?.value
        val covered = frame?.covered?.map { it.packageName }?.distinct().orEmpty()
        coveredInLastCapture = covered
        // Package names only (allowed in logs).
        log.info("direct capture: ${r.shape()}" + if (covered.isEmpty()) "" else " covered=${covered.joinToString(",")}")
        return r.toAction { it.bitmap }
    }

    override var coveredInLastCapture: List<String> = emptyList()
        private set

    override fun holdForUser() {
        latest = null
        ops.pause()
    }

    override suspend fun continueAfterPause(): ActionResult<Unit> {
        latest = null
        val r = ops.resume()
        log.info("direct resume: ${r.shape()}")
        return r.toUnitAction()
    }

    override fun setConcealed(concealed: Boolean) = ops.setConcealed(concealed)

    override fun release() {
        latest = null
        follow.cancel()
        ops.close()
    }

    private fun snapshotFor(reading: ScreenReading): ScreenSnapshot? =
        latest?.takeIf { it.first.id == reading.id }?.second

    /**
     * Runs one action. Anything that may change the screen makes the latest reading unusable for
     * this class (the module refuses it too). [waitForPanel]: touches, back and launches wait a
     * moment for the user's typing focus in the floating chat to go; node text does not need to.
     */
    private suspend fun <T> acting(what: String, waitForPanel: Boolean = true, block: suspend () -> DirectResult<T>): DirectResult<T> {
        if (waitForPanel && ops.panelTyping.value) {
            withTimeoutOrNull(config.panelFocusWaitMillis) { ops.panelTyping.first { !it } }
        }
        latest = null
        val r = block()
        if (r is DirectResult.Refused && r.refusal == Refusal.PanelHasInputFocus) {
            log.info("direct $what: waiting for the user's typing")
        } else {
            log.info("direct $what: ${r.shape()}")
        }
        return r
    }

    companion object {
        /**
         * The app in front: the active application window, else the focused one, else the
         * top-most application window ([windows] in any order). Null when no app window shows.
         */
        internal fun foregroundOf(windows: List<WindowSummary>): String? {
            val apps = windows.filter { it.kind == WindowKind.APPLICATION && !it.packageName.isNullOrBlank() }
            val pick = apps.firstOrNull { it.active } ?: apps.firstOrNull { it.focused } ?: apps.maxByOrNull { it.layer }
            return pick?.packageName
        }

        /** A swipe mostly along one axis, as the scroll direction it means (content follows the finger). */
        internal fun scrollWayFor(x1: Float, y1: Float, x2: Float, y2: Float): ScrollWay? {
            val dx = x2 - x1
            val dy = y2 - y1
            return when {
                abs(dy) >= 2 * abs(dx) && abs(dy) > 0 -> if (dy < 0) ScrollWay.DOWN else ScrollWay.UP
                abs(dx) >= 2 * abs(dy) && abs(dx) > 0 -> if (dx < 0) ScrollWay.RIGHT else ScrollWay.LEFT
                else -> null
            }
        }
    }
}
