package app.tapir.agent.core

import android.graphics.Bitmap
import app.tapir.agent.hand.elements.EditOutcome
import app.tapir.agent.hand.elements.FieldEdit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tapir's runtime: the user's chosen way of working ([ModeSetting]), its two backends
 * ([VirtualScreenBackend], [DirectBackend]) and at most one agent screen, published as one
 * [state].
 *
 * The mode changes only through [userSelectedMode]. When the chosen mode cannot work, the core
 * says so ([OpenScreenResult.NotSetUp] with a [suggestion]) and never falls back to the other one.
 *
 * Sessions are the same for both backends: the agent acts only while it drives, Tapir's own
 * package is never launched, Stop ends the screen, and a direct-control session ends by itself
 * after [CoreConfig.directIdleEndMillis] with nothing in flight (so the accessibility service is
 * not left on the screen). The virtual screen never targets the main display (its surface
 * refuses one).
 *
 * Tapir's own screen coming to the front holds a direct-control task ([setTapirInFront],
 * [PauseCause.TAPIR_OPENED], [TapirHold]), however it came there, once it has left the front for
 * that session: the module pauses, the overlay hides, and the agent neither looks nor acts.
 * A message from Tapir's screen leaves the hold on (the pilot may answer it from there); the
 * user's continue ([returnFromTapir]) ends it: Tapir steps aside ([stepAside]), the module
 * resumes, and the app that was in front when Tapir came forward is brought back first.
 *
 * Threading: every method must be called on the main thread, and [scope] must run on it
 * (Dispatchers.Main.immediate in the app). Blocking work happens inside the gateways; nothing
 * here blocks.
 */
