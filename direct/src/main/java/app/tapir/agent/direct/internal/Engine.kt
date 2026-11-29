package app.tapir.agent.direct.internal

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import app.tapir.agent.direct.ActionPath
import app.tapir.agent.direct.CaptureMode
import app.tapir.agent.direct.CapturedFrame
import app.tapir.agent.direct.CoveredWindow
import app.tapir.agent.direct.DirectConfig
import app.tapir.agent.direct.DirectDiagnostics
import app.tapir.agent.direct.DirectState
import app.tapir.agent.direct.FieldChange
import app.tapir.agent.direct.FieldChangeOutcome
import app.tapir.agent.direct.FieldContent
import app.tapir.agent.direct.FrameMethod
import app.tapir.agent.direct.OverlayMode
import app.tapir.agent.direct.OverlayState
import app.tapir.agent.direct.PanelRoom
import app.tapir.agent.direct.ScrollDirection
import app.tapir.agent.direct.TextMode
import app.tapir.agent.direct.TextOutcome
import app.tapir.agent.direct.WindowSummary
import app.tapir.agent.direct.core.Conditions
import app.tapir.agent.direct.core.DenyList
import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.core.ImeEnter
import app.tapir.agent.direct.core.ElementListBuilder
import app.tapir.agent.direct.core.ElementSource
import app.tapir.agent.direct.core.EnabledServices
import app.tapir.agent.direct.core.Failure
import app.tapir.agent.direct.core.FrameMask
import app.tapir.agent.direct.core.ForegroundPolicy
import app.tapir.agent.direct.core.GatePurpose
import app.tapir.agent.direct.core.GesturePlan
import app.tapir.agent.direct.core.OverlayCapture
import app.tapir.agent.direct.core.OverlayGeometry
import app.tapir.agent.direct.core.PanelPlacement
import app.tapir.agent.direct.core.PauseReason
import app.tapir.agent.direct.core.Refusal
import app.tapir.agent.direct.core.RefusalLog
import app.tapir.agent.direct.core.SessionPhase
import app.tapir.agent.direct.core.SessionStateMachine
import app.tapir.agent.direct.core.StopReason
import app.tapir.agent.direct.core.TouchArbiter
import app.tapir.agent.direct.core.TouchVerdict
import app.tapir.agent.direct.core.UnknownWindowWait
import app.tapir.agent.direct.core.WindowFacts
import app.tapir.agent.direct.core.WindowKind
import app.tapir.agent.direct.model.GestureStroke
import app.tapir.agent.direct.model.IntRect
import app.tapir.agent.direct.model.ScreenElement
import app.tapir.agent.direct.model.ScreenSize
import app.tapir.agent.direct.model.ScreenSnapshot
import app.tapir.agent.direct.model.SnapshotId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * Process-wide direct-control engine. Threads:
 *  - main: service callbacks, overlay windows, touch events, broadcasts, gesture callbacks;
 *  - "tapir-direct" worker: every accessibility query and action (blocking binder calls);
 *  - "tapir-direct-shot": screenshot conversion.
 * [lock] guards the state machine, the touch arbiter and the per-session data. Operations are
 * serialised by [opMutex]. Nothing here reads windows or nodes except inside [op], which first
 * checks that the session is open and active.
 */
