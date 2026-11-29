package app.tapir.agent.core

import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.tapir.agent.adb.AdbClient
import app.tapir.agent.adb.AdbPairing
import app.tapir.agent.adb.PairingState
import app.tapir.agent.direct.ActionPath
import app.tapir.agent.direct.CaptureMode
import app.tapir.agent.direct.CapturedFrame
import app.tapir.agent.direct.DirectControl
import app.tapir.agent.direct.DirectSession
import app.tapir.agent.direct.FieldChange
import app.tapir.agent.direct.FieldContent
import app.tapir.agent.direct.ScrollDirection
import app.tapir.agent.direct.TextMode
import app.tapir.agent.direct.TextOutcome
import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.core.PauseReason
import app.tapir.agent.direct.core.SessionPhase
import app.tapir.agent.direct.model.ScreenSize
import app.tapir.agent.direct.model.ScreenSnapshot
import app.tapir.agent.hand.client.HandConnection
import app.tapir.agent.hand.client.HandError
import app.tapir.agent.hand.client.HandLauncher
import app.tapir.agent.hand.client.HandState
import app.tapir.agent.hand.elements.DenyList
import app.tapir.agent.hand.elements.FieldEdit
import app.tapir.agent.hand.elements.ScreenElements
import app.tapir.agent.hand.screen.VirtualScreen
import app.tapir.agent.hand.elements.ScrollDirection as HandScrollDirection
import app.tapir.agent.hand.elements.TextMode as HandTextMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal object AndroidCoreLog : CoreLog {
    const val TAG = "TapirCore"
    override fun info(message: String) {
        Log.i(TAG, message)
    }

    /** The exception's type only: its message and stack trace may carry what an app or server said. */
    override fun warn(message: String, error: Throwable?) {
        Log.w(TAG, if (error == null) message else "$message (${error.javaClass.simpleName})")
    }
}

// ---- virtual screen ------------------------------------------------------------------------

internal class AndroidAdbGateway(context: Context) : AdbGateway {
    private val appContext = context.applicationContext
    private val client by lazy { AdbClient(appContext) }

    override fun wirelessDebuggingEnabled(): Boolean? = client.wirelessDebuggingEnabled()
    override fun developerOptionsEnabled(): Boolean? = client.developerOptionsEnabled()

    override suspend fun startHand(onConnected: () -> Unit) {
        val connection = client.connect()
        try {
            onConnected()
            // The command carries the one-time token: never log it. Default idle timeout (10 min):
            // the hand leaves by itself when nothing uses it, and is started again when needed.
            val command = HandLauncher(appContext).prepareLaunchCommand()
            val result = try {
                connection.exec(command, timeoutMillis = LAUNCH_SHELL_TIMEOUT_MILLIS)
            } catch (e: CancellationException) {
                HandConnection.launchFailed("launch cancelled")
                throw e
            } catch (e: Exception) {
                HandConnection.launchFailed("launch shell failed: ${e.javaClass.simpleName}")
                throw e
            }
            if (result.exitCode != 0) {
                HandConnection.launchFailed("launch shell exited with ${result.exitCode}")
                throw HandLaunchException("launch shell exited with ${result.exitCode}")
            }
        } finally {
            // The hand detached itself (setsid); closing the connection does not stop it.
            // close() is non-blocking (the TLS close runs on the connection's own thread).
            connection.close()
        }
    }

    override suspend fun forgetIdentity() = client.resetIdentity()

    private companion object {
        const val LAUNCH_SHELL_TIMEOUT_MILLIS = 15_000L
    }
}

internal object AndroidHandGateway : HandGateway {
    override val status: Flow<HandStatus> = HandConnection.state.map { it.toStatus() }.distinctUntilChanged()
    override val currentStatus: HandStatus get() = HandConnection.state.value.toStatus()

    override fun launchFailed(reason: String) = HandConnection.launchFailed(reason)
    override fun shutdown() = HandConnection.shutdown()

