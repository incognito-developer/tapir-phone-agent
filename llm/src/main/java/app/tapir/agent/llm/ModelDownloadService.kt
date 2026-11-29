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
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.OpenableColumns
import app.tapir.agent.llm.core.FailureKind
import app.tapir.agent.llm.core.JobKind
import app.tapir.agent.llm.core.JobPhase
import app.tapir.agent.llm.core.JobProgress
import app.tapir.agent.llm.core.LlmFailure
import app.tapir.agent.llm.core.LlmResult
import app.tapir.agent.llm.core.ModelEntry
import app.tapir.agent.llm.core.RangeDownloader
import app.tapir.agent.llm.core.SafeHttp
import app.tapir.agent.llm.core.err
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

/** The download/import job as the UI sees it. Sizes and states only. */
sealed interface TransferState {
    data object Idle : TransferState

    /** [progress] is null until the job's first step. */
    data class Running(val modelId: String?, val kind: JobKind, val progress: JobProgress?) : TransferState

    /** The last job ended. The entry's state in the catalog says what is on the phone now. */
    data class Finished(val modelId: String?, val kind: JobKind, val failure: LlmFailure?) : TransferState
}

/**
 * Starts and stops [ModelDownloadService]. Every start is a user's action: nothing here runs on a
 * schedule, on boot, or on network changes (the service never restarts itself: START_NOT_STICKY).
 */
object ModelTransfers {
    internal val mutableState = MutableStateFlow<TransferState>(TransferState.Idle)
    val state: StateFlow<TransferState> = mutableState.asStateFlow()

    /**
     * Downloads (or resumes) a catalog entry. Unmetered networks only unless [allowMetered].
     * Call while the app is in the foreground (Android refuses to start the service otherwise).
     */
    fun download(context: Context, modelId: String, allowMetered: Boolean = false): LlmResult<Unit> {
        if (mutableState.value is TransferState.Running) return err(FailureKind.BUSY_WITH_ANOTHER_JOB)
        NetworkGate.check(context, allowMetered)?.let { return err(it) }
        val i = Intent(context, ModelDownloadService::class.java)
            .setAction(ModelDownloadService.ACTION_DOWNLOAD)
            .putExtra(ModelDownloadService.EXTRA_ID, modelId)
            .putExtra(ModelDownloadService.EXTRA_ALLOW_METERED, allowMetered)
        return start(context, i, modelId, JobKind.DOWNLOAD)
    }

    /** Copies a file the user picked (content:// Uri from the system picker) into the store. */
    fun import(context: Context, uri: Uri): LlmResult<Unit> {
        if (mutableState.value is TransferState.Running) return err(FailureKind.BUSY_WITH_ANOTHER_JOB)
        if (uri.scheme != "content") return err(FailureKind.IMPORT_UNREADABLE)
        val i = Intent(context, ModelDownloadService::class.java)
            .setAction(ModelDownloadService.ACTION_IMPORT)
            .setData(uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return start(context, i, null, JobKind.IMPORT)
    }

    fun cancel(context: Context) {
        if (mutableState.value !is TransferState.Running) return
        context.startService(Intent(context, ModelDownloadService::class.java).setAction(ModelDownloadService.ACTION_CANCEL))
    }

    private fun start(context: Context, i: Intent, id: String?, kind: JobKind): LlmResult<Unit> {
        mutableState.value = TransferState.Running(id, kind, null)
        return try {
            context.startForegroundService(i)
            LlmResult.Ok(Unit)
        } catch (e: ForegroundServiceStartNotAllowedException) {
            mutableState.value = TransferState.Finished(id, kind, LlmFailure(FailureKind.BACKGROUND_START_BLOCKED))
            err(FailureKind.BACKGROUND_START_BLOCKED)
        } catch (e: IllegalStateException) {
            mutableState.value = TransferState.Finished(id, kind, LlmFailure(FailureKind.BACKGROUND_START_BLOCKED))
            err(FailureKind.BACKGROUND_START_BLOCKED)
        }
    }
}

/** Network rules for model downloads: any network for small metadata, unmetered for the files. */
internal object NetworkGate {
    /** Null when a download may start now; otherwise why not. */
    fun check(context: Context, allowMetered: Boolean): FailureKind? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return FailureKind.NO_NETWORK
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } ?: return FailureKind.NO_NETWORK
        return reason(caps, allowMetered)
    }

    fun reason(caps: NetworkCapabilities, allowMetered: Boolean): FailureKind? {
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return FailureKind.NO_NETWORK
        val unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED)
        return if (!unmetered && !allowMetered) FailureKind.METERED_NETWORK else null
    }
}

