package app.tapir.agent.core

import android.graphics.Bitmap
import app.tapir.agent.adb.PairingState
import app.tapir.agent.direct.ActionPath
import app.tapir.agent.direct.CapturedFrame
import app.tapir.agent.direct.FieldChange
import app.tapir.agent.direct.FieldChangeOutcome
import app.tapir.agent.direct.FieldContent
import app.tapir.agent.direct.ScrollDirection
import app.tapir.agent.direct.TextMode
import app.tapir.agent.direct.TextOutcome
import app.tapir.agent.direct.WindowSummary
import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.core.PauseReason
import app.tapir.agent.direct.core.Refusal
import app.tapir.agent.direct.core.StopReason
import app.tapir.agent.direct.model.ElementRole
import app.tapir.agent.direct.model.IntRect
import app.tapir.agent.direct.model.ScreenElement
import app.tapir.agent.direct.model.ScreenSize
import app.tapir.agent.direct.model.ScreenSnapshot
import app.tapir.agent.direct.model.SnapshotId
import app.tapir.agent.hand.elements.EditOutcome
import app.tapir.agent.hand.elements.EditResult
import app.tapir.agent.hand.elements.FieldEdit
import kotlinx.coroutines.flow.MutableStateFlow

internal class FakeAdb(private val hand: FakeHand) : AdbGateway {
    var wirelessDebugging: Boolean? = true
    var developerOptions: Boolean? = true
    var starts = 0
    var forgets = 0

    /** Default: connects, then the hand attaches. */
    var behaviour: suspend (onConnected: () -> Unit) -> Unit = { onConnected ->
        onConnected()
        hand.status.value = HandStatus.Starting
        hand.status.value = HandStatus.Connected
    }

    override fun wirelessDebuggingEnabled() = wirelessDebugging
    override fun developerOptionsEnabled() = developerOptions
    override suspend fun startHand(onConnected: () -> Unit) {
        starts++
        behaviour(onConnected)
    }

    override suspend fun forgetIdentity() {
        forgets++
    }
}

/** A virtual screen made by the fake hand. */
internal class FakeSurface(override val id: Int) : AgentSurface {
    override val mode = AgentMode.VIRTUAL_SCREEN
    override val width = 1080
    override val height = 2340
    override val alive = MutableStateFlow(true)
    override val pause = MutableStateFlow<PauseCause?>(null)
    override val userEngaged = MutableStateFlow(false)
    val launched = mutableListOf<String>()
    val taps = mutableListOf<Pair<Float, Float>>()
    var released = false
    var launchResult: ActionResult<Unit> = ActionResult.DONE
    var launchError: Exception? = null

    /** A launched app becomes what the task list shows in front (off by default: tests set [foreground]). */
    var launchShowsApp = false

    override suspend fun launchApp(packageName: String): ActionResult<Unit> {
        check(!released)
        launchError?.let { throw it }
        if (launchResult.isDone) {
            launched += packageName
            if (launchShowsApp) foreground = packageName
        }
        return launchResult
    }

    val closedOnMain = mutableListOf<String>()
    var closeResult: ActionResult<Unit> = ActionResult.DONE
    override suspend fun closeOnMainScreen(packageName: String): ActionResult<Unit> {
        closedOnMain += packageName
        if (closeResult.isDone) launchResult = ActionResult.DONE
        return closeResult
    }

    override suspend fun tap(x: Float, y: Float): ActionResult<Unit> {
        taps += x to y
        return ActionResult.DONE
    }

    val longPresses = mutableListOf<Pair<Float, Float>>()
    var foreground: String? = null
    var homes = 0

    override suspend fun longPress(x: Float, y: Float): ActionResult<Unit> {
        longPresses += x to y
        return ActionResult.DONE
    }