    override suspend fun createSurface(spec: ScreenSpec, alwaysUnlocked: Boolean): AgentSurface {
        val service = HandConnection.service ?: throw HandError.HandNotAlive("hand is not connected")
        val screen = VirtualScreen.create(
            width = spec.width,
            height = spec.height,
            densityDpi = spec.densityDpi,
            name = "agent",
            // No soft keyboard on the agent screen: it would take input focus from the user.
            options = VirtualScreen.Options(imeHidden = true, alwaysUnlocked = alwaysUnlocked),
            hand = service,
        )
        if (screen.displayId == Display.DEFAULT_DISPLAY) {
            screen.release()
            throw UnsafeSurfaceException("hand returned the main display")
        }
        val iso = screen.isolation
        // Shapes only. Honest about what the platform made of the request.
        AndroidCoreLog.info(
            "display ${screen.displayId}: ownGroup=${iso.ownDisplayGroup} (group=${iso.displayGroupId}, main=${iso.mainDisplayGroupId}) " +
                "alwaysUnlocked requested=${iso.alwaysUnlockedRequested} flag=${iso.alwaysUnlocked} effective=${iso.alwaysUnlockedEffective}",
        )
        if (iso.alwaysUnlockedRequested && !iso.alwaysUnlockedEffective) {
            AndroidCoreLog.warn(
                "alwaysUnlocked was requested but is NOT effective on display ${screen.displayId} " +
                    "(ownGroup=${iso.ownDisplayGroup}, flag=${iso.alwaysUnlocked}): apps on it stop when the phone locks",
            )
        }
        return VirtualScreenSurface(screen)
    }

    private fun HandState.toStatus(): HandStatus = when (this) {
        is HandState.Connected -> HandStatus.Connected
        is HandState.Starting -> HandStatus.Starting
        is HandState.Disconnected -> HandStatus.Disconnected(
            reason,
            idleExit = reason?.startsWith(HandConnection.IDLE_EXIT_REASON_PREFIX) == true,
        )
    }
}

/**
 * The virtual-display implementation of [AgentSurface]: [HandSurface]'s rules over one
 * [VirtualScreen]. Its rule: never act on the main display (id 0); [create][AndroidHandGateway.createSurface]
 * refuses one, and every call re-checks. Failures are the hand's typed [HandError]s, mapped by
 * [problemForHandFailure].
 */
internal class VirtualScreenSurface private constructor(
    /** For the live view in AgentScreenActivity, which is specific to this backend. */
    val screen: VirtualScreen,
    private val impl: HandSurface,
) : AgentSurface by impl {
    constructor(screen: VirtualScreen) : this(
        screen,
        // Tapir's own packages only (the prefix rule covers every app.tapir.agent* build, this
        // app included); every other app follows the user's level (see HandSurface).
        HandSurface(VirtualScreenOps(screen), AndroidCoreLog, DenyList.standard(hostPackage = DenyList.TAPIR_PREFIX)),
    )

    /** The explicit low-level key path (virtual-keyboard characters only). */
    suspend fun typeKeys(text: String): ActionResult<Unit> = impl.typeKeys(text)
}

private class VirtualScreenOps(private val screen: VirtualScreen) : HandScreenOps {
    override val displayId: Int get() = screen.displayId
    override val width: Int get() = screen.size.value.width
    override val height: Int get() = screen.size.value.height
    override val alive: StateFlow<Boolean> get() = screen.alive
    override suspend fun launchApp(packageName: String) = screen.launchApp(packageName)
    override suspend fun closeOnMainDisplay(packageName: String): Int = screen.closeOnMainDisplay(packageName)
    override suspend fun tap(x: Float, y: Float) = screen.tap(x, y)
    override suspend fun longPress(x: Float, y: Float) = screen.longPress(x, y)
    override suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long) = screen.swipe(x1, y1, x2, y2, durationMillis)
    override suspend fun back(): Boolean = screen.back()
    override suspend fun enter(): Boolean = screen.enter()
    override suspend fun typeKeys(text: String) = screen.text(text)
    override suspend fun readElements(): ScreenElements = screen.readElements()
    override suspend fun tapElement(reading: ScreenElements, number: Int, long: Boolean) = screen.tapElement(reading, number, long)
    override suspend fun scrollElement(reading: ScreenElements, number: Int, direction: HandScrollDirection) =
        screen.scrollElement(reading, number, direction)
    override suspend fun setElementText(reading: ScreenElements, number: Int, text: String, mode: HandTextMode) =
        screen.setElementText(reading, number, text, mode)
    override suspend fun setFocusedText(text: String, mode: HandTextMode) = screen.setFocusedText(text, mode)
    override suspend fun editFocusedText(edit: FieldEdit) = screen.editFocusedText(edit)
    override suspend fun capture(): Bitmap = screen.capture()
    override suspend fun topPackage(): String? = screen.topPackage()
    override fun release() = screen.release()
}

