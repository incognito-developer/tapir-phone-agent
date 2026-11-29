package app.tapir.agent.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.tapir.agent.AgentPipHostActivity
import app.tapir.agent.AgentScreenActivity
import app.tapir.agent.MainActivity
import app.tapir.agent.R
import app.tapir.agent.TapirApp
import app.tapir.agent.agentScreenState
import app.tapir.agent.statusLine
import app.tapir.agent.text
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.WaitReason
import app.tapir.agent.ui.agentscreen.AgentScreenState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Runs while a virtual agent screen exists or a task runs (in either way of working, with any
 * model): the ongoing notification (status line, Take over, Stop) and a partial wake lock, so the
 * hand's display keeps being served and a model call is not cut off with the phone's screen off.
 * It follows [TapirCore.state] and the task, and stops itself as soon as neither needs it.
 * While only a direct-control session is open, its notification ([DirectNotification]) is the
 * service's. Not exported.
 */
class AgentScreenService : Service() {
    private val scope = MainScope()
    private var lastStartId = 0
    private var follow: Job? = null
    private var wakeRefresh: Job? = null
    private lateinit var wakeLock: PowerManager.WakeLock

    /** The notification id the service is in the foreground with. */
    private var foregroundId = AgentNotification.ID

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AgentNotification.createChannel(this)
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tapir:agent-screen")
            .apply { setReferenceCounted(false) }
    }

    private fun virtualScreen(s: CoreState): CoreState.ScreenActive? =
        (s as? CoreState.ScreenActive)?.takeIf { it.mode == AgentMode.VIRTUAL_SCREEN }

    private fun directSession(s: CoreState): CoreState.ScreenActive? =
        (s as? CoreState.ScreenActive)?.takeIf { it.mode == AgentMode.DIRECT_CONTROL }

    private fun needed(app: TapirApp): Boolean = virtualScreen(app.core.state.value) != null || app.taskActive.value

    /** Which notification shows the service, and what it says. */
    private fun current(app: TapirApp): Pair<Int, Notification> {
        val s = app.core.state.value
        virtualScreen(s)?.let { return AgentNotification.ID to AgentNotification.build(this, it, app.pilot.state.value) }
        directSession(s)?.let { return DirectNotification.ID to AgentNotification.build(this, it) }
        return AgentNotification.ID to AgentNotification.buildTask(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val app = TapirApp.from(this)
        val (id, n) = current(app)
        // startForegroundService() obliges us to call startForeground() even if nothing needs us any more.
        show(id, n)
        if (!needed(app)) {
            stopNow()
            return START_NOT_STICKY
        }
        holdWakeLock()
        if (follow?.isActive != true) {
            follow = scope.launch {
                // The pilot's state too: the virtual screen's title says what the task is doing.
                combine(app.core.state, app.taskActive, app.pilot.state) { _, _, _ -> }.collect {
                    if (!needed(app)) {
                        stopNow()
                    } else {
                        val (nid, nn) = current(app)
                        if (nid != foregroundId) show(nid, nn) else AgentNotification.post(this@AgentScreenService, nid, nn)
                    }
                }
            }
        }
        // Process death ends the screen (the hand exits with us) and the task waits paused, so never restart by ourselves.
        return START_NOT_STICKY
    }

    private fun show(id: Int, n: Notification) {
        val old = foregroundId
        ServiceCompat.startForeground(this, id, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        foregroundId = id
        // The previous one is no longer the service's; keep it only if direct control still shows it.
        if (old != id && !(old == DirectNotification.ID && directSession(TapirApp.from(this).core.state.value) != null)) {
            NotificationManagerCompat.from(this).cancel(old)
        }
    }

    private fun holdWakeLock() {
        // Bounded so a bug can never hold the CPU forever; refreshed while the service is needed.
        wakeLock.acquire(WAKE_LOCK_MILLIS)
        if (wakeRefresh?.isActive == true) return
        wakeRefresh = scope.launch {
            while (isActive) {
                delay(WAKE_LOCK_REFRESH_MILLIS)
                if (needed(TapirApp.from(this@AgentScreenService))) wakeLock.acquire(WAKE_LOCK_MILLIS)
            }
        }
    }

    private fun stopNow() {
        follow?.cancel()
        follow = null
        wakeRefresh?.cancel()
        wakeRefresh = null
        if (wakeLock.isHeld) wakeLock.release()
        // Direct control's notification stays while its session is open (DirectNotification owns it then).
        val keep = foregroundId == DirectNotification.ID && directSession(TapirApp.from(this).core.state.value) != null
        ServiceCompat.stopForeground(this, if (keep) ServiceCompat.STOP_FOREGROUND_DETACH else ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(lastStartId)
    }

    /** The user removed one of Tapir's tasks from Recents (while the service runs): see [AgentWindows]. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        TapirApp.from(this).windows.removedFromRecents()
    }

    override fun onDestroy() {
        scope.cancel()
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    companion object {
        private const val WAKE_LOCK_MILLIS = 30 * 60_000L
        private const val WAKE_LOCK_REFRESH_MILLIS = 20 * 60_000L

        /**
         * A task is about to run (the user just sent a request or tapped Continue, so Tapir is in
         * front or its floating chat is up). If Android refuses the start, the task runs anyway,
         * without the service.
         */
        fun startForTask(context: Context) {
            val app = context.applicationContext
            try {
                ContextCompat.startForegroundService(app, Intent(app, AgentScreenService::class.java))
            } catch (e: IllegalStateException) {
                // ForegroundServiceStartNotAllowedException (not in the foreground) is one.
                AndroidCoreLog.warn("task service could not start", e)
            } catch (e: SecurityException) {
                AndroidCoreLog.warn("task service could not start", e)
            }
        }
    }
}

/**
 * The ongoing notification of direct control, posted while a session is open (same look as the
 * agent screen's; tap opens Tapir, Stop ends the session). No foreground service: the bound
 * accessibility service keeps the process, and direct control needs no wake lock (it pauses with
 * the screen off). A notification left from a process that died is removed when Tapir starts.
 */
internal object DirectNotification {
    const val ID = 0x7a93

    fun follow(context: Context, scope: CoroutineScope, core: TapirCore) {
        val app = context.applicationContext
        AgentNotification.createChannel(app)
        // Left over from a previous process: the session it showed is gone.
        NotificationManagerCompat.from(app).cancel(ID)
        scope.launch {
            var shown = false
            core.state.collect { s ->
                val direct = (s as? CoreState.ScreenActive)?.takeIf { it.mode == AgentMode.DIRECT_CONTROL }
                if (direct != null) {
                    shown = AgentNotification.post(app, ID, AgentNotification.build(app, direct))
                } else if (shown) {
                    NotificationManagerCompat.from(app).cancel(ID)
                    shown = false
                }
            }
        }
    }
}

/** Notification actions that need no activity. Not exported; only explicit intents reach it. */
class AgentActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_STOP) return
        val app = TapirApp.from(context)
        val core = app.core
        // The task stops with the screen (also when no screen is open yet).
        app.stopTask()
        // A notification that outlived its session (e.g. after a crash) goes too.
        if (core.state.value !is CoreState.ScreenActive) NotificationManagerCompat.from(context).cancel(DirectNotification.ID)
    }

    companion object {
        const val ACTION_STOP = "app.tapir.agent.action.STOP_AGENT_SCREEN"

        fun stopIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context, REQUEST_STOP,
            Intent(context, AgentActionReceiver::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        private const val REQUEST_STOP = 2
    }
}

