package app.tapir.agent.settings

import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import app.tapir.agent.R
import app.tapir.agent.llm.Llm
import app.tapir.agent.llm.TransferState
import app.tapir.agent.llm.core.BuiltInModels
import app.tapir.agent.llm.core.EngineState
import app.tapir.agent.llm.core.FailureKind
import app.tapir.agent.llm.core.Hub
import app.tapir.agent.llm.core.InstallState
import app.tapir.agent.llm.core.LlmResult
import app.tapir.agent.llm.core.MemoryFit
import app.tapir.agent.llm.core.ModelEntry
import app.tapir.agent.llm.core.StoreSnapshot
import app.tapir.agent.llm.core.Verification
import app.tapir.agent.ui.settings.BrainOption
import app.tapir.agent.ui.settings.LocalModelFit
import app.tapir.agent.ui.settings.LocalModelRow
import app.tapir.agent.ui.settings.LocalModelStatus
import app.tapir.agent.ui.settings.LocalModelsState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** A `:llm` failure → what the model card or the add field says (null: nothing, e.g. cancelled). Pure. */
internal fun localProblemRes(kind: FailureKind): Int? = when (kind) {
    FailureKind.CANCELLED -> null
    FailureKind.NO_NETWORK, FailureKind.NETWORK_LOST, FailureKind.TIMEOUT, FailureKind.SERVER_ERROR -> R.string.local_problem_network
    FailureKind.METERED_NETWORK -> R.string.local_problem_metered
    FailureKind.NO_SPACE -> R.string.local_problem_space
    FailureKind.CHECKSUM_MISMATCH, FailureKind.SIZE_MISMATCH -> R.string.local_problem_corrupt
    FailureKind.NOT_FOUND -> R.string.local_problem_not_found
    FailureKind.ACCESS_DENIED, FailureKind.GATED -> R.string.local_problem_access
    FailureKind.UNSUPPORTED_FORMAT -> R.string.local_problem_format
    FailureKind.TOO_LARGE -> R.string.local_problem_too_large
    FailureKind.INVALID_ADDRESS, FailureKind.INSECURE_URL, FailureKind.PRIVATE_ADDRESS, FailureKind.TOO_MANY_REDIRECTS ->
        R.string.local_problem_address
    FailureKind.ALREADY_PRESENT -> R.string.local_problem_present
    FailureKind.IMPORT_UNREADABLE -> R.string.local_problem_unreadable
    FailureKind.BACKGROUND_START_BLOCKED -> R.string.local_problem_background
    FailureKind.BUSY_WITH_ANOTHER_JOB -> R.string.local_problem_busy
    FailureKind.NOT_ADVISED_ON_DEVICE -> R.string.local_fit_not_advised
    else -> R.string.local_problem_generic
}

internal fun MemoryFit.toRowFit(): LocalModelFit = when (this) {
    MemoryFit.COMFORTABLE -> LocalModelFit.Comfortable
    MemoryFit.TIGHT -> LocalModelFit.Tight
    MemoryFit.NOT_ADVISED -> LocalModelFit.NotAdvised
    MemoryFit.UNKNOWN -> LocalModelFit.Unknown
}

/**
 * The on-device models behind [app.tapir.agent.ui.settings.LocalModels], on `:llm`: the built-in
 * models are listed (not downloaded), downloads ask before using a metered connection (a second
 * tap on Download), and "Free memory" releases the loaded model. Main thread only.
 *
 * @param localReasoning the saved on/off for on-device thinking; [setLocalReasoning] saves it.
 */