    override suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long) = ActionResult.DONE
    val texts = mutableListOf<String>()
    var reading: ActionResult<ScreenReading> = ActionResult.NotDone(ActionProblem.NotAvailable)
    /** Replacing writes are recorded with a leading "=". */
    override suspend fun text(text: String, replace: Boolean): ActionResult<Unit> {
        texts += if (replace) "=$text" else text
        return ActionResult.DONE
    }
    val edits = mutableListOf<FieldEdit>()
    var editResult: ActionResult<EditOutcome> = ActionResult.Done(EditOutcome(EditResult.DONE, matches = 1))
    override suspend fun editText(edit: FieldEdit): ActionResult<EditOutcome> {
        edits += edit
        return editResult
    }
    var enters = 0
    var enterResult: ActionResult<Unit> = ActionResult.DONE
    override suspend fun enter(): ActionResult<Unit> {
        enters++
        return enterResult
    }
    override suspend fun back() = ActionResult.DONE
    override suspend fun home(): ActionResult<Unit> {
        homes++
        return ActionResult.DONE
    }
    /** Task-list reads so far; [foregroundAnswer] replaces the answer (a failure, a hand that does not answer). */
    var foregroundReads = 0
    var foregroundAnswer: (suspend () -> ActionResult<String?>)? = null
    override suspend fun foregroundApp(): ActionResult<String?> {
        foregroundReads++
        return foregroundAnswer?.invoke() ?: ActionResult.Done(foreground)
    }
    override suspend fun readScreen(): ActionResult<ScreenReading> = reading
    override suspend fun tapElement(reading: ScreenReading, number: Int, long: Boolean) = ActionResult.NotDone(ActionProblem.NotAvailable)
    override suspend fun scrollElement(reading: ScreenReading, number: Int, way: ScrollWay) = ActionResult.NotDone(ActionProblem.NotAvailable)
    override suspend fun setElementText(reading: ScreenReading, number: Int, text: String) = ActionResult.NotDone(ActionProblem.NotAvailable)
    override suspend fun capture(): ActionResult<Bitmap> = ActionResult.NotDone(ActionProblem.CaptureFailed)
    override fun holdForUser() = Unit
    override suspend fun continueAfterPause() = ActionResult.DONE

    override fun release() {
        released = true
        alive.value = false
    }
}

internal class FakeHand : HandGateway {
    override val status = MutableStateFlow<HandStatus>(HandStatus.Disconnected(null))
    override val currentStatus: HandStatus get() = status.value
    val launchFailures = mutableListOf<String>()
    var shutdowns = 0
    val surfaces = mutableListOf<FakeSurface>()
    var createError: Exception? = null
    var nextId = 7

    /** For the surfaces made from now on: see [FakeSurface.launchShowsApp]. */
    var launchShowsApp = false

    override fun launchFailed(reason: String) {
        launchFailures += reason
        if (status.value is HandStatus.Starting) status.value = HandStatus.Disconnected(reason)
    }

    override fun shutdown() {
        shutdowns++
        status.value = HandStatus.Disconnected("shut down by app")
    }

    override suspend fun createSurface(spec: ScreenSpec, alwaysUnlocked: Boolean): AgentSurface {
        createError?.let { throw it }
        return FakeSurface(nextId++).also { it.launchShowsApp = launchShowsApp; surfaces += it }
    }

    /** What happens when adbd goes away. */
    fun die() {
        surfaces.lastOrNull()?.alive?.value = false
        status.value = HandStatus.Disconnected("hand process died")
    }

    /** The hand leaves by itself after being idle. */
    fun idleExit() {
        status.value = HandStatus.Disconnected("hand exited after 600000 ms idle", idleExit = true)
    }
}

internal class FakePairing : PairingGateway {
    override val state = MutableStateFlow<PairingState>(PairingState.Idle)
    var starts = 0
    var stops = 0
    override fun start() {
        starts++
    }

    override fun stop() {
        stops++
        state.value = PairingState.Idle
    }
}

internal class FakeEnv : CoreEnvironment {
    override val ownPackageName = "app.tapir.agent"
    var notifications = true
    var pairedFlag = true
    override fun notificationsEnabled() = notifications
    override fun isPaired() = pairedFlag
    override fun setPaired(paired: Boolean) {
        pairedFlag = paired
    }

    override fun screenSpec() = ScreenSpec(1080, 2340, 420)
    override fun observeSettings(onChange: () -> Unit) = Unit
}

internal class FakeSessions : ScreenSessionListener {
    var allow = true
    val started = mutableListOf<AgentMode>()
    override fun onSessionStarted(mode: AgentMode): Boolean {
        started += mode
        return allow
    }
}

// ---- direct control --------------------------------------------------------------------------

internal class FakeDirect : DirectGateway {
    override val state = MutableStateFlow(DirectGatewayState(enabledInSettings = true, connected = true, lastStop = null))
    var openResult: (() -> DirectResult<DirectOps>)? = null
    val sessions = mutableListOf<FakeDirectOps>()
    private var nextId = 41L

    override suspend fun openSession(): DirectResult<DirectOps> {
        openResult?.let { return it() }
        return DirectResult.Ok(FakeDirectOps(nextId++).also { sessions += it })
    }

    /** The user turned the service off: the module ends the session. */
    fun serviceGone() {
        state.value = DirectGatewayState(enabledInSettings = false, connected = false, lastStop = StopReason.SERVICE_DISCONNECTED)
        sessions.lastOrNull()?.alive?.value = false
    }