internal object AgentNotification {
    const val CHANNEL_ID = "tapir_agent_screen"
    const val ID = 0x7a92

    fun createChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID, context.getString(R.string.notification_channel_screen), NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.notification_channel_screen_description)
            setShowBadge(false)
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    /** Posts if notifications are allowed; returns whether it did. */
    fun post(context: Context, id: Int, n: Notification): Boolean {
        val nm = NotificationManagerCompat.from(context)
        if (!nm.areNotificationsEnabled()) return false
        return try {
            @Suppress("MissingPermission")
            nm.notify(id, n)
            true
        } catch (e: SecurityException) {
            AndroidCoreLog.warn("notification not posted", e)
            false
        }
    }

    /**
     * [state] null: the screen just ended (only shown for the moment before the service stops).
     * [pilot]: the task's state, for the virtual screen's title (null: not known).
     */
    fun build(context: Context, state: CoreState.ScreenActive?, pilot: PilotState? = null): Notification {
        val direct = state?.mode == AgentMode.DIRECT_CONTROL
        val stateLabel = context.getString((state?.agentScreenState() ?: AgentScreenState.Stopped).label)
        // A block reads as itself, also during the hand-over it led to (a requested pause).
        val block = state?.blocked?.takeIf { state.pause == null || state.pause == PauseCause.REQUESTED }
        val detail = state?.agentAction
            ?: block?.let { context.text(statusLine(it)) }
            ?: state?.pause?.let { context.getString(pauseLabel(it)) }
            ?: state?.app?.label
        val line = if (detail != null) context.getString(R.string.notification_status, stateLabel, detail) else stateLabel
        val b = ongoing(
            context,
            title = context.getString(notificationTitleRes(direct, pilot)),
            text = line,
            busy = state?.agentBusy == true,
            stop = state != null,
            open = if (direct) MainActivity.openPendingIntent(context) else AgentPipHostActivity.showPendingIntent(context),
        )
        // Direct control has no Take over: touching the screen is taking over.
        if (state != null && !direct && state.driver == Driver.AGENT) {
            b.addAction(0, context.getString(R.string.action_take_over), AgentScreenActivity.takeOverPendingIntent(context))
        }
        if (state != null) {
            b.addAction(0, context.getString(R.string.action_stop), AgentActionReceiver.stopIntent(context))
        }
        return b.build()
    }

    /** A task runs and no agent screen is open yet (the model is thinking): title, one line, Stop. */
    fun buildTask(context: Context): Notification =
        ongoing(
            context,
            title = context.getString(R.string.notification_title_task),
            text = context.getString(R.string.notification_task_text),
            busy = false,
            stop = true,
            open = MainActivity.openPendingIntent(context),
        )
            .addAction(0, context.getString(R.string.action_stop), AgentActionReceiver.stopIntent(context))
            .build()

    /**
     * The ongoing notification's frame, shared by the virtual screen, direct control and the task
     * alone: our own collapsed content ([R.layout.notification_ongoing]: title, status line and,
     * with [stop], a Stop button), so Stop is reachable without expanding it; the expanded form
     * ([R.layout.notification_ongoing_big], a bar while [busy]) has the standard actions the
     * caller adds. Decorated, so the system draws its header, icon and colours in light and dark.
     *
     * No Android 16 "Live Update" promotion: a notification with a custom content view is never
     * promoted, so it is not requested. No ProgressStyle either: a notification has one style,
     * and this one is the decorated custom view (the expanded content has its own bar).
     */
    private fun ongoing(context: Context, title: String, text: String, busy: Boolean, stop: Boolean, open: PendingIntent): NotificationCompat.Builder {
        val collapsed = RemoteViews(context.packageName, R.layout.notification_ongoing).apply {
            setTextViewText(R.id.notification_title, title)
            setTextViewText(R.id.notification_text, text)
            if (stop) {
                setTextViewText(R.id.notification_stop, context.getString(R.string.action_stop))
                setOnClickPendingIntent(R.id.notification_stop, AgentActionReceiver.stopIntent(context))
            } else {
                setViewVisibility(R.id.notification_stop, View.GONE)
            }
        }
        val expanded = RemoteViews(context.packageName, R.layout.notification_ongoing_big).apply {
            setTextViewText(R.id.notification_title, title)
            setTextViewText(R.id.notification_text, text)
            setViewVisibility(R.id.notification_progress, if (busy) View.VISIBLE else View.GONE)
        }
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tapir_screen)
            // Also what accessibility, the lock screen and notification history read.
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(collapsed)
            .setCustomBigContentView(expanded)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
    }

    fun pauseLabel(cause: PauseCause): Int = when (cause) {
        PauseCause.YOUR_TOUCH -> R.string.pause_your_touch
        PauseCause.OTHER_INPUT -> R.string.pause_other_input
        PauseCause.INTERRUPTED -> R.string.pause_interrupted
        PauseCause.SCREEN_OFF -> R.string.pause_screen_off
        PauseCause.LOCKED -> R.string.pause_locked
        PauseCause.SERVICE_INTERRUPTED -> R.string.pause_service_interrupted
        PauseCause.REQUESTED -> R.string.pause_requested
        PauseCause.TAPIR_OPENED -> R.string.pause_tapir_opened
    }
}

/**
 * The ongoing notification's title: direct control's own; for the virtual screen what the task
 * is doing (working, waiting for an answer, waiting for the user to do a step, or none in
 * progress: the screen is just open). The user holding the screen unasked, or an unknown task
 * state, keeps the plain title. Pure (unit-tested).
 */
internal fun notificationTitleRes(direct: Boolean, pilot: PilotState?): Int = when {
    direct -> R.string.notification_title_direct
    pilot == null -> R.string.notification_title
    pilot is PilotState.Working -> R.string.notification_title_working
    pilot is PilotState.WaitingForUser -> when (pilot.reason) {
        WaitReason.QUESTION, WaitReason.CONFIRMATION, WaitReason.APP_ACCESS -> R.string.notification_title_waiting
        WaitReason.HAND_OVER -> R.string.notification_title_hand_over
        WaitReason.USER_IN_CONTROL -> R.string.notification_title
    }
    else -> R.string.notification_title_open
}