internal class LocalModelsController(
    context: Context,
    private val scope: CoroutineScope,
    private val localReasoning: StateFlow<Boolean>,
    private val setLocalReasoning: (Boolean) -> Unit,
    private val releaseModel: () -> Unit,
) {
    private val c = context.applicationContext
    private val llm = Llm.get(c)

    /** Models the user agreed to download over a metered connection (second tap). */
    private val meteredAsked = HashSet<String>()
    private val problems = MutableStateFlow<Map<String, String>>(emptyMap())
    private val addProblem = MutableStateFlow<String?>(null)
    private val storageLine = MutableStateFlow("")

    private val _state = MutableStateFlow(LocalModelsState(emptyList(), ""))
    val state: StateFlow<LocalModelsState> = _state.asStateFlow()

    init {
        scope.launch {
            // Listed so the user can choose them; nothing is downloaded until they tap Download.
            BuiltInModels.ALL.forEach { llm.addBuiltIn(it.id) }
        }
        scope.launch {
            combine(llm.models, llm.transfers, llm.engineState, problems, addProblem) { m, t, e, p, a -> Inputs(m, t, e, p, a) }
                .combine(localReasoning) { i, r -> i to r }
                .combine(storageLine) { (i, r), s -> Triple(i, r, s) }
                .collect { (i, r, s) -> _state.value = compute(i, r, s) }
        }
        scope.launch {
            llm.models.collect { refreshStorage() }
        }
        scope.launch {
            llm.transfers.collect { t ->
                if (t is TransferState.Finished) {
                    refreshStorage()
                    val id = t.modelId
                    val text = t.failure?.kind?.let(::localProblemRes)?.let(c::getString)
                    if (id != null) problems.value = if (text != null) problems.value + (id to text) else problems.value - id
                    else if (text != null) addProblem.value = text
                }
            }
        }
    }

    private data class Inputs(
        val models: StoreSnapshot,
        val transfer: TransferState,
        val engine: EngineState,
        val problems: Map<String, String>,
        val addProblem: String?,
    )

    fun use(id: String) {
        scope.launch { llm.setActive(id) }
    }

    fun download(id: String) {
        problems.value = problems.value - id
        when (val r = llm.download(id, allowMetered = id in meteredAsked)) {
            is LlmResult.Ok -> Unit
            is LlmResult.Err -> {
                if (r.failure.kind == FailureKind.METERED_NETWORK) meteredAsked += id
                localProblemRes(r.failure.kind)?.let { problems.value = problems.value + (id to c.getString(it)) }
            }
        }
    }

    fun cancel() = llm.cancelTransfer()

    fun delete(id: String) {
        scope.launch {
            llm.delete(id)
            refreshStorage()
        }
    }

    fun unload() = releaseModel()

    /** A Hugging Face repository (owner/name or its address), a Hub file address, or a direct https:// file. */
    fun addAddress(address: String) {
        addProblem.value = null
        scope.launch {
            val hub = Hub.parseAddress(address).getOrNull()
            val r: LlmResult<*> = if (hub != null && hub.path == null) {
                when (val l = llm.listRepository(address)) {
                    is LlmResult.Err -> l
                    is LlmResult.Ok -> {
                        val files = l.value.files
                        when (files.size) {
                            0 -> return@launch run { addProblem.value = c.getString(R.string.local_add_none) }
                            1 -> llm.addFromRepository(l.value, files.single().path)
                            else -> return@launch run { addProblem.value = c.getString(R.string.local_add_several) }
                        }
                    }
                }
            } else {
                llm.addFromUrl(address)
            }
            if (r is LlmResult.Err) addProblem.value = localProblemRes(r.failure.kind)?.let(c::getString)
        }
    }

    /** A .litertlm file the user picked in the system file picker. */
    fun import(uri: Uri) {
        addProblem.value = null
        val r = llm.import(uri)
        if (r is LlmResult.Err) addProblem.value = localProblemRes(r.failure.kind)?.let(c::getString)
    }

    fun setReasoning(id: String) = setLocalReasoning(id == ON)

    private fun refreshStorage() {
        scope.launch {
            val s = llm.storage()
            storageLine.value = c.getString(R.string.local_storage, size(s.modelBytes + s.partialBytes), size(s.freeBytes))
        }
    }

    private fun compute(i: Inputs, reasoningOn: Boolean, storage: String): LocalModelsState {
        val running = i.transfer as? TransferState.Running
        val loaded = (i.engine as? EngineState.Ready)?.model?.modelId
        val rows = i.models.entries.map { e -> row(e, i.models.activeId, running, loaded, i.problems[e.id]) }
        val active = i.models.active
        val options = if (active?.reasoning?.switchable == true) {
            listOf(BrainOption(ON, c.getString(R.string.local_reasoning_on)), BrainOption(OFF, c.getString(R.string.local_reasoning_off)))
        } else {
            emptyList()
        }
        return LocalModelsState(
            models = rows,
            storage = storage,
            reasoning = if (options.isEmpty()) null else if (reasoningOn) ON else OFF,
            reasoningOptions = options,
            addProblem = i.addProblem,
        )
    }

    private fun row(e: ModelEntry, activeId: String?, running: TransferState.Running?, loaded: String?, problem: String?): LocalModelRow {
        // A transfer whose service died leaves DOWNLOADING behind: only a running one counts.
        val transferring = running?.modelId == e.id
        val status = when {
            transferring -> LocalModelStatus.Transferring
            e.installed -> LocalModelStatus.Installed
            e.state == InstallState.FAILED -> LocalModelStatus.Failed
            else -> LocalModelStatus.NotDownloaded
        }
        val progress = running?.takeIf { it.modelId == e.id }?.progress?.let { p ->
            p.totalBytes?.takeIf { it > 0 }?.let { (p.bytes.toDouble() / it).toFloat().coerceIn(0f, 1f) }
        }
        val facts = listOfNotNull(
            e.sizeBytes?.let(::size),
            if (e.installed) c.getString(
                when (e.verification) {
                    Verification.PINNED -> R.string.local_verified
                    Verification.HUB_CHECKSUM_MATCHED -> R.string.local_hub_matched
                    Verification.NOT_VERIFIED -> R.string.local_unverified
                },
            ) else null,
        )
        return LocalModelRow(
            id = e.id,
            name = e.name,
            detail = facts.joinToString(" · "),
            status = status,
            fit = llm.advice(e).fit.toRowFit(),
            active = e.id == activeId,
            progress = progress,
            problem = problem ?: e.lastFailure?.takeIf { status == LocalModelStatus.Failed }?.let(::localProblemRes)?.let(c::getString),
            inMemory = e.id == loaded,
        )
    }

    private fun size(bytes: Long): String = Formatter.formatShortFileSize(c, bytes)

    private companion object {
        const val ON = "on"
        const val OFF = "off"
    }
}