internal class AndroidPairingGateway(context: Context) : PairingGateway {
    private val appContext = context.applicationContext
    override val state: StateFlow<PairingState> get() = AdbPairing.state
    override fun start() = AdbPairing.start(appContext)
    override fun stop() = AdbPairing.stop(appContext)
}

// ---- direct control ------------------------------------------------------------------------

internal class AndroidDirectGateway(private val scope: CoroutineScope) : DirectGateway {
    override val state: StateFlow<DirectGatewayState> = DirectControl.state
        .map { DirectGatewayState(it.enabledInSettings, it.connected, it.lastStop) }
        .stateIn(scope, SharingStarted.Eagerly, DirectControl.state.value.let { DirectGatewayState(it.enabledInSettings, it.connected, it.lastStop) })

    override suspend fun openSession(): DirectResult<DirectOps> = when (val r = DirectControl.openSession()) {
        is DirectResult.Ok -> DirectResult.Ok(SessionOps(r.value, scope))
        is DirectResult.Refused -> r
        is DirectResult.Failed -> r
    }
}

/** [DirectOps] over one [DirectSession]; its pause and typing flows stop with the session. */
private class SessionOps(private val s: DirectSession, scope: CoroutineScope) : DirectOps {
    private val job = SupervisorJob(scope.coroutineContext[Job])
    private val own = CoroutineScope(scope.coroutineContext + job)

    override val id: Long get() = s.id
    override val alive: StateFlow<Boolean> get() = s.alive

    override val pauseReason: StateFlow<PauseReason?> = DirectControl.state
        .map { (it.session as? SessionPhase.Paused)?.takeIf { p -> p.sessionId == s.id }?.reason }
        .distinctUntilChanged()
        .stateIn(own, SharingStarted.Eagerly, null)

    override val panelTyping: StateFlow<Boolean> = DirectControl.overlay
        .map { it.inputFocused }
        .distinctUntilChanged()
        .stateIn(own, SharingStarted.Eagerly, DirectControl.overlay.value.inputFocused)

    init {
        own.launch {
            s.alive.first { !it }
            job.cancel()
        }
    }

    override fun screenSize(): ScreenSize? = s.screenSize()
    override suspend fun launchApp(packageName: String) = s.launchApp(packageName)
    override suspend fun tap(x: Float, y: Float) = s.tap(x, y)
    override suspend fun longPress(x: Float, y: Float) = s.longPress(x, y)
    override suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long) = s.swipe(x1, y1, x2, y2, durationMillis)
    override suspend fun back() = s.back()
    override suspend fun imeEnter() = s.imeEnter()
    override suspend fun home() = s.home()
    override suspend fun windows() = s.windows()
    override suspend fun enterText(text: String, mode: TextMode): DirectResult<TextOutcome> = s.enterText(text, mode)
    override suspend fun editFocusedText(plan: (FieldContent) -> FieldChange?) = s.editFocusedText(plan)
    override suspend fun readScreen(): DirectResult<ScreenSnapshot> = s.readScreen()
    override suspend fun tapElement(snapshot: ScreenSnapshot, number: Int, long: Boolean): DirectResult<ActionPath> =
        if (long) s.longPressElement(snapshot, number) else s.tapElement(snapshot, number)
    override suspend fun scrollElement(snapshot: ScreenSnapshot, number: Int, direction: ScrollDirection) = s.scrollElement(snapshot, number, direction)
    override suspend fun setElementText(snapshot: ScreenSnapshot, number: Int, text: String, mode: TextMode) = s.setElementText(snapshot, number, text, mode)
    override suspend fun capture(): DirectResult<CapturedFrame> = s.capture(CaptureMode.AUTO)
    override fun pause() = s.pause()
    override suspend fun resume() = s.resume()
    override fun setConcealed(concealed: Boolean) = s.setConcealed(concealed)
    override fun close() = s.close()
}