internal object Engine : OverlayWindows.Callbacks {
    private val lock = Any()
    private val machine = SessionStateMachine()
    private val arbiter = TouchArbiter()
    private val main = Handler(Looper.getMainLooper())
    private val workerExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "tapir-direct").apply { isDaemon = true } }
    private val worker = workerExecutor.asCoroutineDispatcher()
    private val opMutex = Mutex()

    @Volatile private var service: AccessibilityService? = null
    @Volatile private var appContext: Context? = null
    @Volatile var config = DirectConfig()
        private set
    @Volatile private var policy = ForegroundPolicy(DenyList.standard())
    @Volatile private var sensitiveHandlers: Set<String> = emptySet()
    @Volatile private var geometry = OverlayGeometry.NONE

    // main thread only
    private var overlay: OverlayWindows? = null
    private var screenOffReceiver: Pair<Context, BroadcastReceiver>? = null
    private var settingsObserver: ContentObserver? = null

    // guarded by lock
    private var latestSources: Pair<Long, List<ElementSource>>? = null
    private var frameCache: CachedFrame? = null
    private var gestureSeq = 0L
    private var aliveFlows = HashMap<Long, MutableStateFlow<Boolean>>()

    // worker only
    private var lastDisplayShotAt = 0L

    // diagnostics (shapes and timings only)
    @Volatile private var lastPassThroughSetupMillis = -1L
    @Volatile private var lastHiddenMillis = -1L
    @Volatile private var lastCaptureMethod: FrameMethod? = null

    private val _state = MutableStateFlow(DirectState(enabledInSettings = false, connected = false, session = SessionPhase.None, lastStop = null))
    val state: StateFlow<DirectState> = _state.asStateFlow()
    private val _overlay = MutableStateFlow(OverlayState(shown = false, mode = OverlayMode.CAPSULE, inputFocused = false, pausedBecause = null))
    val overlayState: StateFlow<OverlayState> = _overlay.asStateFlow()

    private class CachedFrame(val sessionId: Long, val epoch: Long, val actions: Long, val at: Long, val frame: CapturedFrame)

    private const val CAPTURE_COALESCE_MILLIS = 500L

    private fun now() = SystemClock.uptimeMillis()

    // ---- configuration and service lifecycle ----------------------------------------------

    fun configure(context: Context, config: DirectConfig) {
        appContext = context.applicationContext
        this.config = config
        rebuildPolicy()
        main.post { registerSettingsObserver() }
        refreshEnabled()
    }

    private fun ensureConfigured(context: Context) {
        if (appContext == null) configure(context, config)
    }

    private fun rebuildPolicy() {
        val ctx = appContext ?: return
        val own = ctx.packageName
        val debuggable = (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val targets = config.testTargets.filter { it.packageName == own }.toSet()
        if (config.testTargets.isNotEmpty() && (!debuggable || targets.size != config.testTargets.size)) {
            DLog.w("test targets ignored: debuggable=$debuggable ownOnly=${targets.size}/${config.testTargets.size}")
        }
        val host = config.deniedByHost
        policy = ForegroundPolicy(
            if (host != null) DenyList.hostDecides(setOf(own), host, config.extraDeniedPackages)
            else DenyList.standard(setOf(own), sensitiveHandlers, config.extraDeniedPackages),
            if (debuggable) targets else emptySet(),
            config.coverSmallDeniedWindows,
        )
    }

    private fun registerSettingsObserver() {
        val ctx = appContext ?: return
        if (settingsObserver != null) return
        val obs = object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean) = refreshEnabled()
        }
        runCatching {
            ctx.contentResolver.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, obs)
            settingsObserver = obs
        }
    }

    private fun refreshEnabled() {
        val ctx = appContext ?: return
        workerExecutor.execute {
            val setting = runCatching { Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) }.getOrNull()
            val enabled = EnabledServices.contains(setting, ctx.packageName, SERVICE_CLASS)
            synchronized(lock) { _state.value = _state.value.copy(enabledInSettings = enabled) }
        }
    }

    private const val SERVICE_CLASS = "app.tapir.agent.direct.DirectAccessibilityService"

    fun isEnabledInSettings(context: Context): Boolean {
        val setting = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        return EnabledServices.contains(setting, context.packageName, SERVICE_CLASS)
    }

    fun onServiceConnected(svc: AccessibilityService) {
        ensureConfigured(svc)
        service = svc
        setEventTypes(svc, 0)
        synchronized(lock) { publish() }
        refreshEnabled()
        workerExecutor.execute {
            sensitiveHandlers = resolveSensitiveHandlers(svc)
            rebuildPolicy()
            DLog.i("connected; sensitive handlers=${sensitiveHandlers.size}")
        }
    }

    /** onUnbind / onDestroy (main thread). Ends any session and removes the overlay now. */
    fun onServiceGone(svc: AccessibilityService) {
        if (service !== svc) return
        stop(null, StopReason.SERVICE_DISCONNECTED)
        teardown() // already on main; the service's window token dies with it
        service = null
        synchronized(lock) { publish() }
        refreshEnabled()
    }

    fun onInterrupt() = pause(PauseReason.SERVICE_INTERRUPTED)

    /** TYPE_WINDOWS_CHANGED, subscribed only while a session is open (main thread). */
    fun onAccessibilityEvent(svc: AccessibilityService, event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return
        val phase = synchronized(lock) { machine.phase }
        if (phase is SessionPhase.None) return
        // Paused too: the user may type in the app meanwhile, and the panel stays above the keyboard.
        refreshKeyboard(svc)
        if (phase !is SessionPhase.Active) return
        workerExecutor.execute {
            val c = conditions(svc)
            when {
                !c.screenInteractive -> pause(PauseReason.SCREEN_OFF)
                c.keyguardLocked -> pause(PauseReason.KEYGUARD)
            }
        }
    }

    /**
     * Reads where the keyboard is (window metadata only, on the worker) and hands its top edge to
     * the panel. Only while a session is open.
     */
    private fun refreshKeyboard(svc: AccessibilityService) {
        workerExecutor.execute {
            if (service !== svc || synchronized(lock) { machine.phase is SessionPhase.None }) return@execute
            val size = screenSizeOrNull(svc) ?: return@execute
            val top = PanelPlacement.imeTop(WindowReader.imeBounds(svc), size)
            main.post { overlay?.onKeyboardWindow(top) }
        }
    }

    private fun setEventTypes(svc: AccessibilityService, types: Int) {
        runCatching {
            val info = svc.serviceInfo ?: return
            if (info.eventTypes != types) {
                info.eventTypes = types
                svc.serviceInfo = info
            }
        }
    }

    private fun conditions(svc: AccessibilityService?): Conditions {
        if (svc == null || service !== svc) return Conditions(false, false, false)
        val pm = svc.getSystemService(PowerManager::class.java)
        val km = svc.getSystemService(KeyguardManager::class.java)
        return Conditions(
            serviceConnected = true,
            screenInteractive = pm?.isInteractive ?: false,
            keyguardLocked = km?.isKeyguardLocked ?: true,
        )
    }

    private fun publish() {
        _state.value = _state.value.copy(connected = service != null, session = machine.phase, lastStop = machine.lastStop)
        val paused = (machine.phase as? SessionPhase.Paused)?.reason
        _overlay.value = _overlay.value.copy(pausedBecause = paused)
    }

    fun diagnostics() = DirectDiagnostics(
        injectedFlagTrusted = synchronized(lock) { arbiter.injectedFlagTrusted },
        lastPassThroughSetupMillis = lastPassThroughSetupMillis,
        lastOverlayHiddenMillis = lastHiddenMillis,
        lastCaptureMethod = lastCaptureMethod,
        deniedRuleCount = policy.denyList.rules.size,
        sensitiveHandlerCount = sensitiveHandlers.size,
    )

    // ---- session lifecycle ----------------------------------------------------------------

    fun aliveFlow(id: Long): StateFlow<Boolean> = synchronized(lock) {
        if (machine.currentId == id) aliveFlows.getOrPut(id) { MutableStateFlow(true) } else MutableStateFlow(false)
    }

    suspend fun openSession(): DirectResult<Long> = opMutex.withLock {
        val svc = service ?: return DirectResult.Refused(Refusal.ServiceNotConnected)
        val c = withContext(worker) { conditions(svc) }
        val opened = synchronized(lock) { machine.open(c).also { publish() } }
        if (opened is SessionStateMachine.OpenResult.Refused) return DirectResult.Refused(opened.refusal)
        val id = (opened as SessionStateMachine.OpenResult.Opened).sessionId
        synchronized(lock) { aliveFlows.getOrPut(id) { MutableStateFlow(true) }.value = true }
        val shown = withContext(Dispatchers.Main) { startSession(svc) }
        if (!shown) {
            stop(id, StopReason.OVERLAY_FAILED)
            return DirectResult.Failed(Failure.OVERLAY_FAILED)
        }
        val ok = synchronized(lock) { machine.overlayShown(id).also { publish() } }
        if (!ok) return DirectResult.Refused(Refusal.NoSession)
        DLog.i("session $id open")
        DirectResult.Ok(id)
    }

    /** Main thread: receiver, event subscription, overlay. False if the overlay did not appear. */
    private suspend fun startSession(svc: AccessibilityService): Boolean {
        if (service !== svc) return false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF) pause(PauseReason.SCREEN_OFF)
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= 33) svc.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else svc.registerReceiver(receiver, filter)
        screenOffReceiver = svc to receiver
        setEventTypes(svc, AccessibilityEvent.TYPE_WINDOWS_CHANGED)

        val windows = OverlayWindows(svc, config.overlay, this, overlayState)
        _overlay.value = OverlayState(shown = true, mode = config.overlay.initialMode, inputFocused = false, pausedBecause = null)
        return try {
            windows.show()
            overlay = windows
            // A keyboard that is already up when the session starts sends no window change.
            refreshKeyboard(svc)
            windows.awaitShown(2_000)
        } catch (e: RuntimeException) {
            DLog.w("overlay could not be added", e)
            false
        }
    }

    fun stop(id: Long?, reason: StopReason) {
        val stoppedId: Long?
        synchronized(lock) {
            val current = machine.currentId
            if (!machine.stop(id, reason)) return
            stoppedId = current
            clearScreenData()
            arbiter.reset()
            aliveFlows.remove(current)?.value = false
            publish()
        }
        DLog.i("session $stoppedId stopped: $reason")
        runOnMain { teardown() }
    }

    /** Main thread. Idempotent. */
    private fun teardown() {
        overlay?.remove()
        overlay = null
        geometry = OverlayGeometry.NONE
        _overlay.value = _overlay.value.copy(shown = false, inputFocused = false, pausedBecause = null)
        screenOffReceiver?.let { (ctx, r) -> runCatching { ctx.unregisterReceiver(r) } }
        screenOffReceiver = null
        service?.let { setEventTypes(it, 0) }
    }

    fun pause(reason: PauseReason) {
        val changed = synchronized(lock) { machine.pause(reason).also { if (it) { clearScreenData(); publish() } } }
        if (changed) {
            DLog.i("paused: $reason")
            runOnMain { overlay?.onSessionState(reason) }
        }
    }

    suspend fun resume(id: Long): DirectResult<Unit> = withContext(worker) {
        val c = conditions(service)
        val refusal = synchronized(lock) { machine.resume(id, c).also { publish() } }
        if (refusal != null) return@withContext DirectResult.Refused(refusal)
        DLog.i("session $id resumed")
        runOnMain { overlay?.onSessionState(null) }
        DirectResult.Ok(Unit)
    }

    /** Drops element sources and the cached frame (left to the GC: a copy may be in progress). */
    private fun clearScreenData() {
        latestSources = null
        frameCache = null
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    // ---- overlay callbacks (main thread) ---------------------------------------------------

    override fun onOutsideTouch(eventTime: Long, injected: Boolean) {
        val v = synchronized(lock) {
            if (machine.phase !is SessionPhase.Active) return
            arbiter.outsideTouch(eventTime, now(), injected, geometry.panelInputFocused)
        }
        handle(v)
    }

    override fun onPanelDown(eventTime: Long) {
        synchronized(lock) { arbiter.panelDown(eventTime) }
    }

    override fun onPanelFocusChanged(focused: Boolean, released: Boolean) {
        if (focused) return
        val v = synchronized(lock) { arbiter.panelFocusLost(now(), released) }
        v?.let(::handle)
    }

    override fun onStopTapped() = stop(null, StopReason.STOPPED_BY_USER)

    override fun onGeometryChanged(geometry: OverlayGeometry) {
        this.geometry = geometry
    }

    override fun onOverlayState(mode: OverlayMode, inputFocused: Boolean, room: PanelRoom?) {
        _overlay.value = _overlay.value.copy(mode = mode, inputFocused = inputFocused, room = room)
    }

    private val resolveRunnable = Runnable { resolveDeferred() }

    private fun handle(v: TouchVerdict) {
        when (v) {
            TouchVerdict.USER -> pause(PauseReason.USER_TOUCH)
            TouchVerdict.OTHER_INJECTED -> pause(PauseReason.OTHER_INPUT)
            TouchVerdict.DEFERRED -> scheduleResolve()
            TouchVerdict.OWN, TouchVerdict.PANEL, TouchVerdict.KEYBOARD -> Unit
        }
    }

    private fun scheduleResolve() {
        val at = synchronized(lock) { arbiter.nextResolveAt() } ?: return
        main.removeCallbacks(resolveRunnable)
        main.postAtTime(resolveRunnable, at + 1)
    }

    private fun resolveDeferred() {
        val v = synchronized(lock) { arbiter.resolve(now()) }
        if (v != null) handle(v)
        if (synchronized(lock) { arbiter.hasDeferred }) scheduleResolve()
    }

    fun withOverlay(block: (OverlayWindows) -> Unit) = runOnMain { overlay?.let(block) }

    // ---- operations -----------------------------------------------------------------------

    private class Op(val svc: AccessibilityService, val id: Long, val epoch: Long)

    /** Serialises, moves to the worker, checks the session and device state, then runs [block]. */
    private suspend fun <T> op(id: Long, block: suspend Op.() -> DirectResult<T>): DirectResult<T> = opMutex.withLock {
        withContext(worker) {
            val svc = service ?: return@withContext DirectResult.Refused(Refusal.ServiceNotConnected)
            val c = conditions(svc)
            var pausedNow: PauseReason? = null
            val (refusal, epoch) = synchronized(lock) {
                val before = machine.phase
                val r = machine.checkAct(id, c)
                if (machine.phase != before) {
                    clearScreenData()
                    publish()
                    pausedNow = (machine.phase as? SessionPhase.Paused)?.reason
                }
                r to machine.epoch
            }
            pausedNow?.let { reason -> runOnMain { overlay?.onSessionState(reason) } }
            if (refusal != null) return@withContext DirectResult.Refused(refusal)
            try {
                Op(svc, id, epoch).block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DLog.w("operation failed", e)
                DirectResult.Failed(Failure.INTERNAL, e.javaClass.simpleName)
            }
        }
    }

    private fun Op.facts(): List<WindowFacts> = WindowReader.facts(svc)

    /**
     * The screen check before anything is read or done. A window without a root (usually one in
     * transition) is asked about again for a short while ([UnknownWindowWait]) before the
     * refusal stands; if the session stopped being active meanwhile, that is the answer.
     */
    private suspend fun Op.gate(purpose: GatePurpose): Gate {
        val screen = screenSizeOrNull(svc)
        val r = waitOutUnknown(purpose, windowsOf = { it.first }) {
            val f = facts()
            val check = policy.screenCheck(f, purpose, screen)
            (f to check.covered) to check.refusal
        }
        val (f, covered) = r.value
        val allowedCovered = if (r.refusal == null) covered else emptyList()
        noteCovered("screen $purpose", allowedCovered)
        return Gate(f, r.refusal, allowedCovered)
    }

    /**
     * What the screen check saw: the windows, the refusal (null: allowed) and, when allowed, the
     * small windows of denied packages it covered (never read or touched; painted over in frames).
     */
    private data class Gate(val facts: List<WindowFacts>, val refusal: Refusal?, val covered: List<WindowFacts>)

    /** [attempt] reads and checks once; [windowsOf] gives the window facts of its value (for the log). */
    private suspend fun <T> Op.waitOutUnknown(
        purpose: GatePurpose,
        windowsOf: (T) -> List<WindowFacts>,
        attempt: () -> Pair<T, Refusal?>,
    ): UnknownWindowWait.Outcome<T> {
        val t0 = now()
        val r = UnknownWindowWait.run(
            attempt = attempt,
            wait = { delay(it) },
            mayRetry = { stillActive() },
            onUnknown = { tries, value ->
                val shapes = UnknownWindowWait.rootless(windowsOf(value))
                DLog.i("unknown window ($purpose, try $tries): rootless=${shapes.size}")
                shapes.forEach { DLog.i("  rootless $it") }
            },
        )
        val millis = now() - t0
        when {
            r.tries == 1 -> Unit
            r.refusal != Refusal.UnknownWindow -> DLog.i("unknown window ($purpose) cleared after ${r.tries} tries, ${millis}ms -> ${r.refusal?.javaClass?.simpleName ?: "allowed"}")
            !stillActive() -> {
                DLog.i("unknown window ($purpose): session no longer active after ${r.tries} tries")
                return UnknownWindowWait.Outcome(r.value, whyNot(), r.tries)
            }
            else -> DLog.i("unknown window ($purpose) still unknown after ${r.tries} tries, ${millis}ms: refused")
        }
        noteCheck("screen $purpose", r.refusal, windowsOf(r.value))
        return r
    }

    private val refusalLog = RefusalLog.Limiter()
    private val coveredLog = RefusalLog.Limiter()

    /** Logs the covered small windows once per change (package names and shapes only). */
    private fun noteCovered(where: String, covered: List<WindowFacts>) {
        val line = RefusalLog.coveredLine(where, covered)
        if (line == null) coveredLog.clear() else coveredLog.take(line)?.let(DLog::i)
    }

    /**
     * Logs a deny refusal once (package, category, that package's window shapes; never titles or
     * text); an allowed answer (null) lets the next identical refusal log again.
     */
    private fun noteCheck(where: String, refusal: Refusal?, windows: List<WindowFacts>) {
        if (refusal == null) {
            refusalLog.clear()
            return
        }
        RefusalLog.line(where, refusal, windows)?.let(refusalLog::take)?.let(DLog::i)
    }

    /** [ForegroundPolicy.checkNodeWindow], logged like the other checks. */
    private fun nodeCheck(w: WindowFacts?): Refusal? =
        policy.checkNodeWindow(w)?.also { noteCheck("node", it, listOfNotNull(w)) }

    private fun launchCheck(pkg: String): Refusal? =
        policy.checkLaunch(pkg)?.also { noteCheck("launch", it, emptyList()) }

    /**
     * Immediately before anything that may change the screen: atomically re-checks that the
     * session is still active and unpaused since the operation began, and records the action
     * (invalidating snapshots and cached frames). Non-null: do not act.
     */
    private fun Op.beginAction(): Refusal? = synchronized(lock) {
        if (!machine.stillActive(id, epoch)) return machine.whyNotActive(id)
        machine.recordAction(id)
        clearScreenData()
        null
    }

    private fun Op.stillActive() = synchronized(lock) { machine.stillActive(id, epoch) }
    private fun Op.whyNot() = synchronized(lock) { machine.whyNotActive(id) }

    fun screenSizeOrNull(context: Context): ScreenSize? {
        val d = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val p = Point()
        @Suppress("DEPRECATION") d.getRealSize(p)
        return ScreenSize(p.x, p.y)
    }

    fun screenSize(): ScreenSize? = service?.let { screenSizeOrNull(it) }

    suspend fun launchApp(id: Long, packageName: String): DirectResult<Unit> = op(id) {
        val (_, refusal) = gate(GatePurpose.NAVIGATE_AWAY)
        refusal?.let { return@op DirectResult.Refused(it) }
        if (geometry.panelInputFocused) return@op DirectResult.Refused(Refusal.PanelHasInputFocus)
        launchCheck(packageName)?.let { return@op DirectResult.Refused(it) }
        val intent = svc.packageManager.getLaunchIntentForPackage(packageName)
            ?: return@op DirectResult.Failed(Failure.APP_NOT_FOUND)
        intent.component?.packageName?.let { pkg -> launchCheck(pkg)?.let { return@op DirectResult.Refused(it) } }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        beginAction()?.let { return@op DirectResult.Refused(it) }
        try {
            svc.startActivity(intent)
            DirectResult.Ok(Unit)
        } catch (e: RuntimeException) {
            DLog.w("launch failed", e)
            DirectResult.Failed(Failure.LAUNCH_FAILED)
        }
    }

    suspend fun globalAction(id: Long, action: Int): DirectResult<Unit> = op(id) {
        val purpose = if (action == AccessibilityService.GLOBAL_ACTION_BACK) GatePurpose.ACT else GatePurpose.NAVIGATE_AWAY
        val (_, refusal) = gate(purpose)
        refusal?.let { return@op DirectResult.Refused(it) }
        // Back would go to the focused window - the panel - and home/recents would take the
        // keyboard away from the user mid-sentence.
        if (geometry.panelInputFocused) return@op DirectResult.Refused(Refusal.PanelHasInputFocus)
        beginAction()?.let { return@op DirectResult.Refused(it) }
        if (svc.performGlobalAction(action)) DirectResult.Ok(Unit) else DirectResult.Failed(Failure.GLOBAL_ACTION_FAILED)
    }

    suspend fun gesture(id: Long, strokes: List<GestureStroke>): DirectResult<Unit> = op(id) { gestureInOp(strokes) }

    private suspend fun Op.gestureInOp(strokes: List<GestureStroke>): DirectResult<Unit> {
        val size = screenSizeOrNull(svc) ?: return DirectResult.Failed(Failure.INTERNAL, "no display")
        GesturePlan.validate(strokes, size)?.let { return DirectResult.Refused(it) }
        val (facts, refusal) = gate(GatePurpose.ACT)
        refusal?.let { return DirectResult.Refused(it) }
        val g = geometry
        for (p in GesturePlan.downPoints(strokes)) {
            policy.checkTarget(facts, p.x, p.y, g)?.let {
                noteCheck("target", it, facts)
                return DirectResult.Refused(it)
            }
        }
        beginAction()?.let { return DirectResult.Refused(it) }
        return dispatchPassingThrough(strokes)
    }

    /**
     * Makes Tapir's panel non-touchable, waits until that is in effect, dispatches, and restores
     * touchability from the gesture's completion/cancel callback (or a watchdog).
     */
    private suspend fun Op.dispatchPassingThrough(strokes: List<GestureStroke>): DirectResult<Unit> {
        val t0 = now()
        val passing = try {
            withContext(Dispatchers.Main) { overlay?.setPassThrough(true) ?: false }
        } catch (e: CancellationException) {
            main.post { overlay?.endPassThrough() }
            throw e
        }
        lastPassThroughSetupMillis = now() - t0
        if (!passing) {
            main.post { overlay?.endPassThrough() }
            return DirectResult.Failed(Failure.OVERLAY_FAILED, "pass-through not confirmed")
        }
        if (!stillActive()) {
            main.post { overlay?.endPassThrough() }
            return DirectResult.Refused(whyNot())
        }
        val desc = buildGesture(strokes)
        val offsets = GesturePlan.expectedDownOffsets(strokes)
        val total = GesturePlan.totalDurationMillis(strokes)
        val gid = synchronized(lock) { ++gestureSeq }
        val outcome: Boolean? = suspendCancellableCoroutine { cont ->
            var done = false
            fun finish(cancelled: Boolean?) {
                if (done) return
                done = true
                synchronized(lock) { arbiter.gestureFinished(gid, now()) }
                overlay?.endPassThrough()
                if (cont.isActive) cont.resume(cancelled)
            }
            val callback = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription) = finish(false)
                override fun onCancelled(gestureDescription: GestureDescription) = finish(true)
            }
            // Registered before dispatch so our own first touch-down can never arrive unexplained.
            synchronized(lock) { arbiter.gestureDispatched(gid, now(), offsets) }
            val accepted = try { svc.dispatchGesture(desc, callback, main) } catch (e: RuntimeException) { false }
            if (!accepted) main.post { finish(null) }
            else main.postDelayed({ finish(true) }, total + 3_000) // watchdog: callback never came
        }
        return when (outcome) {
            false -> DirectResult.Ok(Unit)
            true -> {
                pause(PauseReason.GESTURE_INTERRUPTED)
                DirectResult.Refused(whyNot())
            }
            null -> DirectResult.Failed(Failure.GESTURE_REJECTED)
        }
    }

    private fun buildGesture(strokes: List<GestureStroke>): GestureDescription {
        val b = GestureDescription.Builder()
        for (s in strokes) {
            val path = Path()
            val first = s.points.first()
            path.moveTo(first.x, first.y)
            // A single point needs a zero-length segment: StrokeDescription rejects an empty path.
            if (s.points.size == 1) path.lineTo(first.x, first.y)
            else s.points.drop(1).forEach { path.lineTo(it.x, it.y) }
            b.addStroke(GestureDescription.StrokeDescription(path, s.startMillis, s.durationMillis))
        }
        return b.build()
    }

    suspend fun enterText(id: Long, text: String, mode: TextMode): DirectResult<TextOutcome> = op(id) {
        if (text.length > NodeOps.MAX_TEXT_CHARS) return@op DirectResult.Failed(Failure.INVALID_ARGUMENT, "text too long")
        val (facts, refusal) = gate(GatePurpose.ACT)
        refusal?.let { return@op DirectResult.Refused(it) }
        val allowed = policy.readableWindows(facts, geometry).filter { it.kind != WindowKind.INPUT_METHOD }.map { it.id }.toSet()
        val result = WindowReader.firstOverRoots(svc) { w, root ->
            if (w.id !in allowed) return@firstOverRoots null
            val focus = try { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (_: RuntimeException) { null }
                ?: return@firstOverRoots null
            focus.use { node ->
                nodeCheck(w)?.let { return@firstOverRoots DirectResult.Refused(it) }
                beginAction()?.let { return@firstOverRoots DirectResult.Refused(it) }
                NodeOps.setText(node, text, mode)
            }
        }
        val r = result ?: DirectResult.Refused(Refusal.NoFocusedField)
        DLog.i("text: chars=${text.length} mode=$mode -> ${shape(r)}")
        r
    }

    /**
     * Edits the text of the field that has input focus in the app (not Tapir's panel) in place:
     * [plan] sees its content and returns what to write (null: nothing). See [NodeOps.editText].
     * Logs whether and what kind of write, never text.
     */
    suspend fun editFocusedText(id: Long, plan: (FieldContent) -> FieldChange?): DirectResult<FieldChangeOutcome> = op(id) {
        val (facts, refusal) = gate(GatePurpose.ACT)
        refusal?.let { return@op DirectResult.Refused(it) }
        val allowed = policy.readableWindows(facts, geometry).filter { it.kind != WindowKind.INPUT_METHOD }.map { it.id }.toSet()
        var kind = "none"
        val result = WindowReader.firstOverRoots(svc) { w, root ->
            if (w.id !in allowed) return@firstOverRoots null
            val focus = try { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (_: RuntimeException) { null }
                ?: return@firstOverRoots null
            focus.use { node ->
                nodeCheck(w)?.let { return@firstOverRoots DirectResult.Refused(it) }
                NodeOps.editText(node, { content -> plan(content)?.also { kind = if (it.text == null) "selection" else "text" } }) { beginAction() }
            }
        }
        val r = result ?: DirectResult.Refused(Refusal.NoFocusedField)
        DLog.i("edit: write=$kind -> ${shape(r)}${(r as? DirectResult.Ok)?.value?.let { " exact=${it.exact} placed=${it.selectionPlaced}" } ?: ""}")
        r
    }

    /** Enter (the editor action) on the field that has input focus in the app (not Tapir's panel). */
    suspend fun imeEnter(id: Long): DirectResult<Unit> = op(id) {
        val (facts, refusal) = gate(GatePurpose.ACT)
        refusal?.let { return@op DirectResult.Refused(it) }
        val allowed = policy.readableWindows(facts, geometry).filter { it.kind != WindowKind.INPUT_METHOD }.map { it.id }.toSet()
        val result = WindowReader.firstOverRoots(svc) { w, root ->
            if (w.id !in allowed) return@firstOverRoots null
            val focus = try { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (_: RuntimeException) { null }
                ?: return@firstOverRoots null
            focus.use { node ->
                nodeCheck(w)?.let { return@firstOverRoots DirectResult.Refused(it) }
                val supported = NodeOps.supports(node, AccessibilityAction.ACTION_IME_ENTER)
                if (supported) beginAction()?.let { return@firstOverRoots DirectResult.Refused(it) }
                ImeEnter.outcome(focused = true, supported = supported) { NodeOps.perform(node, AccessibilityAction.ACTION_IME_ENTER) }
            }
        }
        val r = result ?: ImeEnter.outcome(focused = false, supported = false) { false }
        DLog.i("enter -> ${shape(r)}")
        r
    }

    suspend fun readScreen(id: Long): DirectResult<ScreenSnapshot> = op(id) {
        val screen = screenSizeOrNull(svc)
        val read = waitOutUnknown(GatePurpose.READ, windowsOf = { it.first }) {
            val g = geometry
            var refusal: Refusal? = null
            // Covered small windows are denied, so readableWindows leaves them out too.
            val captured = WindowReader.capture(svc) { f ->
                refusal = policy.screenCheck(f, GatePurpose.READ, screen).refusal
                if (refusal != null) null else policy.readableWindows(f, g).map { it.id }.toSet()
            }
            captured to refusal
        }
        read.refusal?.let { return@op DirectResult.Refused(it) }
        val (facts, trees) = read.value
        val size = screenSizeOrNull(svc) ?: return@op DirectResult.Failed(Failure.INTERNAL, "no display")
        val list = ElementListBuilder.build(trees.orEmpty(), facts, IntRect(0, 0, size.width, size.height))
        val token = synchronized(lock) {
            machine.newSnapshot(id, epoch)?.also { latestSources = it.sequence to list.sources }
        } ?: return@op DirectResult.Refused(whyNot())
        DLog.i("read: windows=${trees?.size ?: 0} elements=${list.elements.size} truncated=${list.truncated}")
        DirectResult.Ok(ScreenSnapshot(SnapshotId(id, token.sequence), size, list.foregroundPackage, list.elements, list.truncated, now()))
    }

    private fun Op.sourceFor(snapshot: ScreenSnapshot, number: Int): Pair<ScreenElement, ElementSource>? {
        synchronized(lock) {
            if (snapshot.id.sessionId != id || !machine.isSnapshotCurrent(id, snapshot.id.sequence)) return null
            val sources = latestSources?.takeIf { it.first == snapshot.id.sequence }?.second ?: return null
            val el = snapshot.element(number) ?: return null
            return el to (sources.getOrNull(number - 1) ?: return null)
        }
    }

    /** Click or long-click an element: node action if offered, else a coordinate gesture. */
    suspend fun pressElement(id: Long, snapshot: ScreenSnapshot, number: Int, long: Boolean): DirectResult<ActionPath> = op(id) {
        if (snapshot.element(number) == null) return@op DirectResult.Refused(Refusal.NoSuchElement(number))
        val (el, src) = sourceFor(snapshot, number) ?: return@op DirectResult.Refused(Refusal.StaleSnapshot)
        val (_, refusal) = gate(GatePurpose.ACT)
        refusal?.let { return@op DirectResult.Refused(it) }
        val action = if (long) AccessibilityAction.ACTION_LONG_CLICK else AccessibilityAction.ACTION_CLICK
        val viaNode: DirectResult<ActionPath>? = NodeOps.onElement(svc, src) { w, node ->
            nodeCheck(w)?.let { return@onElement DirectResult.Refused(it) }
            val canFocus = !long && node.isEditable && NodeOps.supports(node, AccessibilityAction.ACTION_FOCUS)
            val canAct = NodeOps.supports(node, action)
            if (!canAct && !canFocus) return@onElement null // fall back to a gesture
            beginAction()?.let { return@onElement DirectResult.Refused(it) }
            if (canFocus) NodeOps.perform(node, AccessibilityAction.ACTION_FOCUS)
            if (!canAct || NodeOps.perform(node, action)) DirectResult.Ok(ActionPath.NODE_ACTION)
            else DirectResult.Failed(Failure.NODE_ACTION_FAILED)
        }
        if (viaNode != null) return@op viaNode
        val hold = if (long) 800L else 50L
        when (val r = gestureInOp(GesturePlan.tap(el.bounds.centerX.toFloat(), el.bounds.centerY.toFloat(), hold))) {
            is DirectResult.Ok -> DirectResult.Ok(ActionPath.COORDINATE_GESTURE)
            is DirectResult.Refused -> r
            is DirectResult.Failed -> r
        }
    }

    suspend fun scrollElement(id: Long, snapshot: ScreenSnapshot, number: Int, direction: ScrollDirection): DirectResult<ActionPath> = op(id) {
        if (snapshot.element(number) == null) return@op DirectResult.Refused(Refusal.NoSuchElement(number))
        val (el, src) = sourceFor(snapshot, number) ?: return@op DirectResult.Refused(Refusal.StaleSnapshot)
        val (_, refusal) = gate(GatePurpose.ACT)
        refusal?.let { return@op DirectResult.Refused(it) }
        val directional = when (direction) {
            ScrollDirection.UP -> AccessibilityAction.ACTION_SCROLL_UP
            ScrollDirection.DOWN -> AccessibilityAction.ACTION_SCROLL_DOWN
            ScrollDirection.LEFT -> AccessibilityAction.ACTION_SCROLL_LEFT
            ScrollDirection.RIGHT -> AccessibilityAction.ACTION_SCROLL_RIGHT
        }
        val generic = if (direction == ScrollDirection.DOWN || direction == ScrollDirection.RIGHT)
            AccessibilityAction.ACTION_SCROLL_FORWARD else AccessibilityAction.ACTION_SCROLL_BACKWARD
        val viaNode: DirectResult<ActionPath>? = NodeOps.onElement(svc, src) { w, node ->
            nodeCheck(w)?.let { return@onElement DirectResult.Refused(it) }
            val a = listOf(directional, generic).firstOrNull { NodeOps.supports(node, it) } ?: return@onElement null
            beginAction()?.let { return@onElement DirectResult.Refused(it) }
            if (NodeOps.perform(node, a)) DirectResult.Ok(ActionPath.NODE_ACTION) else DirectResult.Failed(Failure.NODE_ACTION_FAILED)
        }
        if (viaNode != null) return@op viaNode
        // Content moves with the finger: scrolling DOWN (to later content) swipes up.
        val b = el.bounds
        val (x1, y1, x2, y2) = when (direction) {
            ScrollDirection.DOWN -> listOf(b.centerX, b.top + b.height * 3 / 4, b.centerX, b.top + b.height / 4)
            ScrollDirection.UP -> listOf(b.centerX, b.top + b.height / 4, b.centerX, b.top + b.height * 3 / 4)
            ScrollDirection.RIGHT -> listOf(b.left + b.width * 3 / 4, b.centerY, b.left + b.width / 4, b.centerY)
            ScrollDirection.LEFT -> listOf(b.left + b.width / 4, b.centerY, b.left + b.width * 3 / 4, b.centerY)
        }
        when (val r = gestureInOp(GesturePlan.swipe(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), 400))) {
            is DirectResult.Ok -> DirectResult.Ok(ActionPath.COORDINATE_GESTURE)
            is DirectResult.Refused -> r
            is DirectResult.Failed -> r
        }
    }

    suspend fun setElementText(id: Long, snapshot: ScreenSnapshot, number: Int, text: String, mode: TextMode): DirectResult<TextOutcome> = op(id) {
        if (text.length > NodeOps.MAX_TEXT_CHARS) return@op DirectResult.Failed(Failure.INVALID_ARGUMENT, "text too long")
        if (snapshot.element(number) == null) return@op DirectResult.Refused(Refusal.NoSuchElement(number))
        val (_, src) = sourceFor(snapshot, number) ?: return@op DirectResult.Refused(Refusal.StaleSnapshot)
        val (_, refusal) = gate(GatePurpose.ACT)
        refusal?.let { return@op DirectResult.Refused(it) }
        val r = NodeOps.onElement(svc, src) { w, node ->
            nodeCheck(w)?.let { return@onElement DirectResult.Refused(it) }
            beginAction()?.let { return@onElement DirectResult.Refused(it) }
            NodeOps.setText(node, text, mode)
        } ?: DirectResult.Refused(Refusal.ActionUnsupported)
        DLog.i("element text: chars=${text.length} mode=$mode -> ${shape(r)}")
        r
    }

    suspend fun windows(id: Long): DirectResult<List<WindowSummary>> = op(id) {
        val f = facts()
        val readable = policy.readableWindows(f, geometry).map { it.id }.toSet()
        DirectResult.Ok(f.sortedByDescending { it.layer }.map { w ->
            WindowSummary(w.id, w.kind, w.layer, w.bounds, w.packageName, w.active, w.focused, readable = w.id in readable,
                deniedCategory = w.packageName?.let { pkg -> policy.denyList.match(pkg)?.category })
        })
    }

    // ---- capture --------------------------------------------------------------------------

    suspend fun capture(id: Long, mode: CaptureMode): DirectResult<CapturedFrame> = op(id) {
        val (facts, refusal, covered) = gate(GatePurpose.READ)
        refusal?.let { return@op DirectResult.Refused(it) }
        val t = now()
        val cached = synchronized(lock) {
            frameCache?.takeIf { c -> c.sessionId == id && c.epoch == epoch && c.actions == machine.actions && t - c.at < CAPTURE_COALESCE_MILLIS }
        }
        if (cached != null) {
            return@op DirectResult.Ok(cached.frame.copy(bitmap = cached.frame.bitmap.copy(Bitmap.Config.ARGB_8888, false), method = FrameMethod.COALESCED))
        }
        val size = screenSizeOrNull(svc) ?: return@op DirectResult.Failed(Failure.INTERNAL, "no display")
        val g = geometry
        val keyboard = policy.userKeyboardBounds(facts, g)
        var result: DirectResult<CapturedFrame>? = null
        if (mode == CaptureMode.AUTO && Build.VERSION.SDK_INT >= 34) result = composite(facts, size, g, covered)
        if (result == null) result = displayWithOverlayHidden(size, keyboard, covered)
        val frame = (result as? DirectResult.Ok)?.value
        if (frame != null) {
            if (!stillActive()) {
                frame.bitmap.recycle()
                return@op DirectResult.Refused(whyNot())
            }
            val copy = frame.copy(bitmap = frame.bitmap.copy(Bitmap.Config.ARGB_8888, false))
            synchronized(lock) {
                if (machine.stillActive(id, epoch)) frameCache = CachedFrame(id, epoch, machine.actions, now(), copy)
            }
            lastCaptureMethod = frame.method
            DLog.i("capture: ${frame.bitmap.width}x${frame.bitmap.height} method=${frame.method} masked=${frame.maskedRects.size} covered=${frame.covered.size}")
        }
        result
    }

    /**
     * API 34+: every non-overlay window captured by itself (takeScreenshotOfWindow) and drawn
     * bottom-up at its bounds. Tapir's windows are simply not captured, so nothing flickers.
     * [covered] windows are not captured either; their bounds are painted grey at the end.
     * The wallpaper is not a window here and comes out black. Null: fall back to the display path.
     */
    @androidx.annotation.RequiresApi(34)
    private suspend fun Op.composite(facts: List<WindowFacts>, size: ScreenSize, g: OverlayGeometry, covered: List<WindowFacts>): DirectResult<CapturedFrame>? {
        val coveredIds = covered.map { it.id }.toSet()
        val windows = facts
            .filter { !it.kind.isOverlay && !(it.kind == WindowKind.INPUT_METHOD && g.panelInputFocused) }
            .filter { it.id !in coveredIds }
            .filter { it.bounds.intersect(IntRect(0, 0, size.width, size.height)) != null }
            .sortedBy { it.layer }
        if (windows.isEmpty()) return null
        val out = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.BLACK)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        for (w in windows) {
            when (val shot = Capture.window(svc, w.id)) {
                is Capture.Shot.Ok -> {
                    val b = w.bounds
                    canvas.drawBitmap(shot.bitmap, null, Rect(b.left, b.top, b.right, b.bottom), paint)
                    shot.bitmap.recycle()
                }
                is Capture.Shot.Error -> {
                    out.recycle()
                    if (shot.code == Capture.ERROR_SECURE_WINDOW) return DirectResult.Failed(Failure.CAPTURE_SECURE_CONTENT)
                    DLog.w("window capture failed: code=${shot.code} kind=${w.kind}; using display capture")
                    return null
                }
            }
        }
        val masks = covered.map { it.bounds }
        val frame = paintOver(out, masks, size)
        return DirectResult.Ok(CapturedFrame(frame, FrameMethod.WINDOW_COMPOSITE, masks, coveredOf(covered)))
    }

    private fun coveredOf(covered: List<WindowFacts>) = covered.mapNotNull { w -> w.packageName?.let { CoveredWindow(it, w.bounds) } }

    /**
     * Display screenshot with Tapir's panel and border made transparent for the shortest time we
     * can confirm (one committed frame + two vsyncs before, restored right after). If hiding is not
     * confirmed in time, the panel's rectangle is painted over instead. The user's keyboard while
     * they type in the panel and the [covered] windows are always painted over.
     */
    private suspend fun Op.displayWithOverlayHidden(size: ScreenSize, keyboard: List<IntRect>, covered: List<WindowFacts>): DirectResult<CapturedFrame> {
        repeat(2) { attempt ->
            val wait = Capture.MIN_DISPLAY_INTERVAL_MILLIS - (now() - lastDisplayShotAt)
            if (wait > 0) delay(wait)
            val t0 = now()
            val hidden = try {
                withContext(Dispatchers.Main) { overlay?.setHiddenForCapture() ?: true }
            } catch (e: CancellationException) {
                main.post { overlay?.restoreAfterCapture() }
                throw e
            }
            val g = geometry
            val shot = try {
                Capture.display(svc)
            } finally {
                lastDisplayShotAt = now()
                // Must run even if the caller was cancelled mid-capture.
                withContext(NonCancellable + Dispatchers.Main) { overlay?.restoreAfterCapture() }
                lastHiddenMillis = now() - t0
            }
            when (shot) {
                is Capture.Shot.Ok -> {
                    val masks = OverlayCapture.masks(keyboard, covered.map { it.bounds }, hidden, g)
                    val frame = paintOver(shot.bitmap, masks, size)
                    return DirectResult.Ok(CapturedFrame(frame, FrameMethod.DISPLAY_OVERLAY_HIDDEN, masks, coveredOf(covered)))
                }
                is Capture.Shot.Error -> when {
                    shot.code == Capture.ERROR_SECURE_WINDOW -> return DirectResult.Failed(Failure.CAPTURE_SECURE_CONTENT)
                    shot.code == Capture.ERROR_INTERVAL_TOO_SHORT && attempt == 0 -> Unit // retry once
                    else -> return DirectResult.Failed(Failure.CAPTURE_FAILED, "code ${shot.code}")
                }
            }
        }
        return DirectResult.Failed(Failure.CAPTURE_FAILED, "rate limited")
    }

    /**
     * Paints [rects] (screen pixels) solid grey, rounded outward to whole frame pixels
     * ([FrameMask.pixelRects]). Screenshots arrive immutable, so the frame is copied into a
     * mutable one first when there is anything to paint (the original is recycled); returns the
     * bitmap to use.
     */
    private fun paintOver(bitmap: Bitmap, rects: List<IntRect>, size: ScreenSize): Bitmap {
        val pixels = FrameMask.pixelRects(rects, size, bitmap.width, bitmap.height)
        if (pixels.isEmpty()) return bitmap
        val target = if (bitmap.isMutable) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, true).also { bitmap.recycle() }
        val canvas = Canvas(target)
        val paint = Paint().apply { color = Color.rgb(128, 128, 128); isAntiAlias = false; style = Paint.Style.FILL }
        for (r in pixels) canvas.drawRect(Rect(r.left, r.top, r.right, r.bottom), paint)
        return target
    }

    // ---- helpers ---------------------------------------------------------------------------

    private fun shape(r: DirectResult<*>): String = when (r) {
        is DirectResult.Ok -> "ok(${r.value})"
        is DirectResult.Refused -> "refused(${r.refusal.javaClass.simpleName})"
        is DirectResult.Failed -> "failed(${r.failure})"
    }

    /** Packages that handle sensitive system intents on this device; added to the deny list. */
    @Suppress("DEPRECATION")
    private fun resolveSensitiveHandlers(context: Context): Set<String> {
        val pm = context.packageManager
        val intents = listOf(
            Intent(Settings.ACTION_SETTINGS),
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
            Intent(Settings.ACTION_SECURITY_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES),
            Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS),
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
            Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS),
            Intent(Settings.ACTION_PRIVACY_SETTINGS),
            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
            Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN),
            Intent(DevicePolicyManager.ACTION_SET_NEW_PASSWORD),
            Intent("android.content.pm.action.REQUEST_PERMISSIONS"),
            Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(Uri.parse("content://x/y.apk"), "application/vnd.android.package-archive"),
            Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.parse("package:x.y")),
        )
        val own = context.packageName
        return intents.flatMap { intent ->
            runCatching { pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY) }.getOrDefault(emptyList())
                .mapNotNull { it.activityInfo?.packageName }
        }.filter { it != own }.toSet()
    }

}
