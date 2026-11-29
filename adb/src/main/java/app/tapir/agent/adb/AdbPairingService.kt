package app.tapir.agent.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import app.tapir.agent.adb.pairing.PairingClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Why the last pairing attempt did not work; shown to the user with [message]. */
enum class PairingProblem(private val text: Int) {
    /** The code did not match the one shown in Settings. The dialog stays open: type it again. */
    WRONG_CODE(R.string.tapir_adb_problem_wrong_code),

    /** The pairing dialog was closed (the pairing service went away). */
    DIALOG_CLOSED(R.string.tapir_adb_problem_dialog_closed),

    /** A code was entered while no pairing dialog was open. */
    NO_DIALOG_YET(R.string.tapir_adb_problem_no_dialog_yet),

    /** The code contains characters other than letters and digits. */
    INVALID_CODE(R.string.tapir_adb_problem_invalid_code),

    /** Wireless debugging is switched off. */
    WIRELESS_DEBUGGING_OFF(R.string.tapir_adb_problem_wireless_debugging_off),

    /** The connection to the pairing service failed or timed out. */
    CONNECTION_FAILED(R.string.tapir_adb_problem_connection_failed),

    /** Pairing did not complete within the service's overall time limit. */
    TIMED_OUT(R.string.tapir_adb_problem_timed_out),

    /** This app's key could not be created or loaded. */
    IDENTITY_UNAVAILABLE(R.string.tapir_adb_problem_identity_unavailable),

    /** Anything else (protocol error, unsupported device). */
    OTHER(R.string.tapir_adb_problem_other);

    /** Localized, user-facing sentence (English and Korean resources). */
    fun message(context: Context): String = context.getString(text)

    companion object {
        fun of(error: AdbException): PairingProblem = when (error) {
            is AdbException.WrongPairingCode -> WRONG_CODE
            is AdbException.PairingServiceNotFound -> DIALOG_CLOSED
            is AdbException.WirelessDebuggingOff -> WIRELESS_DEBUGGING_OFF
            is AdbException.ConnectionLost, is AdbException.Timeout -> CONNECTION_FAILED
            is AdbException.IdentityUnavailable -> IDENTITY_UNAVAILABLE
            else -> OTHER
        }
    }
}

/** State of the pairing flow run by [AdbPairingService]. */
sealed interface PairingState {
    /** Not running. */
    data object Idle : PairingState

    /** Waiting for the user to open "Pair device with pairing code" (watching mDNS). */
    data class Searching(
        @Deprecated("Use problem; this is display text only", ReplaceWith("problem"))
        val lastError: String? = null,
        /** Why the previous attempt failed, if it did. */
        val problem: PairingProblem? = null,
    ) : PairingState

    /** The pairing dialog is open; the notification asks for the code. */
    data class AwaitingCode(
        val endpoint: AdbEndpoint,
        @Deprecated("Use problem; this is display text only", ReplaceWith("problem"))
        val lastError: String? = null,
        /** Why the previous attempt failed, if it did (e.g. [PairingProblem.WRONG_CODE]). */
        val problem: PairingProblem? = null,
    ) : PairingState

    /** A code was submitted and the exchange is running. */
    data class Pairing(val endpoint: AdbEndpoint) : PairingState

    /** Done: the device now trusts this app's key. */
    data class Paired(val deviceGuid: String) : PairingState

    /** Gave up (e.g. timed out waiting for the dialog). */
    data class Failed(val error: AdbException, val problem: PairingProblem = PairingProblem.of(error)) : PairingState
}

/**
 * Controls the pairing foreground service. Android closes the pairing-code dialog as soon as the
 * user leaves Settings, so the code is typed into the notification's inline reply field instead
 * (or passed to [submitCode] by an in-app UI shown over Settings).
 */
object AdbPairing {
    internal val mutableState = MutableStateFlow<PairingState>(PairingState.Idle)

    /** Observable state; survives service restarts within the process. */
    val state: StateFlow<PairingState> = mutableState.asStateFlow()

    /** Starts the flow: foreground service + mDNS watch + notification. Call from a foreground activity. */
    fun start(context: Context) {
        val i = Intent(context, AdbPairingService::class.java).setAction(AdbPairingService.ACTION_START)
        context.startForegroundService(i)
    }