    /** The user tapped the module's stop control. */
    fun stopTapped() {
        state.value = state.value.copy(lastStop = StopReason.STOPPED_BY_USER)
        sessions.lastOrNull()?.alive?.value = false
    }
}

/** Records every call by name; answers with [answer] (default Ok). */
internal class FakeDirectOps(override val id: Long) : DirectOps {
    override val alive = MutableStateFlow(true)
    override val pauseReason = MutableStateFlow<PauseReason?>(null)
    override val panelTyping = MutableStateFlow(false)
    val calls = mutableListOf<String>()
    var answer: (String) -> DirectResult<*>? = { null }
    var resumeResult: DirectResult<Unit> = DirectResult.Ok(Unit)
    var snapshot: ScreenSnapshot = snapshotOf(id, 1)
    var closed = false

    @Suppress("UNCHECKED_CAST")
    private fun <T> call(name: String, ok: T): DirectResult<T> {
        calls += name
        return (answer(name) as DirectResult<T>?) ?: DirectResult.Ok(ok)
    }

    override fun screenSize() = ScreenSize(1080, 2340)
    override suspend fun launchApp(packageName: String) = call("launch:$packageName", Unit)
    override suspend fun tap(x: Float, y: Float) = call("tap", Unit)
    override suspend fun longPress(x: Float, y: Float) = call("longPress", Unit)
    override suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long) = call("swipe", Unit)
    override suspend fun back() = call("back", Unit)
    override suspend fun imeEnter() = call("imeEnter", Unit)
    override suspend fun home() = call("home", Unit)
    var windowList: List<WindowSummary> = emptyList()
    override suspend fun windows() = call("windows", windowList)
    override suspend fun enterText(text: String, mode: TextMode) = call("enterText:$mode", TextOutcome.entries.first())

    /** The focused field the planner sees, and what was written to it ([FieldChange]s). */
    var field = FieldContent("", -1, -1)
    val changes = mutableListOf<FieldChange>()
    var editOutcome: (FieldChange) -> FieldChangeOutcome = { FieldChangeOutcome(written = true) }
    override suspend fun editFocusedText(plan: (FieldContent) -> FieldChange?): DirectResult<FieldChangeOutcome> {
        calls += "edit"
        @Suppress("UNCHECKED_CAST")
        (answer("edit") as DirectResult<FieldChangeOutcome>?)?.let { return it }
        val change = plan(field) ?: return DirectResult.Ok(FieldChangeOutcome(written = false))
        changes += change
        return DirectResult.Ok(editOutcome(change))
    }
    override suspend fun readScreen() = call("read", snapshot)
    override suspend fun tapElement(snapshot: ScreenSnapshot, number: Int, long: Boolean) =
        call("tapElement:$number:$long", ActionPath.NODE_ACTION)
    override suspend fun scrollElement(snapshot: ScreenSnapshot, number: Int, direction: ScrollDirection) =
        call("scrollElement:$number:$direction", ActionPath.NODE_ACTION)
    override suspend fun setElementText(snapshot: ScreenSnapshot, number: Int, text: String, mode: TextMode) =
        call("setElementText:$number:$mode", TextOutcome.entries.first())
    override suspend fun capture(): DirectResult<CapturedFrame> {
        calls += "capture"
        return DirectResult.Refused(Refusal.NoSession)
    }

    override fun pause() {
        calls += "pause"
        pauseReason.value = PauseReason.REQUESTED
    }

    override suspend fun resume(): DirectResult<Unit> {
        calls += "resume"
        if (resumeResult.isOk) pauseReason.value = null
        return resumeResult
    }

    override fun setConcealed(concealed: Boolean) {
        calls += "conceal:$concealed"
    }

    override fun close() {
        calls += "close"
        closed = true
        alive.value = false
    }

    companion object {
        /** Element 1: a button at the top; 2: a scrollable list below; 3: a text field. */
        fun snapshotOf(session: Long, seq: Long) = ScreenSnapshot(
            id = SnapshotId(session, seq),
            screen = ScreenSize(1080, 2340),
            foregroundPackage = "com.example.app",
            elements = listOf(
                ScreenElement(1, ElementRole.BUTTON, "Sign in", null, null, IntRect(100, 100, 500, 200), "com.example.app", clickable = true),
                ScreenElement(2, ElementRole.LIST, null, null, null, IntRect(0, 300, 1080, 2000), "com.example.app", scrollable = true),
                ScreenElement(3, ElementRole.TEXT_FIELD, null, null, "Name", IntRect(100, 2050, 980, 2150), "com.example.app", editable = true,
                    multiLine = true),
            ),
            truncated = false,
            uptimeMillis = 0,
        )
    }
}