/**
 * Foreground service (type dataSync) that runs one model download or import with a progress
 * notification and a Cancel action. Stops the transfer, keeping the partial file, when the
 * network goes away, becomes metered (unless allowed) or Android's data-sync time limit is hit.
 */
class ModelDownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var progressJob: Job? = null
    private val stopReason = AtomicReference<FailureKind?>(null)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var current: Pair<String?, JobKind>? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, getString(R.string.tapir_llm_transfer_channel), NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DOWNLOAD, ACTION_IMPORT -> {
                // startForeground must follow startForegroundService promptly, even if we refuse.
                goForeground(buildNotification(null))
                if (job != null) return START_NOT_STICKY
                if (intent.action == ACTION_DOWNLOAD) {
                    val id = intent.getStringExtra(EXTRA_ID)
                    if (id == null) { finish(null, JobKind.DOWNLOAD, LlmFailure(FailureKind.UNKNOWN_MODEL)); return START_NOT_STICKY }
                    beginDownload(id, intent.getBooleanExtra(EXTRA_ALLOW_METERED, false))
                } else {
                    val uri = intent.data
                    if (uri == null) { finish(null, JobKind.IMPORT, LlmFailure(FailureKind.IMPORT_UNREADABLE)); return START_NOT_STICKY }
                    beginImport(uri)
                }
            }
            ACTION_CANCEL -> {
                stopReason.compareAndSet(null, FailureKind.CANCELLED)
                if (job == null) stopSelf()
            }
            // A restart without an action (never requested: START_NOT_STICKY) does nothing.
            else -> if (job == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun beginDownload(id: String, allowMetered: Boolean) {
        current = id to JobKind.DOWNLOAD
        NetworkGate.check(this, allowMetered)?.let { finish(id, JobKind.DOWNLOAD, LlmFailure(it)); return }
        watchNetwork(allowMetered)
        acquireWakeLock()
        val llm = Llm.get(this)
        observeProgress(llm)
        job = scope.launch {
            val result = withContext(Dispatchers.IO) {
                llm.awaitStore()
                val downloader = RangeDownloader(SafeHttp(HttpsTransport()))
                llm.store.runDownload(id, downloader) { stopReason.get() }
            }
            finish(id, JobKind.DOWNLOAD, (result as? LlmResult.Err)?.failure)
        }
    }

    private fun beginImport(uri: Uri) {
        current = null to JobKind.IMPORT
        acquireWakeLock()
        val llm = Llm.get(this)
        observeProgress(llm)
        job = scope.launch {
            val result: LlmResult<ModelEntry> = withContext(Dispatchers.IO) {
                llm.awaitStore()
                val (name, size) = queryNameAndSize(uri)
                llm.store.importFile(name ?: "model", size, { contentResolver.openInputStream(uri) ?: throw java.io.IOException() }) {
                    stopReason.get() != null
                }
            }
            finish((result as? LlmResult.Ok)?.value?.id, JobKind.IMPORT, (result as? LlmResult.Err)?.failure)
        }
    }

    /** The picker's display name and size (untrusted; the name is only used for display). */
    private fun queryNameAndSize(uri: Uri): Pair<String?, Long?> = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (!c.moveToFirst()) null to null
            else {
                val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { c.getString(it) }
                val s = c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { c.getLong(it) }?.takeIf { it > 0 }
                n to s
            }
        } ?: (null to null)
    } catch (e: Exception) {
        null to null
    }

    private fun observeProgress(llm: Llm) {
        progressJob = scope.launch {
            llm.store.job.collectLatest { p ->
                val (id, kind) = current ?: return@collectLatest
                if (p != null) ModelTransfers.mutableState.value = TransferState.Running(p.modelId, kind, p)
                else if (ModelTransfers.state.value !is TransferState.Finished) ModelTransfers.mutableState.value = TransferState.Running(id, kind, null)
                notifyProgress(p)
            }
        }
    }

    private var lastNotified = 0L

    private fun notifyProgress(p: JobProgress?) {
        val now = System.currentTimeMillis()
        if (p != null && p.phase == JobPhase.TRANSFERRING && now - lastNotified < 1_000) return
        lastNotified = now
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(p))
    }

    private fun watchNetwork(allowMetered: Boolean) {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                stopReason.compareAndSet(null, FailureKind.NETWORK_LOST)
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                NetworkGate.reason(caps, allowMetered)?.let { stopReason.compareAndSet(null, it) }
            }
        }
        cm.registerDefaultNetworkCallback(cb)
        networkCallback = cb
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tapir:llm-transfer").apply {
            setReferenceCounted(false)
            // Bounded: released at the end of the job at the latest.
            acquire(WAKE_LOCK_MAX_MILLIS)
        }
    }

    /** Android 15+: the data-sync time budget is used up. Stop now; the partial is kept. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopReason.compareAndSet(null, FailureKind.TIME_LIMIT)
        if (job == null) stopSelf()
    }

    private fun finish(id: String?, kind: JobKind, failure: LlmFailure?) {
        ModelTransfers.mutableState.value = TransferState.Finished(id, kind, failure)
        progressJob?.cancel(); progressJob = null
        job = null
        cleanup()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanup() {
        networkCallback?.let { cb -> runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } }
        networkCallback = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        // The process stays; a running job is told to stop (the store keeps the partial).
        stopReason.compareAndSet(null, FailureKind.INTERRUPTED)
        cleanup()
        scope.cancel()
        if (ModelTransfers.state.value is TransferState.Running) {
            val (id, kind) = current ?: (null to JobKind.DOWNLOAD)
            ModelTransfers.mutableState.value = TransferState.Finished(id, kind, LlmFailure(FailureKind.INTERRUPTED))
        }
        super.onDestroy()
    }

    private fun goForeground(n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(NOTIFICATION_ID, n)
    }

    private fun buildNotification(p: JobProgress?): Notification {
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, ModelDownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.tapir_llm_ic_transfer)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.tapir_llm_ic_transfer), getString(R.string.tapir_llm_transfer_cancel), cancel,
                ).build(),
            )
        val name = p?.modelId?.let { id -> Llm.peekName(this, id) }
        when (p?.phase) {
            null, JobPhase.CONNECTING -> {
                b.setContentTitle(getString(R.string.tapir_llm_transfer_starting))
                b.setProgress(0, 0, true)
            }
            JobPhase.TRANSFERRING -> {
                b.setContentTitle(getString(if (p.kind == JobKind.IMPORT) R.string.tapir_llm_transfer_importing else R.string.tapir_llm_transfer_downloading, name ?: ""))
                val total = p.totalBytes
                if (total != null && total > 0) {
                    b.setProgress(1000, (p.bytes * 1000 / total).toInt().coerceIn(0, 1000), false)
                    b.setContentText(getString(R.string.tapir_llm_transfer_bytes, mb(p.bytes), mb(total)))
                } else {
                    b.setProgress(0, 0, true)
                    b.setContentText(getString(R.string.tapir_llm_transfer_bytes_unknown, mb(p.bytes)))
                }
            }
            JobPhase.VERIFYING -> {
                b.setContentTitle(getString(R.string.tapir_llm_transfer_verifying, name ?: ""))
                val total = p.totalBytes
                if (total != null && total > 0) b.setProgress(1000, (p.bytes * 1000 / total).toInt().coerceIn(0, 1000), false)
                else b.setProgress(0, 0, true)
            }
        }
        return b.build()
    }

    private fun mb(bytes: Long) = "%.1f".format(bytes / 1_000_000.0)

    companion object {
        internal const val ACTION_DOWNLOAD = "app.tapir.agent.llm.action.DOWNLOAD"
        internal const val ACTION_IMPORT = "app.tapir.agent.llm.action.IMPORT"
        internal const val ACTION_CANCEL = "app.tapir.agent.llm.action.CANCEL"
        internal const val EXTRA_ID = "id"
        internal const val EXTRA_ALLOW_METERED = "allowMetered"
        private const val CHANNEL_ID = "tapir_llm_transfer"
        private const val NOTIFICATION_ID = 0x71a4
        private const val WAKE_LOCK_MAX_MILLIS = 6L * 60 * 60 * 1000
    }
}