// ---- environment ---------------------------------------------------------------------------

internal class AndroidCoreEnvironment(context: Context) : CoreEnvironment {
    private val appContext = context.applicationContext
    private val prefs by lazy { appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private var observer: ContentObserver? = null

    override val ownPackageName: String = appContext.packageName

    override fun notificationsEnabled(): Boolean = NotificationManagerCompat.from(appContext).areNotificationsEnabled()

    override fun isPaired(): Boolean = prefs.getBoolean(KEY_PAIRED, false)

    override fun setPaired(paired: Boolean) {
        prefs.edit().putBoolean(KEY_PAIRED, paired).apply()
    }

    /**
     * The phone's own screen size (portrait), read from the main display and capped at
     * [MAX_SHORT_SIDE] px on the short side. Reading display 0 is the only thing done with it.
     */
    override fun screenSpec(): ScreenSpec {
        val main = appContext.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            ?: return ScreenSpec(1080, 2340, 420)
        // getRealMetrics is deprecated in favour of WindowMetrics, which needs a UI context; this
        // is called from the app-scoped core, and the real (logical) size is exactly what we want.
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        main.getRealMetrics(metrics)
        val dpi = metrics.densityDpi
        val short = min(metrics.widthPixels, metrics.heightPixels)
        val long = max(metrics.widthPixels, metrics.heightPixels)
        if (short <= 0 || long <= 0 || dpi <= 0) return ScreenSpec(1080, 2340, 420)
        val scale = min(1f, MAX_SHORT_SIDE.toFloat() / short)
        return ScreenSpec(
            width = (short * scale).roundToInt(),
            height = (long * scale).roundToInt(),
            densityDpi = (dpi * scale).roundToInt().coerceIn(120, 640),
        )
    }

    override fun observeSettings(onChange: () -> Unit) {
        if (observer != null) return
        val o = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = onChange()
        }
        val resolver = appContext.contentResolver
        resolver.registerContentObserver(Settings.Global.getUriFor(ADB_WIFI_ENABLED), false, o)
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED), false, o)
        observer = o
    }

    private companion object {
        const val PREFS = "tapir_core"
        const val KEY_PAIRED = "paired"
        const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
        const val MAX_SHORT_SIDE = 1080
    }
}

/** The chosen way of working, in SharedPreferences (survives process death and updates). */
internal class PrefsModeStore(context: Context) : ModeStore {
    private val prefs = context.applicationContext.getSharedPreferences("tapir_settings", Context.MODE_PRIVATE)
    override fun read(): String? = prefs.getString(KEY, null)
    override fun write(name: String) {
        prefs.edit().putString(KEY, name).apply()
    }

    private companion object {
        const val KEY = "work_mode"
    }
}

/**
 * Virtual screen: starts [AgentScreenService] (foreground service + wake lock), which stops itself
 * when the screen ends. Direct control needs no foreground service (the bound accessibility
 * service keeps the process); its ongoing notification is posted by [DirectNotification].
 */
internal class ServiceSessionListener(context: Context) : ScreenSessionListener {
    private val appContext = context.applicationContext

    override fun onSessionStarted(mode: AgentMode): Boolean {
        if (mode == AgentMode.DIRECT_CONTROL) return true
        return try {
            ContextCompat.startForegroundService(appContext, Intent(appContext, AgentScreenService::class.java))
            true
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (Tapir not in the foreground) is one.
            AndroidCoreLog.warn("agent screen service could not start", e)
            false
        }
    }
}