    /** Submits a code typed somewhere other than the notification. */
    fun submitCode(context: Context, code: String) {
        val i = Intent(context, AdbPairingService::class.java)
            .setAction(AdbPairingService.ACTION_CODE)
            .putExtra(AdbPairingService.EXTRA_CODE, code)
        context.startService(i)
    }

    fun stop(context: Context) {
        context.startService(Intent(context, AdbPairingService::class.java).setAction(AdbPairingService.ACTION_STOP))
    }

    /** False if the user blocked notifications (POST_NOTIFICATIONS on 33+): then use [submitCode]. */
    fun notificationsEnabled(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
}

class AdbPairingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var client: AdbClient
    private var watchJob: Job? = null
    private var pairJob: Job? = null
    private var timeoutJob: Job? = null
    private var currentEndpoint: AdbEndpoint? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        client = AdbClient(this)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START, null -> begin()
            ACTION_CODE -> {
                val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY)
                    ?: intent.getStringExtra(EXTRA_CODE)
                if (watchJob == null) begin()
                if (code != null) onCode(code) else refreshNotification()
            }
            ACTION_STOP -> {
                finish(PairingState.Idle)
            }
        }
        return START_NOT_STICKY
    }

    private fun begin() {
        goForeground(buildNotification(PairingState.Searching()))
        if (watchJob != null) return
        setState(PairingState.Searching())
        AdbLog.event(AdbStage.INFO, "pairing service started; waiting for the pairing dialog")
        if (!AdbPairing.notificationsEnabled(this)) {
            AdbLog.event(AdbStage.ERROR, "notifications are blocked: the code cannot be entered from the notification")
        }
        if (client.wirelessDebuggingEnabled() == false) {
            AdbLog.event(AdbStage.INFO, "Wireless debugging is currently off (Settings.Global adb_wifi_enabled=0)")
        }
        watchJob = scope.launch {
            client.discovery.watch(AdbServiceDiscovery.Type.PAIRING).collect { endpoints ->
                val ep = endpoints.lastOrNull()
                currentEndpoint = ep
                val s = AdbPairing.state.value
                if (s is PairingState.Pairing || s is PairingState.Paired) return@collect
                val previous = (s as? PairingState.AwaitingCode)?.problem ?: (s as? PairingState.Searching)?.problem
                if (ep == null) {
                    // The dialog went away while we waited for the code.
                    // lastError keeps its old meaning (an attempt failed) for existing callers.
                    val problem = if (s is PairingState.AwaitingCode) PairingProblem.DIALOG_CLOSED else previous
                    setState(searching(problem, lastErrorFrom = previous))
                } else {
                    AdbLog.event(AdbStage.PAIRING_SERVICE_FOUND, "pairing dialog detected (port ${ep.port}); waiting for the code")
                    setState(awaiting(ep, previous.takeUnless { it == PairingProblem.DIALOG_CLOSED || it == PairingProblem.NO_DIALOG_YET }))
                }
            }
        }
        timeoutJob = scope.launch {
            delay(OVERALL_TIMEOUT_MILLIS)
            if (AdbPairing.state.value !is PairingState.Paired) {
                finish(
                    PairingState.Failed(
                        AdbException.Timeout("pairing not completed within ${OVERALL_TIMEOUT_MILLIS / 60_000} minutes"),
                        PairingProblem.TIMED_OUT,
                    ),
                )
            }
        }
    }

    private fun onCode(code: CharSequence) {
        if (pairJob?.isActive == true) return
        val ep = currentEndpoint
        if (ep == null) {
            setState(searching(PairingProblem.NO_DIALOG_YET))
            return
        }
        try {
            PairingClient.normalizeCode(code).fill(0)
        } catch (_: AdbException) {
            setState(awaiting(ep, PairingProblem.INVALID_CODE))
            return
        }
        setState(PairingState.Pairing(ep))
        pairJob = scope.launch {
            try {
                val guid = client.pair(code, ep)
                setState(PairingState.Paired(guid))
                delay(4_000)
                finish(PairingState.Paired(guid))
            } catch (e: AdbException) {
                val problem = PairingProblem.of(e)
                val stillThere = currentEndpoint
                setState(if (stillThere != null) awaiting(stillThere, problem) else searching(problem))
            }
        }
    }

    // lastError stays filled (localized text) for callers that still read it.
    @Suppress("DEPRECATION")
    private fun searching(problem: PairingProblem?, lastErrorFrom: PairingProblem? = problem) =
        PairingState.Searching(lastErrorFrom?.message(this), problem)

    @Suppress("DEPRECATION")
    private fun awaiting(ep: AdbEndpoint, problem: PairingProblem?) = PairingState.AwaitingCode(ep, problem?.message(this), problem)

    private fun setState(s: PairingState) {
        AdbPairing.mutableState.value = s
        refreshNotification()
    }

    private fun refreshNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(AdbPairing.state.value))
    }

    private fun finish(finalState: PairingState) {
        watchJob?.cancel(); watchJob = null
        timeoutJob?.cancel(); timeoutJob = null
        pairJob?.cancel(); pairJob = null
        AdbPairing.mutableState.value = finalState
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        if (AdbPairing.state.value.let { it is PairingState.Searching || it is PairingState.AwaitingCode || it is PairingState.Pairing }) {
            AdbPairing.mutableState.value = PairingState.Idle
        }
        super.onDestroy()
    }

    private fun goForeground(n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, getString(R.string.tapir_adb_pairing_channel), NotificationManager.IMPORTANCE_HIGH)
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(state: PairingState): Notification {
        val b = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.tapir_adb_ic_pairing)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(state !is PairingState.Paired)
        val stopIntent = PendingIntent.getService(
            this, 2, Intent(this, AdbPairingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.tapir_adb_ic_pairing), getString(R.string.tapir_adb_pairing_stop), stopIntent,
        ).build()
        when (state) {
            is PairingState.Idle, is PairingState.Searching -> {
                b.setContentTitle(getString(R.string.tapir_adb_pairing_searching_title))
                val problem = (state as? PairingState.Searching)?.problem?.message(this)
                b.setContentText(problem ?: getString(R.string.tapir_adb_pairing_searching_text))
                b.style = Notification.BigTextStyle().bigText(
                    (problem?.let { "$it\n" } ?: "") + getString(R.string.tapir_adb_pairing_searching_text),
                )
                b.addAction(stopAction)
            }
            is PairingState.AwaitingCode -> {
                b.setContentTitle(getString(R.string.tapir_adb_pairing_found_title))
                b.setContentText(state.problem?.message(this) ?: getString(R.string.tapir_adb_pairing_found_text))
                val remoteInput = RemoteInput.Builder(KEY_REPLY)
                    .setLabel(getString(R.string.tapir_adb_pairing_code_hint))
                    .build()
                val replyIntent = PendingIntent.getService(
                    this, 1, Intent(this, AdbPairingService::class.java).setAction(ACTION_CODE),
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                val reply = Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.tapir_adb_ic_pairing),
                    getString(R.string.tapir_adb_pairing_enter_code), replyIntent,
                ).addRemoteInput(remoteInput).build()
                b.addAction(reply)
                b.addAction(stopAction)
            }
            is PairingState.Pairing -> {
                b.setContentTitle(getString(R.string.tapir_adb_pairing_running_title))
                b.setProgress(0, 0, true)
            }
            is PairingState.Paired -> {
                b.setContentTitle(getString(R.string.tapir_adb_pairing_done_title))
                b.setContentText(getString(R.string.tapir_adb_pairing_done_text))
            }
            is PairingState.Failed -> {
                b.setContentTitle(getString(R.string.tapir_adb_pairing_failed_title))
                b.setContentText(state.problem.message(this))
            }
        }
        return b.build()
    }

    companion object {
        const val ACTION_START = "app.tapir.agent.adb.action.PAIRING_START"
        const val ACTION_CODE = "app.tapir.agent.adb.action.PAIRING_CODE"
        const val ACTION_STOP = "app.tapir.agent.adb.action.PAIRING_STOP"
        const val EXTRA_CODE = "app.tapir.agent.adb.extra.CODE"
        private const val KEY_REPLY = "tapir_adb_pairing_code"
        private const val CHANNEL_ID = "tapir_adb_pairing"
        private const val NOTIFICATION_ID = 0x7a91
        private const val OVERALL_TIMEOUT_MILLIS = 10 * 60_000L
    }
}
