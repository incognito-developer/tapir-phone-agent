package app.tapir.agent.llm

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import app.tapir.agent.llm.core.EngineState
import app.tapir.agent.llm.core.HoldStarter
import app.tapir.agent.llm.core.HoldStatus
import app.tapir.agent.llm.core.ModelHoldController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Keeps the process at foreground-service priority exactly while a model is loading, loaded or
 * being released, so Android's low-memory killer does not take a multi-GB model away when the
 * app briefly leaves the screen (a file picker, a notification, the home screen).
 *
 * - Off until the app sets [enabled]. Then it starts only as a consequence of a load (the engine
 *   moving to Loading), or when turned on while a model is already loaded.
 * - Android allows the start only while the app may start foreground services (normally: it is
 *   on screen). Otherwise [status] says [HoldStatus.BLOCKED] and nothing else happens; the model
 *   stays loaded without protection. No retry until the next load.
 * - Stops on release, on a failed load, and when the user removes the app's task (the model is
 *   released then). Never sticky: after the process dies nothing restarts it, and a new process
 *   starts with no model loaded.
 * - The notification (low importance, ongoing) says a local model is loaded and offers "Release
 *   model". It shows no model name, prompt or output.
 */
class ModelHold internal constructor(private val app: Context, engineState: StateFlow<EngineState>, scope: CoroutineScope) {
    internal val controller = ModelHoldController(object : HoldStarter {
        override fun start(generation: Int): Boolean = try {
            app.startForegroundService(
                Intent(app, ModelHoldService::class.java).setAction(ModelHoldService.ACTION_HOLD).putExtra(ModelHoldService.EXTRA_GEN, generation),
            )
            true
        } catch (e: ForegroundServiceStartNotAllowedException) {
            false
        } catch (e: IllegalStateException) {
            false
        } catch (e: SecurityException) {
            false
        }

        override fun stop() {
            runCatching { app.stopService(Intent(app, ModelHoldService::class.java)) }
        }
    })

    val status: StateFlow<HoldStatus> get() = controller.status

    var enabled: Boolean
        get() = controller.status.value != HoldStatus.OFF
        set(value) = controller.setEnabled(value)

    init {
        scope.launch {
            engineState.collectLatest { s ->
                // A reload passes through Idle for a moment: stop only if it stays idle, so the
                // service is not stopped and restarted (a restart could be refused off screen).
                if (s == EngineState.Idle || s is EngineState.LoadFailed) delay(STOP_GRACE_MILLIS)
                controller.onEngineState(s)
            }
        }
    }

    internal companion object {
        const val STOP_GRACE_MILLIS = 1_500L
    }
}

/** The foreground service behind [ModelHold]. Internal to the module's mechanism; not exported. */
class ModelHoldService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var generation = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, getString(R.string.tapir_llm_hold_channel), NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val hold = Llm.get(this).hold
        when (intent?.action) {
            ACTION_HOLD -> {
                // startForeground must follow startForegroundService promptly, even when we stop at once.
                if (!goForeground()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                generation = intent.getIntExtra(EXTRA_GEN, -1)
                // A stale start (the model was released meanwhile, or this is a new process): stop.
                if (!hold.controller.shouldRun) stopSelf() else hold.controller.onServiceStarted(generation)
            }
            ACTION_RELEASE -> {
                scope.launch {
                    withContext(NonCancellable) { Llm.get(this@ModelHoldService).engine.release() }
                    // The engine is idle now; ModelHold stops the service. Stop here too if no hold is running.
                    if (generation < 0) stopSelf()
                }
            }
            else -> if (generation < 0) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // The user removed the app from recents: give the memory back instead of holding it.
        scope.launch { withContext(NonCancellable) { Llm.get(this@ModelHoldService).engine.release() } }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        Llm.get(this).hold.controller.onServiceGone(generation)
        scope.cancel()
        super.onDestroy()
    }

    private fun goForeground(): Boolean = try {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIFICATION_ID, n)
        true
    } catch (e: ForegroundServiceStartNotAllowedException) {
        false
    } catch (e: SecurityException) {
        false
    } catch (e: IllegalStateException) {
        false
    }

    private fun buildNotification(): Notification {
        val release = PendingIntent.getService(
            this, 1, Intent(this, ModelHoldService::class.java).setAction(ACTION_RELEASE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 2, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.tapir_llm_ic_model)
            .setContentTitle(getString(R.string.tapir_llm_hold_title))
            .setContentText(getString(R.string.tapir_llm_hold_text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .apply { open?.let { setContentIntent(it) } }
            .addAction(Notification.Action.Builder(null, getString(R.string.tapir_llm_hold_release), release).build())
            .build()
    }

    internal companion object {
        const val ACTION_HOLD = "app.tapir.agent.llm.action.HOLD"
        const val ACTION_RELEASE = "app.tapir.agent.llm.action.RELEASE"
        const val EXTRA_GEN = "gen"
        private const val CHANNEL_ID = "tapir_llm_hold"
        private const val NOTIFICATION_ID = 0x71a5
    }
}