internal class TapirCore(
    private val scope: CoroutineScope,
    adb: AdbGateway,
    hand: HandGateway,
    pairing: PairingGateway,
    private val env: CoreEnvironment,
    private val sessions: ScreenSessionListener,
    private val log: CoreLog = CoreLog.NONE,
    private val config: CoreConfig = CoreConfig(),
    direct: DirectGateway = UnavailableDirectGateway,
    private val modes: ModeSetting = ModeSetting(MemoryModeStore()),
    /** The user agreed to the accessibility disclosure; until then no direct session starts. Read at every refresh. */
    directAgreed: () -> Boolean = { true },
) {
    private val host = object : BackendHost {
        override fun mayAutoConnect(mode: AgentMode) = uiVisibleCount > 0 && modes.mode.value == mode
        override fun liveSurface(mode: AgentMode) = _display.value?.takeIf { it.mode == mode }
    }

    private var uiVisibleCount = 0
    private val _uiShown = MutableStateFlow(false)

    /** One of Tapir's activities is started (between its onStart and onStop). */
    val uiShown: StateFlow<Boolean> = _uiShown.asStateFlow()

    val virtualScreen = VirtualScreenBackend(scope, adb, hand, pairing, env, host, log, config)
    private val directBackend = DirectBackend(scope, direct, env, log, config, directAgreed)

    private val _state = MutableStateFlow<CoreState>(CoreState.NoScreen(modes.mode.value, BackendStatus.Checking))
    val state: StateFlow<CoreState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<CoreEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<CoreEvent> = _events.asSharedFlow()

    private val _display = MutableStateFlow<AgentSurface?>(null)

    /** The current agent surface, or null. The agent screen activity shows a virtual one live. */
    val surface: StateFlow<AgentSurface?> = _display.asStateFlow()

    /** What the latest look at the current virtual screen's task list found ([foregroundApp]). */
    private val content = MutableStateFlow(ScreenContent.UNKNOWN)

    /** Answers of [foregroundApp] on the virtual screen so far: [noAppShown] asks only when none came meanwhile. */
    private var contentAnswers = 0L

    /** What [noAppShown] last said, for its log line. */
    private var viewersSeeEmpty = false

    /**
     * Virtual screen: no app is on it, as the windows that show it say (the full agent screen and
     * the PiP windows put a placeholder over the bare picture while this is true). Decided by the
     * same check that makes the agent's look call the screen empty: the hand's task list for the
     * display has no task ([foregroundApp] answers Done(null)); the picture is not looked at.
     *
     *  - True once that has been the latest answer for [CoreConfig.emptySettleMillis], with no
     *    other answer in between (an app that closes while another opens shows no placeholder).
     *  - False at once when an app is on the screen (an answer naming one, or a launch that
     *    worked), and whenever it is not known: no virtual screen, one just created, a check that
     *    failed or took longer than [CoreConfig.contentCheckTimeoutMillis]. Then the picture shows.
     *
     * Only collected by a started window that shows the screen. While anyone collects it, the task
     * list is read every [CoreConfig.contentCheckMillis] unless another look answered meanwhile
     * (the agent's looks, the task card's preview); for [CoreConfig.contentWatchLingerMillis] after
     * the last collector leaves (one window handing over to another), then not at all. Direct
     * control never has a virtual screen: nothing is read for it. A change is logged once.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val noAppShown: StateFlow<Boolean> = channelFlow {
        launch {
            var answersBefore: Long? = null
            while (true) {
                val d = _display.first { it?.mode == AgentMode.VIRTUAL_SCREEN }!!
                if (answersBefore == null || contentAnswers == answersBefore) checkContent(d)
                answersBefore = contentAnswers
                delay(config.contentCheckMillis)
            }
        }
        content.transformLatest { c ->
            if (c == ScreenContent.EMPTY) {
                delay(config.emptySettleMillis)
                emit(true)
            } else {
                emit(false)
            }
        }.collect { send(it) }
    }
        .distinctUntilChanged()
        .onEach { empty ->
            if (empty == viewersSeeEmpty) return@onEach
            viewersSeeEmpty = empty
            log.info(if (empty) "screen: empty" else "screen: app shown")
        }
        // Nobody watches any more: the windows show nothing, and the next one starts from the picture.
        .onCompletion { viewersSeeEmpty = false }
        .stateIn(scope, SharingStarted.WhileSubscribed(config.contentWatchLingerMillis, replayExpirationMillis = 0), false)

    /** The chosen way of working. */
    val mode: StateFlow<AgentMode> get() = modes.mode

    private val _suggestion = MutableStateFlow<AgentMode?>(null)

    /** The other way of working, while the chosen one cannot work and that one could. Never applied by the core. */
    val suggestion: StateFlow<AgentMode?> = _suggestion.asStateFlow()

    private var driver = Driver.AGENT
    private var screenApp: ScreenApp? = null
    private var agentAction: String? = null
    private var displayWatch: Job? = null
    private var pauseWatch: Job? = null
    private var idleJob: Job? = null
    private var agentWorking = false
    private var blocked: BlockReason? = null
    private val screenMutex = Mutex()

    private val _tapirInFront = MutableStateFlow(false)

    /** One of Tapir's screens is in front ([setTapirInFront]). */
    val tapirInFront: StateFlow<Boolean> = _tapirInFront.asStateFlow()

    /** Tapir's screen has left the front since this direct session started: from now on its return holds the task. */
    private var armed = false
    private var tapirHold = TapirHold.NONE
    private var returnJob: Job? = null

    /** A task is in progress (the pilot works, waits for the user or is paused): only then Tapir's screen holds it. */
    private var taskInProgress = false

    /** Tapir's screen is in front of a direct session without a task: the overlay is hidden, nothing is held. */
    private var hidden = false

    /**
     * Meanwhile the module is paused quietly (so touches on Tapir's own screen are not the user's
     * touch on the app); the pause is not published, and goes when Tapir's screen leaves.
     */
    private var quiet = false
    private var quietEnd: Job? = null

    /** The last app other than Tapir seen in front of the direct session ([foregroundApp]). */
    private var workApp: String? = null

    /** [workApp] when Tapir came forward: the app to go back to. */
    private var returnTo: String? = null

    private val _stepAside = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Going back from Tapir's screen: Tapir's chat moves its task back, so the app underneath comes forward. */
    val stepAside: SharedFlow<Unit> = _stepAside.asSharedFlow()

    init {
        for (b in listOf(virtualScreen, directBackend)) {
            scope.launch { b.status.collect { onBackendStatus(b, it) } }
        }
        refresh()
    }

    fun statusOf(mode: AgentMode): StateFlow<BackendStatus> = backendFor(mode).status

    private fun backendFor(mode: AgentMode): AgentBackend =
        if (mode == AgentMode.VIRTUAL_SCREEN) virtualScreen else directBackend

    private val selected: AgentBackend get() = backendFor(modes.mode.value)

    // ---- mode --------------------------------------------------------------------------------

    /**
     * The user picked [mode] (the picker, or a suggestion they accepted). The only way the mode
     * changes. An open screen of the other mode is stopped.
     */
    fun userSelectedMode(mode: AgentMode) {
        val old = modes.mode.value
        if (!modes.userSelected(mode)) return
        log.info("user chose $mode")
        if (_display.value != null) closeDisplay(ScreenCloseCause.MODE_CHANGED)
        backendFor(old).deselect()
        backendFor(mode).refresh(host.mayAutoConnect(mode))
        publish()
    }

    // ---- setup -------------------------------------------------------------------------------

    /** Re-reads both backends' prerequisites; while Tapir is visible the selected one may connect. */
    fun refresh() {
        for (b in listOf(virtualScreen, directBackend)) b.refresh(host.mayAutoConnect(b.mode))
        publish()
    }

    /** Called by activities in onStart/onStop; automatic (re)connection only happens while visible. */
    fun setUiVisible(visible: Boolean) {
        uiVisibleCount = (uiVisibleCount + if (visible) 1 else -1).coerceAtLeast(0)
        _uiShown.value = uiVisibleCount > 0
        if (visible) refresh()
    }

    /** The setup card's Connect / Try again: the selected backend gets ready if it can. */
    fun connect() {
        selected.connect()
        publish()
    }

    fun startPairing() {
        if (modes.mode.value != AgentMode.VIRTUAL_SCREEN) return
        virtualScreen.startPairing()
        publish()
    }

    fun stopPairing() {
        virtualScreen.stopPairing()
        publish()
    }

    /** Stops the virtual screen and the hand and deletes this app's ADB key (the user pairs again). */
    fun forgetPairing() {
        if (_display.value?.mode == AgentMode.VIRTUAL_SCREEN) closeDisplay(ScreenCloseCause.STOPPED)
        scope.launch {
            virtualScreen.forgetPairing()
            publish()
        }
    }

    private fun onBackendStatus(backend: AgentBackend, status: BackendStatus) {
        val d = _display.value
        if (d != null && d.mode == backend.mode && !canHoldSession(status)) {
            closeDisplay(backend.closeCauseFor(d))
        }
        publish()
    }

    /** A backend that lost what a session needs ends it; a revoked notification permission alone does not. */
    private fun canHoldSession(s: BackendStatus) =
        s == BackendStatus.Ready || (s is BackendStatus.Needs && s.need == SetupNeed.NotificationPermission)

    // ---- agent screen ------------------------------------------------------------------------

    /**
     * Makes sure an agent screen of the chosen mode exists: gets the backend ready first if it
     * can (virtual screen: connects), then creates it. Never creates more than one.
     */
    suspend fun openScreen(): OpenScreenResult = screenMutex.withLock {
        val mode = modes.mode.value
        _display.value?.let { if (it.mode == mode) return@withLock OpenScreenResult.Opened }
        val backend = backendFor(mode)
        val status = backend.prepare()
        publish()
        if (status != BackendStatus.Ready || modes.mode.value != mode) {
            return@withLock OpenScreenResult.NotSetUp(_state.value, _suggestion.value)
        }

        // Not cancellable: a surface created but never recorded would live on.
        val created = withContext(NonCancellable) {
            try {
                Result.success(backend.createSurface())
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
        val d = created.getOrElse { e ->
            log.warn("creating the agent screen failed: ${e.javaClass.simpleName}")
            return@withLock when (e) {
                is UnsafeSurfaceException -> OpenScreenResult.Failed(ScreenFailure.UNSAFE_DISPLAY)
                is SurfaceUnavailableException -> OpenScreenResult.Failed(ScreenFailure.CREATE_FAILED, e.problem)
                else -> OpenScreenResult.Failed(ScreenFailure.CREATE_FAILED)
            }
        }
        if (modes.mode.value != mode || backend.status.value != BackendStatus.Ready || !d.alive.value) {
            // The backend went away (or the user switched modes) while the screen was being made.
            d.release()
            return@withLock OpenScreenResult.NotSetUp(_state.value, _suggestion.value)
        }
        _display.value = d
        content.value = ScreenContent.UNKNOWN
        driver = Driver.AGENT
        screenApp = null
        agentAction = null
        blocked = null
        // Not at the start: Tapir is usually in front then and steps aside by itself.
        armed = !_tapirInFront.value
        tapirHold = TapirHold.NONE
        hidden = false
        quiet = false
        workApp = null
        returnTo = null
        publish()
        log.info("agent screen ${d.id} created ($mode, ${d.width}x${d.height})")
        if (!sessions.onSessionStarted(mode)) {
            log.warn("session service could not start; releasing the agent screen")
            closeDisplay(cause = null)
            publish()
            return@withLock OpenScreenResult.Failed(ScreenFailure.NO_FOREGROUND_SERVICE)
        }
        displayWatch = scope.launch {
            d.alive.first { !it }
            if (_display.value !== d) return@launch
            val cause = backend.closeCauseFor(d)
            if (_display.value === d) {
                log.info("agent screen ${d.id} ended: $cause")
                closeDisplay(cause)
                publish()
            }
        }
        pauseWatch = scope.launch {
            d.pause.collect { if (_display.value === d) publish() }
        }
        scheduleIdleEnd()
        OpenScreenResult.Opened
    }

    /**
     * Launches [packageName]'s launcher activity on the agent screen. Requires an existing screen
     * and the agent to be driving; [action] is the "what I'm doing" line shown meanwhile.
     */
    suspend fun launchApp(packageName: String, label: String, action: String?): ActionResult<Unit> {
        if (packageName == env.ownPackageName) return ActionResult.NotDone(ActionProblem.OwnApp).also { log.info("launch: not done (OwnApp)") }
        val d = _display.value ?: return ActionResult.NotDone(ActionProblem.NoScreen).also { log.info("launch: not done (NoScreen)") }
        notDriving(d)?.let { p -> log.info("launch ${d.mode}: not done (${p.javaClass.simpleName}), not driving"); return ActionResult.NotDone(p) }
        val r = acting(d, action ?: label) { d.launchApp(packageName) }
        // The package name is fine in the log; the label (the app's own text) is not logged.
        if (r is ActionResult.NotDone) log.info("launch ${d.mode}: not done (${r.problem.javaClass.simpleName}) package=$packageName")
        if (r.isDone && _display.value === d) {
            screenApp = ScreenApp(packageName, label)
            // Its task is on the display now: no placeholder waits for the next look.
            if (d.mode == AgentMode.VIRTUAL_SCREEN) content.value = ScreenContent.APP
            publish()
        }
        return r
    }

    /**
     * Virtual screen: closes [packageName] on the phone's main screen (see
     * [AgentSurface.closeOnMainScreen]); the caller has the user's agreement. Never Tapir itself.
     */
    suspend fun closeOnMainScreen(packageName: String, action: String?): ActionResult<Unit> {
        if (packageName == env.ownPackageName) return ActionResult.NotDone(ActionProblem.OwnApp)
        val d = _display.value ?: return ActionResult.NotDone(ActionProblem.NoScreen)
        notDriving(d)?.let { return ActionResult.NotDone(it) }
        return acting(d, action) { d.closeOnMainScreen(packageName) }
    }

    // Input and sight for the agent: only while it drives (reads: whenever a screen exists).
    // Coordinates are surface pixels.

    suspend fun agentTap(x: Float, y: Float, action: String? = null): ActionResult<Unit> = agentInput(action) { tap(x, y) }

    suspend fun agentSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long = 300, action: String? = null): ActionResult<Unit> =
        agentInput(action) { swipe(x1, y1, x2, y2, durationMillis) }

    suspend fun agentLongPress(x: Float, y: Float, action: String? = null): ActionResult<Unit> = agentInput(action) { longPress(x, y) }

    suspend fun agentText(text: String, replace: Boolean = false, action: String? = null): ActionResult<Unit> =
        agentInput(action) { text(text, replace) }

    /** Edits the focused field's text in place ([AgentSurface.editText]); no text comes back. */
    suspend fun agentEditText(edit: FieldEdit, action: String? = null): ActionResult<EditOutcome> = agentInput(action) { editText(edit) }

    suspend fun agentBack(action: String? = null): ActionResult<Unit> = agentInput(action) { back() }

    suspend fun agentEnter(action: String? = null): ActionResult<Unit> = agentInput(action) { enter() }

    suspend fun agentHome(action: String? = null): ActionResult<Unit> = agentInput(action) { home() }

    /** Package in front on the agent screen (Done(null): nothing shown / unknown). Works whoever drives. */
    suspend fun foregroundApp(): ActionResult<String?> {
        val d = _display.value ?: return ActionResult.NotDone(ActionProblem.NoScreen)
        val r = guarded(d) { d.foregroundApp() }
        if (d.mode == AgentMode.DIRECT_CONTROL && _display.value === d) {
            (r as? ActionResult.Done)?.value?.takeIf { it != env.ownPackageName }?.let { workApp = it }
        }
        if (d.mode == AgentMode.VIRTUAL_SCREEN && _display.value === d) {
            contentAnswers++
            content.value = when {
                r !is ActionResult.Done -> ScreenContent.UNKNOWN
                r.value == null -> ScreenContent.EMPTY
                else -> ScreenContent.APP
            }
        }
        return r
    }

    /** [noAppShown]'s own look at [d]'s task list; one that does not answer in time leaves it unknown. */
    private suspend fun checkContent(d: AgentSurface) {
        withTimeoutOrNull(config.contentCheckTimeoutMillis) { foregroundApp() }
            ?: run { if (_display.value === d) content.value = ScreenContent.UNKNOWN }
    }

    suspend fun agentTapElement(reading: ScreenReading, number: Int, long: Boolean = false, action: String? = null): ActionResult<Unit> =
        agentInput(action) { tapElement(reading, number, long) }

    suspend fun agentScrollElement(reading: ScreenReading, number: Int, way: ScrollWay, action: String? = null): ActionResult<Unit> =
        agentInput(action) { scrollElement(reading, number, way) }

    suspend fun agentSetElementText(reading: ScreenReading, number: Int, text: String, action: String? = null): ActionResult<Unit> =
        agentInput(action) { setElementText(reading, number, text) }

    suspend fun readScreen(): ActionResult<ScreenReading> {
        val d = _display.value ?: return ActionResult.NotDone(ActionProblem.NoScreen)
        return guarded(d) { d.readScreen() }
    }

    /** The newest frame of the agent surface (caller owns it). */
    suspend fun captureFrame(): ActionResult<Bitmap> {
        val d = _display.value ?: return ActionResult.NotDone(ActionProblem.NoScreen)
        return guarded(d) { d.capture() }
    }

    /**
     * The newest frame and the packages whose small windows were painted over in it (direct
     * control's option; empty otherwise). Caller owns the bitmap.
     */
    suspend fun captureFrameForAgent(): ActionResult<Pair<Bitmap, List<String>>> {
        val d = _display.value ?: return ActionResult.NotDone(ActionProblem.NoScreen)
        return guarded(d) { d.capture().map { it to d.coveredInLastCapture } }
    }

    /** The newest frame, or null (for the task card's preview). */
    suspend fun capture(): Bitmap? = captureFrame().valueOrNull()

    private suspend inline fun <T> agentInput(action: String?, crossinline block: suspend AgentSurface.() -> ActionResult<T>): ActionResult<T> {
        val d = _display.value ?: return ActionResult.NotDone(ActionProblem.NoScreen)
        notDriving(d)?.let { return ActionResult.NotDone(it) }
        return acting(d, action) { d.block() }
    }

    /** Why the agent may not act on [d] now, or null. */
    private fun notDriving(d: AgentSurface): ActionProblem? {
        if (held(d)) return problemForPause(PauseCause.TAPIR_OPENED)
        d.pause.value?.let { return problemForPause(it) }
        return if (driver == Driver.USER) ActionProblem.UserInControl else null
    }

    private suspend inline fun <T> acting(d: AgentSurface, action: String?, crossinline block: suspend () -> ActionResult<T>): ActionResult<T> {
        if (action != null) {
            agentAction = action
            publish()
        }
        return try {
            guarded(d) { block() }
        } finally {
            if (action != null && _display.value === d) {
                agentAction = null
                publish()
            }
        }
    }

    /** A surface that went away while the action ran answers ScreenGone, whatever it said. */
    private suspend inline fun <T> guarded(d: AgentSurface, crossinline block: suspend () -> ActionResult<T>): ActionResult<T> {
        val r = try {
            block()
        } catch (e: CancellationException) {
            // A surface's own executor can reject work once released; only our caller's
            // cancellation is passed on.
            if (!currentCoroutineContext().isActive) throw e
            return ActionResult.NotDone(ActionProblem.ScreenGone)
        } catch (e: Exception) {
            log.warn("agent action failed: ${e.javaClass.simpleName}")
            ActionResult.NotDone(ActionProblem.Failed)
        }
        if (r is ActionResult.NotDone && (_display.value !== d || !d.alive.value)) return ActionResult.NotDone(ActionProblem.ScreenGone)
        return r
    }

    /**
     * What the agent's latest look at the screen found blocking it (null: the screen was clear,
     * or the run ended). Shown by the floating chat, the notification and the agent screen.
     */
    fun setBlocked(reason: BlockReason?) {
        if (_display.value == null || blocked == reason) return
        blocked = reason
        // The package name may be logged; the app's label is its own text and is not.
        log.info("screen blocked: ${reason?.let { r -> r.javaClass.simpleName + ((r as? BlockReason.ForbiddenApp)?.let { " package=${it.packageName} small=${it.smallWindow}" } ?: "") } ?: "no"}")
        publish()
    }

    /** The user drives (virtual screen: touch forwarding on; direct control: paused). */
    fun takeOver() {
        val d = _display.value ?: return
        if (d.mode == AgentMode.DIRECT_CONTROL) {
            d.holdForUser()
            return
        }
        if (driver == Driver.USER) return
        driver = Driver.USER
        agentAction = null
        log.info("user took over")
        publish()
    }

    /**
     * The only way out of user control. Direct control may refuse (e.g. while locked): see
     * [CoreEvent.ResumeRefused]. While Tapir's own screen holds the task nothing happens here
     * (going back is [returnFromTapir]); once Tapir's screen has left, that hold ends too.
     */
    fun handBack() {
        val d = _display.value ?: return
        if (d.mode == AgentMode.DIRECT_CONTROL) {
            if (!leaveTapirHold(d)) return
            if (d.pause.value == null) return
            scope.launch {
                val r = d.continueAfterPause()
                if (r is ActionResult.NotDone && _display.value === d) _events.tryEmit(CoreEvent.ResumeRefused(r.problem))
            }
            return
        }
        if (driver == Driver.AGENT) return
        driver = Driver.AGENT
        log.info("handed back to the agent")
        publish()
    }

    /**
     * The user just asked the agent for something (sent a message or picked a choice). A paused
     * direct-control session continues: that request is the user's go-ahead. Refusals (still
     * locked, screen off) are left for the agent's actions to explain.
     */
    suspend fun onUserRequest() {
        val d = _display.value ?: return
        if (d.mode != AgentMode.DIRECT_CONTROL) return
        // Sent from Tapir's own screen: the hold stays (the agent may answer from there).
        if (!leaveTapirHold(d)) return
        if (d.pause.value == null) return
        val r = d.continueAfterPause()
        if (r is ActionResult.NotDone) log.info("direct control stays paused: ${r.problem.javaClass.simpleName}")
    }

    // ---- Tapir's own screen ------------------------------------------------------------------

    /**
     * Whether one of Tapir's screens is in front (TapirApp's activity lifecycle; a re-creation for
     * a configuration change is not a change). During a direct session that Tapir's screen has
     * left once, coming to the front holds it ([TapirHold.IN_FRONT]): the module pauses (a call
     * in flight is cancelled by the pilot, a gesture in flight finishes) and the overlay hides.
     * Leaving shows the overlay again; the hold stays until the user goes on.
     */
    fun setTapirInFront(front: Boolean) {
        if (_tapirInFront.value == front) return
        _tapirInFront.value = front
        val d = _display.value?.takeIf { it.mode == AgentMode.DIRECT_CONTROL }
        if (d != null) {
            if (front) {
                when (tapirHold) {
                    TapirHold.NONE -> if (armed && !taskInProgress) {
                        // Nothing to hold: the overlay only steps out of Tapir's way.
                        hidden = true
                        d.setConcealed(true)
                        quietPause(d)
                        log.info("direct: tapir opened, no task; overlay hidden")
                    } else if (armed) {
                        tapirHold = TapirHold.IN_FRONT
                        returnTo = workApp
                        d.holdForUser()
                        d.setConcealed(true)
                        log.info("direct: held, tapir opened (return to ${returnTo ?: "unknown"})")
                    }
                    TapirHold.LEFT, TapirHold.RETURNING -> {
                        // Back in Tapir (also in the middle of going back): held again, as it was.
                        returnJob?.cancel()
                        returnJob = null
                        tapirHold = TapirHold.IN_FRONT
                        d.holdForUser()
                        d.setConcealed(true)
                        log.info("direct: tapir in front again, held")
                    }
                    TapirHold.IN_FRONT -> Unit
                }
            } else {
                armed = true
                if (hidden) {
                    hidden = false
                    d.setConcealed(false)
                    endQuietPause(d)
                }
                if (tapirHold == TapirHold.IN_FRONT || tapirHold == TapirHold.RETURNING) d.setConcealed(false)
                if (tapirHold == TapirHold.IN_FRONT) {
                    tapirHold = TapirHold.LEFT
                    log.info("direct: tapir left without going back; still held")
                }
            }
        }
        publish()
    }

    /**
     * The user goes on (continue) while Tapir's own screen holds the task: Tapir steps aside
     * ([stepAside]), the module resumes, and the app that was in front when Tapir came forward
     * must be in front again; if it is not, it is brought forward as open_app does, and if that
     * does not work the session stays paused and the chat says so ([CoreEvent.ReturnFailed]).
     * Only then the hold ends. If Tapir's screen has left already (the floating chat's
     * continue), the hold just ends; the caller resumes as always ([handBack], [onUserRequest]).
     */
    fun returnFromTapir() {
        val d = _display.value?.takeIf { it.mode == AgentMode.DIRECT_CONTROL } ?: return
        when (tapirHold) {
            TapirHold.NONE, TapirHold.RETURNING -> return
            TapirHold.LEFT -> endTapirHold(d)
            TapirHold.IN_FRONT -> startReturn(d)
        }
    }

    /**
     * Whether a task is in progress ([app.tapir.agent.chat.Conversations.taskInProgress]). Only a
     * task in progress is held by Tapir's screen; a task that ends ends its hold (the overlay
     * stays hidden while Tapir is in front). A task that starts while Tapir is in front starts as
     * any task does: it is not held, and Tapir steps aside at its first action.
     */
    fun setTaskInProgress(inProgress: Boolean) {
        if (taskInProgress == inProgress) return
        taskInProgress = inProgress
        val d = _display.value?.takeIf { it.mode == AgentMode.DIRECT_CONTROL } ?: return
        if (inProgress) {
            if (_tapirInFront.value) {
                // As at a task's start: armed once Tapir's screen has left.
                armed = false
                if (tapirHold == TapirHold.NONE) endQuietPause(d)
            }
        } else if (tapirHold != TapirHold.NONE) {
            log.info("direct: task over; hold ends (was ${tapirHold.name.lowercase()})")
            returnJob?.cancel()
            returnJob = null
            tapirHold = TapirHold.NONE
            returnTo = null
            if (_tapirInFront.value) {
                // Still in Tapir: hidden as without a task; the hold's pause stays, quietly.
                hidden = true
                quiet = d.pause.value == PauseCause.REQUESTED
            } else {
                d.setConcealed(false)
                quiet = true
                endQuietPause(d)
            }
        } else if (hidden) {
            // A reply given while Tapir is in front: quiet again.
            quietPause(d)
        }
        publish()
    }

    private fun quietPause(d: AgentSurface) {
        // Its end not carried out yet: the pause is still there, keep it.
        if (quietEnd?.isActive == true) {
            quietEnd?.cancel()
            quietEnd = null
            quiet = true
            return
        }
        // Paused for a cause of its own (locked, screen off): that pause does it. A requested one
        // may be on its way out: pausing again is harmless.
        if (quiet || d.pause.value.let { it != null && it != PauseCause.REQUESTED }) return
        quiet = true
        d.holdForUser()
    }

    private fun endQuietPause(d: AgentSurface) {
        if (!quiet) return
        quiet = false
        if (d.pause.value != PauseCause.REQUESTED) return
        quietEnd = scope.launch {
            val r = d.continueAfterPause()
            if (r is ActionResult.NotDone) log.info("direct: stays paused after tapir: ${r.problem.javaClass.simpleName}")
            publish()
        }
    }

    private fun held(d: AgentSurface) = d.mode == AgentMode.DIRECT_CONTROL && tapirHold != TapirHold.NONE

    /** False while Tapir's screen holds [d] in front (or is going back); a hold after it left ends here. */
    private fun leaveTapirHold(d: AgentSurface): Boolean = when (tapirHold) {
        TapirHold.IN_FRONT, TapirHold.RETURNING -> false
        TapirHold.LEFT -> true.also { endTapirHold(d) }
        TapirHold.NONE -> true
    }

    private fun endTapirHold(d: AgentSurface) {
        returnJob = null
        tapirHold = TapirHold.NONE
        returnTo = null
        d.setConcealed(false)
        publish()
    }

    private fun startReturn(d: AgentSurface) {
        tapirHold = TapirHold.RETURNING
        publish()
        val target = returnTo
        returnJob = scope.launch {
            log.info("direct return: tapir steps aside")
            _stepAside.tryEmit(Unit)
            val left = withTimeoutOrNull(config.returnLeaveMillis) { _tapirInFront.first { !it } } != null
            if (_display.value !== d || tapirHold != TapirHold.RETURNING) return@launch
            if (!left) {
                log.info("direct return: tapir did not leave; still held")
                tapirHold = TapirHold.IN_FRONT
                returnJob = null
                publish()
                _events.tryEmit(CoreEvent.ReturnFailed(target))
                return@launch
            }
            val resumed = d.continueAfterPause()
            if (_display.value !== d || tapirHold != TapirHold.RETURNING) return@launch
            if (resumed is ActionResult.NotDone) {
                // Locked, screen off, ...: the module's own pause says why from here.
                log.info("direct return: resume refused (${resumed.problem.javaClass.simpleName})")
                endTapirHold(d)
                _events.tryEmit(CoreEvent.ResumeRefused(resumed.problem))
                return@launch
            }
            if (target != null && !showsApp(d, target)) {
                log.info("direct return: bringing back package=$target")
                d.launchApp(target)
                val back = withTimeoutOrNull(config.returnAppMillis) {
                    while (!showsApp(d, target)) {
                        // The user took the screen meanwhile (their touch, the lock): that pause stands.
                        // (REQUESTED is the hold's own, possibly not yet gone from the flow.)
                        if (d.pause.value.let { it != null && it != PauseCause.REQUESTED }) return@withTimeoutOrNull true
                        delay(config.returnPollMillis)
                    }
                    true
                } ?: false
                if (_display.value !== d || tapirHold != TapirHold.RETURNING) return@launch
                if (!back) {
                    log.info("direct return: package=$target not in front; paused")
                    d.holdForUser()
                    endTapirHold(d)
                    _events.tryEmit(CoreEvent.ReturnFailed(target))
                    return@launch
                }
            }
            log.info("direct return: done")
            endTapirHold(d)
        }
    }

    private suspend fun showsApp(d: AgentSurface, packageName: String): Boolean =
        (guarded(d) { d.foregroundApp() } as? ActionResult.Done)?.value == packageName

    /** Whether the agent has work in flight (the chat's turn loop). A direct session with none ends after a short while. */
    fun setAgentWorking(working: Boolean) {
        if (agentWorking == working) return
        agentWorking = working
        scheduleIdleEnd()
    }

    private fun scheduleIdleEnd() {
        idleJob?.cancel()
        idleJob = null
        val d = _display.value ?: return
        if (d.mode != AgentMode.DIRECT_CONTROL || agentWorking) return
        idleJob = scope.launch {
            // The clock runs only while the user is not typing in the floating chat.
            while (true) {
                d.userEngaged.first { !it }
                withTimeoutOrNull(config.directIdleEndMillis) { d.userEngaged.first { it } } ?: break
            }
            if (_display.value === d && !agentWorking) {
                log.info("direct session ${d.id} ends: idle")
                closeDisplay(ScreenCloseCause.IDLE)
                publish()
            }
        }
    }

    /** Releases the agent screen (its apps are destroyed / the direct session ends). The hand stays for the next screen. */
    fun stopScreen() {
        if (_display.value == null) return
        closeDisplay(ScreenCloseCause.STOPPED)
        publish()
    }

    /**
     * Stop in the chat (its stop button, a pause's Stop, the pause bar's End): a virtual agent
     * screen ends as with the notification's Stop ([ScreenCloseCause.STOPPED]). A direct-control
     * session is left to its own rules (it ends by itself when idle).
     */
    fun stopVirtualScreen() {
        if (_display.value?.mode != AgentMode.VIRTUAL_SCREEN) return
        closeDisplay(ScreenCloseCause.STOPPED)
        publish()
    }

    /**
     * Releases a virtual agent screen because Tapir's windows are gone ([AgentWindows]): like
     * [stopScreen], but the task is not stopped by it ([ScreenCloseCause.WINDOWS_CLOSED]).
     * Nothing for a direct-control session.
     */
    fun closeVirtualScreen() {
        if (_display.value?.mode != AgentMode.VIRTUAL_SCREEN) return
        closeDisplay(ScreenCloseCause.WINDOWS_CLOSED)
        publish()
    }

    /** Stops everything: screen, pairing, hand. */
    fun tearDown() {
        closeDisplay(ScreenCloseCause.STOPPED)
        virtualScreen.tearDown()
        directBackend.tearDown()
        publish()
    }

    private fun closeDisplay(cause: ScreenCloseCause?) {
        val d = _display.value ?: return
        _display.value = null
        content.value = ScreenContent.UNKNOWN
        displayWatch?.cancel()
        displayWatch = null
        pauseWatch?.cancel()
        pauseWatch = null
        idleJob?.cancel()
        idleJob = null
        driver = Driver.AGENT
        screenApp = null
        agentAction = null
        blocked = null
        returnJob?.cancel()
        returnJob = null
        tapirHold = TapirHold.NONE
        hidden = false
        quiet = false
        quietEnd?.cancel()
        quietEnd = null
        armed = false
        workApp = null
        returnTo = null
        d.release()
        log.info("agent screen ${d.id} closed (${cause ?: "not started"})")
        if (cause != null) _events.tryEmit(CoreEvent.ScreenClosed(d.mode, cause))
    }

    private fun publish() {
        val mode = modes.mode.value
        val d = _display.value
        val s = if (d != null) {
            val pause = when {
                held(d) -> PauseCause.TAPIR_OPENED
                // Tapir's screen in front without a task: its quiet pause is nobody's business.
                quiet && d.pause.value == PauseCause.REQUESTED -> null
                else -> d.pause.value
            }
            CoreState.ScreenActive(
                mode = d.mode,
                surfaceId = d.id,
                app = screenApp,
                driver = if (pause != null) Driver.USER else driver,
                agentAction = agentAction,
                pause = pause,
                blocked = blocked,
                tapir = if (held(d)) tapirHold else TapirHold.NONE,
            )
        } else {
            CoreState.NoScreen(mode, backendFor(mode).status.value)
        }
        _suggestion.value = suggestionFor(mode, backendFor(mode).status.value, backendFor(mode.other).status.value)
            .takeIf { d == null }
        val old = _state.value
        if (old == s) return
        _state.value = s
        log.info("state ${old.describe()} -> ${s.describe()}")
    }

    private fun CoreState.describe(): String = when (this) {
        is CoreState.ScreenActive -> "ScreenActive($mode, surface=$surfaceId, app=${app?.packageName}, driver=$driver, busy=$agentBusy, pause=$pause, blocked=${blocked?.javaClass?.simpleName}, tapir=$tapir)"
        is CoreState.NoScreen -> "NoScreen($mode, ${backend.describe()})"
    }

    companion object {
        /**
         * The other way of working, if the chosen one cannot work now and the other one could.
         * A suggestion only; the user must accept it.
         */
        fun suggestionFor(selected: AgentMode, selectedStatus: BackendStatus, otherStatus: BackendStatus): AgentMode? =
            if (selectedStatus != BackendStatus.Checking && !selectedStatus.canWorkNow && otherStatus.canWorkNow) selected.other else null
    }
}

/** What a look at the virtual screen's task list found ([TapirCore.noAppShown]). */
private enum class ScreenContent {
    /** Not known: no answer yet for this screen, or the look failed. */
    UNKNOWN,

    /** The display shows no task. */
    EMPTY,

    /** An app's task is on the display. */
    APP,
}

internal fun problemForPause(cause: PauseCause): ActionProblem = when (cause) {
    PauseCause.SCREEN_OFF -> ActionProblem.ScreenOff
    PauseCause.LOCKED -> ActionProblem.Locked
    else -> ActionProblem.Paused(cause)
}

/** For tests and builds without direct control: the service is never on. */
internal object UnavailableDirectGateway : DirectGateway {
    override val state: StateFlow<DirectGatewayState> =
        MutableStateFlow(DirectGatewayState(enabledInSettings = false, connected = false, lastStop = null))

    override suspend fun openSession() =
        app.tapir.agent.direct.core.DirectResult.Refused(app.tapir.agent.direct.core.Refusal.ServiceNotConnected)
}

internal class MemoryModeStore(private var value: String? = null) : ModeStore {
    var writes = 0
        private set

    override fun read() = value
    override fun write(name: String) {
        writes++
        value = name
    }
}
