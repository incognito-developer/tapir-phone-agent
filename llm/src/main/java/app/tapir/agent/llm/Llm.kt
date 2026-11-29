package app.tapir.agent.llm

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import app.tapir.agent.llm.core.Advice
import app.tapir.agent.llm.core.DeviceMemory
import app.tapir.agent.llm.core.EngineState
import app.tapir.agent.llm.core.FailureKind
import app.tapir.agent.llm.core.Hub
import app.tapir.agent.llm.core.HubClient
import app.tapir.agent.llm.core.HubListing
import app.tapir.agent.llm.core.InitMarkers
import app.tapir.agent.llm.core.CapabilitySource
import app.tapir.agent.llm.core.LlmEngine
import app.tapir.agent.llm.core.LlmResult
import app.tapir.agent.llm.core.LoadOptions
import app.tapir.agent.llm.core.LoadedModel
import app.tapir.agent.llm.core.ManagedEngine
import app.tapir.agent.llm.core.ModelEntry
import app.tapir.agent.llm.core.ModelStore
import app.tapir.agent.llm.core.SafeHttp
import app.tapir.agent.llm.core.StorageInfo
import app.tapir.agent.llm.core.StorageLayout
import app.tapir.agent.llm.core.StoreSnapshot
import app.tapir.agent.llm.core.TemplateInspector
import app.tapir.agent.llm.core.err
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

/**
 * The module's entry point: one model store and one engine per process.
 *
 * - Every network request is the direct result of a call the user triggered: [listRepository],
 *   [addFromRepository], [addFromUrl] (Hub addresses only) and [ModelTransfers.download]. Opening
 *   the store, loading a model and generating never touch the network.
 * - Files live in noBackupFilesDir/tapir-llm (app-private, excluded from backup and transfer).
 * - Nothing here runs on the main thread; suspend functions switch to IO or the engine's worker.
 */
class Llm private constructor(context: Context) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opened = CompletableDeferred<Unit>()

    val layout = StorageLayout(File(app.noBackupFilesDir, "tapir-llm"))
    val store = ModelStore(layout)

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "tapir-llm-engine") }.asCoroutineDispatcher()

    val engine: LlmEngine = ManagedEngine(
        backend = LiteRtLmBackend(app.applicationInfo.nativeLibraryDir),
        worker = worker,
        markers = InitMarkers.Files(layout.markers),
        memory = { deviceMemory() },
        cacheDirFor = { id -> layout.cacheDir(id).path },
    )

    /**
     * Foreground-service hold while a model is loading or loaded (see [ModelHold]). Off until the
     * app turns it on; it never starts without a load.
     */
    val hold: ModelHold = ModelHold(app, engine.state, scope)

    val models: StateFlow<StoreSnapshot> get() = store.snapshot
    val engineState: StateFlow<EngineState> get() = engine.state
    val transfers: StateFlow<app.tapir.agent.llm.TransferState> get() = ModelTransfers.state

    init {
        scope.launch {
            try {
                store.open()
            } finally {
                opened.complete(Unit)
            }
        }
    }

    internal suspend fun awaitStore() = opened.await()

    private suspend fun <T> io(block: () -> T): T {
        awaitStore()
        return withContext(Dispatchers.IO) { block() }
    }

    // ------------------------------------------------------------------------------- catalog

    suspend fun addBuiltIn(builtInId: String): LlmResult<ModelEntry> = io { store.addBuiltIn(builtInId) }

    /** Lists a Hugging Face repository (the user typed [address]): supported files only. */
    suspend fun listRepository(address: String): LlmResult<HubListing> = io {
        when (val a = Hub.parseAddress(address)) {
            is LlmResult.Ok -> HubClient(SafeHttp(HttpsTransport())).listing(a.value)
            is LlmResult.Err -> a
        }
    }

    /**
     * Adds [path] from a listing the user looked at. Also reads the repository's chat template
     * (a small request) for the reasoning controls; the file's own template replaces it after
     * download.
     */
    suspend fun addFromRepository(listing: HubListing, path: String): LlmResult<ModelEntry> = io {
        val file = listing.files.firstOrNull { it.path == path } ?: return@io err(FailureKind.INVALID_ADDRESS)
        val template = HubClient(SafeHttp(HttpsTransport())).repoTemplate(listing).getOrNull()
        val reasoning = template?.let { TemplateInspector.inspect(it, CapabilitySource.REPO_TEMPLATE).capability }
        store.addHubFile(listing, file, reasoning)
    }

    /**
     * Adds a direct HTTPS URL. A Hugging Face file URL (…/resolve/<rev>/<file> or …/blob/…) is
     * added as a repository file instead, so the Hub's checksum can be used.
     */
    suspend fun addFromUrl(url: String): LlmResult<ModelEntry> {
        val hub = Hub.parseAddress(url).getOrNull()
        if (url.contains("://") && hub?.path != null) {
            val listing = when (val l = listRepository(url)) {
                is LlmResult.Ok -> l.value
                is LlmResult.Err -> return l
            }
            return addFromRepository(listing, hub.path)
        }
        return io { store.addUrl(url) }
    }

    /** Deletes the model's file, partial download, engine cache and entry (releases it first if loaded). */
    suspend fun delete(id: String): LlmResult<Unit> {
        val loaded = (engine.state.value as? EngineState.Ready)?.model?.modelId
            ?: (engine.state.value as? EngineState.Loading)?.modelId
        if (loaded == id) engine.release()
        return io { store.delete(id) }
    }

    suspend fun setActive(id: String?): LlmResult<Unit> = io { store.setActive(id) }

    suspend fun storage(): StorageInfo = io { store.storage() }

    fun advice(entry: ModelEntry): Advice = store.advice(entry, deviceMemory()?.totalBytes)

    // ---------------------------------------------------------------------------- transfers

    fun download(id: String, allowMetered: Boolean = false): LlmResult<Unit> = ModelTransfers.download(app, id, allowMetered)

    fun import(uri: Uri): LlmResult<Unit> = ModelTransfers.import(app, uri)

    fun cancelTransfer() = ModelTransfers.cancel(app)

    // ------------------------------------------------------------------------------- engine

    /** Loads the active model (releasing any other). */
    suspend fun loadActive(options: LoadOptions = LoadOptions()): LlmResult<LoadedModel> {
        val id = io { store.snapshot.value.activeId } ?: return err(FailureKind.MODEL_NOT_INSTALLED)
        return load(id, options)
    }

    suspend fun load(id: String, options: LoadOptions = LoadOptions()): LlmResult<LoadedModel> {
        val file = when (val f = io { store.modelFile(id) }) {
            is LlmResult.Ok -> f.value
            is LlmResult.Err -> return f
        }
        return engine.load(file, options)
    }

    fun deviceMemory(): DeviceMemory? {
        val am = app.getSystemService(ActivityManager::class.java) ?: return null
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return DeviceMemory(mi.totalMem, mi.availMem)
    }

    companion object {
        @Volatile private var instance: Llm? = null

        fun get(context: Context): Llm = instance ?: synchronized(this) {
            instance ?: Llm(context).also { instance = it }
        }

        /** The display name of a catalog entry, if the store is open (for notifications). */
        internal fun peekName(context: Context, id: String): String? = get(context).store.snapshot.value.entry(id)?.name
    }
}
