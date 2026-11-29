package app.tapir.agent.lab.llm

import android.content.Context
import android.net.Uri
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import app.tapir.agent.llm.Llm
import app.tapir.agent.llm.TransferState
import app.tapir.agent.llm.core.AcceleratorPreference
import app.tapir.agent.llm.core.Advice
import app.tapir.agent.llm.core.BuiltInModels
import app.tapir.agent.llm.core.ChatMessage
import app.tapir.agent.llm.core.EngineState
import app.tapir.agent.llm.core.GenerationEvent
import app.tapir.agent.llm.core.GenerationParams
import app.tapir.agent.llm.core.GenerationStats
import app.tapir.agent.llm.core.HubListing
import app.tapir.agent.llm.core.ImageInput
import app.tapir.agent.llm.core.LlmFailure
import app.tapir.agent.llm.core.LlmResult
import app.tapir.agent.llm.core.LlmSession
import app.tapir.agent.llm.core.LoadOptions
import app.tapir.agent.llm.core.LoadedModel
import app.tapir.agent.llm.core.ModelEntry
import app.tapir.agent.llm.core.ReasoningCapability
import app.tapir.agent.llm.core.ReasoningChoice
import app.tapir.agent.llm.core.ReasoningSupport
import app.tapir.agent.llm.core.SessionOptions
import app.tapir.agent.llm.core.SourceKind
import app.tapir.agent.llm.core.ThoughtFormat
import app.tapir.agent.llm.core.TurnMode
import app.tapir.agent.llm.core.Verification
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.tapir.agent.llm.core.InputFiles
import java.io.File
import java.util.Locale

/**
 * Lab state and text commands, shared by LabActivity (buttons) and LabCommandProvider
 * (`adb shell content call ...`).
 *
 * Privacy: logcat gets the command verb and OK/FAILED with a failure kind only - never arguments
 * (prompts, addresses, URLs), model output, thoughts or file names. Model output leaves the app
 * only through the explicit "show answer" / "show thought" commands, as the shell call's result.
 *
 * Network: only "repo", "url" (Hugging Face file URLs, which are listed first) and "download"
 * touch the network, each as the direct result of that command.
 */
object LabController {
    const val TAG = "TapirLlmLab"

    /** The fixed system prompt of the cached-prefix session ("session on"). */
    private const val SESSION_SYSTEM = "You are a concise assistant. Answer in at most three sentences."

    private val scope: CoroutineScope = MainScope()
    private lateinit var llm: Llm

    private val _lastResult = MutableStateFlow("")
    val lastResult: StateFlow<String> = _lastResult.asStateFlow()

    private val _thought = MutableStateFlow("")
    val thought: StateFlow<String> = _thought.asStateFlow()
    private val _answer = MutableStateFlow("")
    val answer: StateFlow<String> = _answer.asStateFlow()

    /** One line about the running or last turn: counts, timing, rates (no text). */
    private val _turn = MutableStateFlow("no turn yet")
    val turn: StateFlow<String> = _turn.asStateFlow()

    private val _loadInfo = MutableStateFlow("not loaded")
    val loadInfo: StateFlow<String> = _loadInfo.asStateFlow()

    /** The reasoning choice for the next conversation; only what the loaded template offers. */
    private val _reasoning = MutableStateFlow(ReasoningChoice.DEFAULT)
    val reasoning: StateFlow<ReasoningChoice> = _reasoning.asStateFlow()

    private val _listing = MutableStateFlow<HubListing?>(null)
    val listing: StateFlow<HubListing?> = _listing.asStateFlow()

    /** One attached image: [label] is shown on screen and in shell results, never logged. */
    class Attached(val label: String, val bytes: ByteArray)

    /** Images for the next turn, in the order they are sent. */
    private val _images = MutableStateFlow<List<Attached>>(emptyList())
    val images: StateFlow<List<Attached>> = _images.asStateFlow()

    /** Per-turn image-token budget; null = the load's. Only values the loaded model offers. */
    private val _imageBudget = MutableStateFlow<Int?>(null)
    val imageBudget: StateFlow<Int?> = _imageBudget.asStateFlow()

    /** Longer-edge cap (px) applied to images before they are sent; null = send as attached. */
    private val _resize = MutableStateFlow<Int?>(null)
    val resize: StateFlow<Int?> = _resize.asStateFlow()

    private val _useSession = MutableStateFlow(false)
    val useSession: StateFlow<Boolean> = _useSession.asStateFlow()

    var allowMetered = false
    private var genJob: Job? = null
    private var session: LlmSession? = null
    private var sessionChoice: ReasoningChoice? = null
    private var lastStats: GenerationStats? = null

    val commands = listOf(
        "status", "list", "storage", "mem",
        "builtin gemma-4-e2b", "builtin gemma-4-e4b",
        "repo <owner/name>", "addrepo <index>", "url <https-url>",
        "download <id>", "download <id> metered", "cancel", "delete <id>", "active <id>",
        "load [auto|gpu|cpu|npu] [vision] [ctx=N] [images=N] [budget=N] [force]", "release",
        "think on|off|default", "level <value>|default", "session on|off",
        "ask <prompt>", "stop", "abandon", "stats", "show answer", "show thought", "clearimage",
        "files", "attach <name> [<name>…]", "budget <tokens>|default", "resize <px>|off", "imagecost [<prompt>]",
        "hold on|off", "alive",
    )

    /** When the current model became ready (elapsedRealtime), for "alive". */
    private var loadedAt: Long? = null
    private var loadedModelSeen: LoadedModel? = null

    fun init(context: Context) {
        if (::llm.isInitialized) return
        llm = Llm.get(context.applicationContext)
        // The lab holds a loaded model in the foreground by default ("hold off" to compare).
        llm.hold.enabled = true
        scope.launch {
            llm.engineState.collect { s ->
                val m = (s as? EngineState.Ready)?.model
                when {
                    m != null && m !== loadedModelSeen -> { loadedModelSeen = m; loadedAt = SystemClock.elapsedRealtime() }
                    m == null && s !is EngineState.Loading -> { loadedModelSeen = null; loadedAt = null }
                }
            }
        }
    }

    fun llmOf(context: Context): Llm { init(context); return llm }

    suspend fun run(context: Context, cmd: String): String = withContext(Dispatchers.Main.immediate) {
        init(context)
        val parts = cmd.trim().split(Regex("\\s+"), limit = 2)
        val verb = parts[0].lowercase(Locale.ROOT)
        val rest = parts.getOrNull(1)?.trim().orEmpty()
        val result = try {
            execute(context.applicationContext, verb, rest)
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            "FAILED ${e.javaClass.simpleName}"
        }
        val line = "$verb -> $result"
        // The verb's outcome only: arguments and results can carry user data.
        Log.i(TAG, "cmd ${if (verb in VERBS) verb else "?"} -> ${if (result.startsWith("FAILED")) "FAILED" + failureKindOf(result) else "OK"}")
        if (verb != "show") _lastResult.value = line
        line
    }

    /** The failure kind only (an enum name, or nothing): never the rest of the result. */
    private fun failureKindOf(result: String): String {
        val word = result.removePrefix("FAILED").trim().substringBefore(' ')
        return if (app.tapir.agent.llm.core.FailureKind.entries.any { it.name == word }) " $word" else ""
    }

    private val VERBS = setOf(
        "status", "list", "storage", "mem", "builtin", "repo", "addrepo", "url", "download", "cancel", "delete",
        "active", "load", "release", "think", "level", "session", "ask", "stop", "abandon", "stats", "show", "clearimage",
        "files", "attach", "budget", "resize", "imagecost", "hold", "alive",
    )

    private suspend fun execute(ctx: Context, verb: String, rest: String): String = when (verb) {
        "status" -> status() + " hold=${llm.hold.status.value}"
        "hold" -> when (rest) {
            "on" -> { llm.hold.enabled = true; "OK hold=${llm.hold.status.value}" }
            "off" -> { llm.hold.enabled = false; "OK hold=${llm.hold.status.value}" }
            else -> "FAILED usage: hold on|off"
        }
        "alive" -> aliveLine(ctx)
        "list" -> list()
        "storage" -> storageLine()
        "mem" -> memLine()
        "builtin" -> r(llm.addBuiltIn(rest)) { "added ${it.id}" }
        "repo" -> repo(rest)
        "addrepo" -> addRepo(rest)
        "url" -> r(llm.addFromUrl(rest)) { "added ${it.id} (${it.source.kind})" }
        "download" -> {
            val (id, metered) = rest.split(' ').let { it[0] to (it.getOrNull(1) == "metered" || allowMetered) }
            r(llm.download(id, metered)) { "started" }
        }
        "cancel" -> { llm.cancelTransfer(); "OK" }
        "delete" -> {
            if (session != null && loadedId() == rest) closeSession()
            r(llm.delete(rest)) { "deleted" }
        }
        "active" -> r(llm.setActive(rest.ifEmpty { null })) { "active=${rest.ifEmpty { "none" }}" }
        "load" -> startLoad(rest)
        "release" -> { stopTurn(); closeSession(); llm.engine.release(); _loadInfo.value = "released"; "OK" }
        "think" -> think(rest)
        "level" -> level(rest)
        "session" -> { setUseSession(rest == "on"); "session=${_useSession.value}" }
        "ask" -> startAsk(rest)
        "stop" -> { llm.engine.cancelGeneration(); "OK" }
        "abandon" -> { genJob?.cancel(); "OK" }
        "stats" -> _turn.value
        "show" -> when (rest) {
            "answer" -> _answer.value
            "thought" -> _thought.value
            else -> "FAILED usage: show answer|thought"
        }
        "clearimage" -> { _images.value = emptyList(); "OK" }
        "files" -> files(ctx)
        "attach" -> attach(ctx, rest)
        "budget" -> budget(rest)
        "resize" -> when {
            rest == "off" -> { _resize.value = null; "OK resize off" }
            rest.toIntOrNull()?.takeIf { it in 64..8192 } != null -> { _resize.value = rest.toInt(); "OK longer edge <= ${rest.toInt()} px" }
            else -> "FAILED usage: resize <64..8192>|off"
        }
        "imagecost" -> startImageCost(rest)
        else -> "FAILED unknown command"
    }

    // ------------------------------------------------------------------------------ catalog

    private fun status(): String {
        val snap = llm.models.value
        return "engine=${engineLine(llm.engineState.value)} active=${snap.activeId ?: "none"} models=${snap.entries.size} transfer=${transferLine(llm.transfers.value)}"
    }

    private fun list(): String {
        val snap = llm.models.value
        if (snap.entries.isEmpty()) return "no models"
        return snap.entries.joinToString("\n") { e -> "${e.id}: ${entryLine(e, llm.advice(e))}" }
    }

    private suspend fun repo(address: String): String = when (val l = llm.listRepository(address)) {
        is LlmResult.Ok -> {
            _listing.value = l.value
            val v = l.value
            "commit=${v.commit.take(12)} gated=${v.gated} files=${v.files.size} ignored=${v.ignoredFiles} " +
                v.files.withIndex().joinToString(" ") { (i, f) -> "[$i ${size(f.sizeBytes)} ${f.hint}${if (f.sha256 != null) " sha" else ""}]" }
        }
        is LlmResult.Err -> failed(l.failure)
    }

    private suspend fun addRepo(arg: String): String {
        val listing = _listing.value ?: return "FAILED run 'repo' first"
        val file = arg.toIntOrNull()?.let { listing.files.getOrNull(it) } ?: listing.files.firstOrNull { it.path == arg }
            ?: return "FAILED no such file in the listing"
        return r(llm.addFromRepository(listing, file.path)) { "added ${it.id}" }
    }

    fun import(context: Context, uri: Uri) {
        init(context)
        val res = llm.import(uri)
        _lastResult.value = "import -> " + r(res) { "started" }
        Log.i(TAG, "cmd import -> ${if (res.isOk) "OK" else "FAILED " + res.failureOrNull()?.kind}")
    }

    // ------------------------------------------------------------------------------- engine

    private var loadJob: Job? = null

    /**
     * Starts loading the active model and returns at once (a first GPU start can take longer than
     * the shell channel's 30 s timeout, which would otherwise cancel it). Result: "status".
     */
    private fun startLoad(args: String): String {
        if (loadJob?.isActive == true) return "FAILED a load is running"
        loadJob = scope.launch { _lastResult.value = "load -> " + load(args) }
        return "started; see status"
    }

    private suspend fun load(args: String): String {
        val words = args.split(' ').filter { it.isNotEmpty() }
        val accel = when {
            "gpu" in words -> AcceleratorPreference.GPU
            "cpu" in words -> AcceleratorPreference.CPU
            "npu" in words -> AcceleratorPreference.NPU
            else -> AcceleratorPreference.AUTO
        }
        fun num(key: String) = words.firstOrNull { it.startsWith("$key=") }?.removePrefix("$key=")?.toIntOrNull()
        val ctxTokens = num("ctx") ?: 4096
        val options = LoadOptions(
            accelerator = accel,
            maxContextTokens = ctxTokens.coerceIn(256, 131_072),
            enableVision = "vision" in words,
            maxImagesPerTurn = (num("images") ?: 1).coerceIn(1, 16),
            imageTokenBudget = num("budget"),
            engineCounters = true,
            allowNotAdvised = "force" in words,
        )
        stopTurn()
        closeSession()
        _loadInfo.value = "loading…"
        val t0 = SystemClock.elapsedRealtime()
        return when (val res = llm.loadActive(options)) {
            is LlmResult.Ok -> {
                _reasoning.value = ReasoningChoice.DEFAULT
                _imageBudget.value = null
                _loadInfo.value = loadLine(res.value)
                "loaded in ${res.value.loadMillis} ms (wall ${SystemClock.elapsedRealtime() - t0} ms) on ${res.value.capabilities.accelerator}"
            }
            is LlmResult.Err -> { _loadInfo.value = "load failed: ${failureLine(res.failure)}"; failed(res.failure) }
        }
    }

    fun loadedModel(): LoadedModel? = (llm.engineState.value as? EngineState.Ready)?.model
    private fun loadedId(): String? = loadedModel()?.modelId

    /** The loaded template's reasoning controls, or null when nothing is loaded. */
    fun loadedReasoning(): ReasoningCapability? = loadedModel()?.capabilities?.reasoning

    private fun think(arg: String): String {
        val cap = loadedReasoning() ?: return "FAILED load a model first"
        if (!cap.switchable && arg != "default") return "FAILED this template has no reasoning switch"
        val enabled = when (arg) { "on" -> true; "off" -> false; "default" -> null; else -> return "FAILED usage: think on|off|default" }
        setReasoning(_reasoning.value.copy(enabled = enabled))
        return "OK"
    }

    private fun level(arg: String): String {
        val cap = loadedReasoning() ?: return "FAILED load a model first"
        val opt = cap.level?.takeIf { cap.levelOffered } ?: return "FAILED this template takes no reasoning level"
        if (arg != "default" && arg !in opt.values) return "FAILED value not accepted by the template (${opt.values.joinToString("|")})"
        setReasoning(_reasoning.value.copy(level = arg.takeUnless { it == "default" }))
        return "OK"
    }

    fun setReasoning(choice: ReasoningChoice) {
        _reasoning.value = choice
    }

    fun setUseSession(on: Boolean) {
        _useSession.value = on
        if (!on) scope.launch { closeSession() }
    }

    /** The picker's image replaces any attachment (as before); null clears. */
    fun setImage(bytes: ByteArray?) { _images.value = listOfNotNull(bytes?.let { Attached("picked image", it) }) }

    fun setImageBudget(tokens: Int?) { _imageBudget.value = tokens }

    /** The directory `adb push` can fill: /sdcard/Android/data/<package>/files. */
    fun inbox(ctx: Context): File? = ctx.getExternalFilesDir(null)

    private suspend fun files(ctx: Context): String = withContext(Dispatchers.IO) {
        val dir = inbox(ctx) ?: return@withContext "FAILED external files directory not available"
        val list = InputFiles.list(dir)
        if (list.isEmpty()) "no files in ${dir.path}" else list.joinToString(" ") { "${it.name}(${size(it.length())})" }
    }

    /** Replaces the attachments with these files of the inbox, in the order given. */
    private suspend fun attach(ctx: Context, args: String): String = withContext(Dispatchers.IO) {
        val dir = inbox(ctx) ?: return@withContext "FAILED external files directory not available"
        val names = args.split(' ').filter { it.isNotEmpty() }
        if (names.isEmpty() || names.size > 16) return@withContext "FAILED usage: attach <name> [<name>…] (1..16 files)"
        val out = ArrayList<Attached>()
        for ((i, n) in names.withIndex()) {
            val f = InputFiles.resolveInside(dir, n) ?: return@withContext "FAILED file #${i + 1}: not a plain file name in the inbox"
            if (f.length() !in 1..MAX_IMAGE_BYTES) return@withContext "FAILED file #${i + 1}: empty or larger than ${size(MAX_IMAGE_BYTES.toLong())}"
            out += Attached(f.name, f.readBytes())
        }
        _images.value = out
        "OK attached ${out.size}: " + out.withIndex().joinToString(" ") { (i, a) -> "${i + 1}=${a.label}(${size(a.bytes.size.toLong())})" }
    }

    private fun budget(arg: String): String {
        val caps = loadedModel()?.capabilities ?: return "FAILED load a model first"
        if (arg == "default") { _imageBudget.value = null; return "OK budget = load's (${caps.imageTokenBudget ?: "fixed"})" }
        val v = arg.toIntOrNull() ?: return "FAILED usage: budget <tokens>|default"
        if (v !in caps.imageTokenBudgets) return "FAILED UNSUPPORTED_IMAGE_BUDGET offered: ${caps.imageTokenBudgets.joinToString("|").ifEmpty { "none" }}"
        _imageBudget.value = v
        return "OK budget $v tokens per image"
    }

    /** Applies [resize] (never enlarges). Runs off the main thread; a picture that cannot be decoded is sent as is. */
    private suspend fun prepared(list: List<Attached>): List<ImageInput> = withContext(Dispatchers.Default) {
        val cap = _resize.value
        list.map { a -> ImageInput(if (cap == null) a.bytes else ImageResize.fitLongEdge(a.bytes, cap) ?: a.bytes) }
    }

    private fun params() = GenerationParams(maxOutputTokens = 2048, imageTokenBudget = _imageBudget.value)

    /** Starts a turn; returns at once. Progress: "stats"; text: the panes or "show". */
    fun startAsk(prompt: String): String {
        if (genJob?.isActive == true) return "FAILED a turn is running"
        val attached = _images.value
        if (prompt.isBlank() && attached.isEmpty()) return "FAILED empty prompt"
        val choice = _reasoning.value
        val params = params()
        _thought.value = ""
        _answer.value = ""
        _turn.value = "running…"
        genJob = scope.launch {
            val turn = ChatMessage.user(prompt, prepared(attached))
            val flow: Flow<GenerationEvent> = if (_useSession.value) {
                val s = sessionFor(choice) ?: return@launch
                s.generate(turn, params, TurnMode.FROM_PREFIX)
            } else {
                llm.engine.generate(listOf(turn), params, SessionOptions(reasoning = choice, prefillPrefix = false))
            }
            collectTurn(flow)
        }
        return "started (${attached.size} image(s))"
    }

    /**
     * Measures what the attached images cost: the same one-shot turn without and with them, one
     * output token each; the difference in the engine's prefill count is the images' tokens
     * (with their start/end markers). The engine itself reports no per-image count.
     */
    private fun startImageCost(prompt: String): String {
        if (genJob?.isActive == true) return "FAILED a turn is running"
        val attached = _images.value
        if (attached.isEmpty()) return "FAILED attach images first"
        val text = prompt.ifBlank { "Describe the image." }
        val choice = _reasoning.value
        val params = params().copy(maxOutputTokens = 1)
        _turn.value = "measuring image cost…"
        genJob = scope.launch {
            suspend fun prefill(turn: ChatMessage): Pair<GenerationStats?, LlmFailure?> {
                var stats: GenerationStats? = null
                var failure: LlmFailure? = null
                llm.engine.generate(listOf(turn), params, SessionOptions(reasoning = choice, prefillPrefix = false)).collect { e ->
                    when (e) {
                        is GenerationEvent.Done -> stats = e.stats
                        is GenerationEvent.Failed -> { failure = e.failure; stats = e.stats }
                        else -> Unit
                    }
                }
                return stats to failure
            }
            val (base, f0) = prefill(ChatMessage.user(text))
            val (with, f1) = prefill(ChatMessage.user(text, prepared(attached)))
            val a = base?.prefillTokens
            val b = with?.prefillTokens
            val line = when {
                f0 != null || f1 != null -> "FAILED ${failureLine((f0 ?: f1)!!)}"
                a == null || b == null -> "FAILED the engine reported no prefill count (load uses engine counters; is benchmark info available?)"
                else -> "image cost: text only $a tok, with ${attached.size} image(s) $b tok -> ${b - a} tok total, " +
                    String.format(Locale.ROOT, "%.1f", (b - a).toDouble() / attached.size) + " per image" +
                    " (budget ${with.imageTokenBudget ?: "fixed"}, resize ${_resize.value?.let { "<= $it px" } ?: "off"}" +
                    ", prefill ${with.prefillTokensPerSecond?.let { rate(it) } ?: "?"} tok/s, ${with.totalMillis} ms)"
            }
            _turn.value = line
            _lastResult.value = "imagecost -> $line"
        }
        return "started; see stats"
    }

    private suspend fun sessionFor(choice: ReasoningChoice): LlmSession? {
        val existing = session
        if (existing != null && sessionChoice == choice) return existing
        closeSession()
        return when (val s = llm.engine.openSession(listOf(ChatMessage.system(SESSION_SYSTEM)), SessionOptions(reasoning = choice, prefillPrefix = true))) {
            is LlmResult.Ok -> {
                session = s.value
                sessionChoice = choice
                s.value
            }
            is LlmResult.Err -> { _turn.value = "session failed: ${failureLine(s.failure)}"; null }
        }
    }

    private suspend fun closeSession() {
        val s = session ?: return
        session = null
        sessionChoice = null
        s.close()
    }

    private suspend fun stopTurn() {
        val j = genJob ?: return
        if (j.isActive) { llm.engine.cancelGeneration(); j.join() }
    }

    private suspend fun collectTurn(flow: Flow<GenerationEvent>) {
        val thought = StringBuilder()
        val answer = StringBuilder()
        var thoughtChunks = 0
        var answerChunks = 0
        val t0 = SystemClock.elapsedRealtime()
        try {
            flow.collect { e ->
                when (e) {
                    is GenerationEvent.Thought -> {
                        thought.append(e.text); thoughtChunks++
                        _thought.value = thought.toString()
                        _turn.value = "thinking… thought chunks=$thoughtChunks ${SystemClock.elapsedRealtime() - t0} ms"
                    }
                    is GenerationEvent.Answer -> {
                        answer.append(e.text); answerChunks++
                        _answer.value = answer.toString()
                        _turn.value = "answering… thought chunks=$thoughtChunks answer chunks=$answerChunks ${SystemClock.elapsedRealtime() - t0} ms"
                    }
                    is GenerationEvent.Done -> { lastStats = e.stats; _turn.value = statsLine(e.stats) }
                    is GenerationEvent.Failed -> {
                        lastStats = e.stats
                        _turn.value = "FAILED ${failureLine(e.failure)}${if (e.sessionReset) " (session reset to its prefix)" else ""}" +
                            (e.stats?.let { "\n" + statsLine(it) } ?: "")
                    }
                }
            }
        } catch (c: kotlinx.coroutines.CancellationException) {
            _turn.value = "abandoned by the collector after thought chunks=$thoughtChunks answer chunks=$answerChunks"
            throw c
        }
    }

    // ------------------------------------------------------------------------------ formatting

    private fun <T> r(res: LlmResult<T>, ok: (T) -> String): String = when (res) {
        is LlmResult.Ok -> "OK " + ok(res.value)
        is LlmResult.Err -> failed(res.failure)
    }

    private fun failed(f: LlmFailure) = "FAILED ${failureLine(f)}"

    fun failureLine(f: LlmFailure): String = buildString {
        append(f.kind)
        f.httpStatus?.let { append(" http=").append(it) }
        f.nativeCode?.let { append(" native=").append(it) }
        if (f.neededBytes != null) append(" needs=").append(size(f.neededBytes))
        if (f.freeBytes != null) append(" free=").append(size(f.freeBytes))
        if (f.attempts.isNotEmpty()) append(" tried=").append(f.attempts.joinToString(",") { "${it.accelerator}:${it.outcome}${it.nativeCode?.let { c -> "($c)" } ?: ""}" })
    }

    fun engineLine(s: EngineState): String = when (s) {
        is EngineState.Ready -> "ready ${s.model.modelId} on ${s.model.capabilities.accelerator}${if (s.generating) " (generating)" else ""}"
        is EngineState.Loading -> "loading ${s.modelId}${s.trying?.let { " trying $it" } ?: ""}"
        is EngineState.LoadFailed -> "load failed ${s.modelId}: ${failureLine(s.failure)}"
        else -> s.javaClass.simpleName.lowercase(Locale.ROOT)
    }

    fun transferLine(t: TransferState): String = when (t) {
        is TransferState.Idle -> "idle"
        is TransferState.Running -> {
            val p = t.progress
            if (p == null) "${t.kind} starting" else "${t.kind} ${p.phase} ${size(p.bytes)}/${size(p.totalBytes)}${pct(p.bytes, p.totalBytes)}"
        }
        is TransferState.Finished -> "${t.kind} ${if (t.failure == null) "done" else "ended: " + failureLine(t.failure!!)}"
    }

    fun entryLine(e: ModelEntry, a: Advice): String = buildString {
        append(e.state)
        if (e.state.name == "DOWNLOADING" || e.state.name == "PARTIAL") append(" ${size(e.downloadedBytes)}/${size(e.sizeBytes)}")
        else append(" ${size(e.sizeBytes)}")
        append(" · ").append(verificationLine(e))
        append(" · memory ").append(a.fit)
        if (a.estimateBytes != null) append(" (~${size(a.estimateBytes)}${if (a.estimateIsHeuristic) ", rough guess" else ""})")
        if (a.belowPublisherMinimum) append(" · below publisher's minimum RAM")
        append(" · ").append(reasoningLine(e.reasoning))
        e.lastFailure?.let { append(" · last failure ").append(it) }
    }

    fun verificationLine(e: ModelEntry): String = when (e.verification) {
        Verification.PINNED -> "verified (pinned SHA-256)"
        Verification.HUB_CHECKSUM_MATCHED -> "matches the Hub's SHA-256 (source itself NOT verified)"
        Verification.NOT_VERIFIED -> when {
            !e.installed && e.source.kind == SourceKind.BUILT_IN -> "will be checked against the pinned SHA-256"
            e.userSupplied -> "NOT VERIFIED (user-supplied source)"
            else -> "NOT VERIFIED"
        }
    }

    fun reasoningLine(c: ReasoningCapability): String = buildString {
        append("reasoning ")
        when (c.support) {
            ReasoningSupport.NONE -> append("none")
            ReasoningSupport.ALWAYS_ON -> append("always on")
            ReasoningSupport.SWITCHABLE -> append("switch ${c.switchVariable} (default ${if (c.switchDefault == true) "on" else "off"})")
        }
        c.level?.let { append(", level ${it.variable}=${it.values.joinToString("|")}${it.default?.let { d -> " default $d" } ?: ""}") }
        when (val t = c.thoughts) {
            is ThoughtFormat.EngineChannel -> append(", engine channel")
            is ThoughtFormat.Inline -> append(", inline tags")
            else -> Unit
        }
        append(" [${c.source}]")
    }

    fun loadLine(m: LoadedModel): String = buildString {
        val c = m.capabilities
        append("${m.modelId}: ${c.accelerator} in ${m.loadMillis} ms")
        c.visionAccelerator?.let { append(", vision on $it") }
        append(" · context ${c.contextTokens}${c.maxContextTokens?.let { " (model max $it)" } ?: ""}")
        append(" · vision ${if (c.vision) "on" else if (c.visionInModel) "in model, not enabled" else "no"}")
        append(" · prefix cache ${c.prefixCache}")
        if (c.vision) append("\nimages: up to ${c.maxImagesPerTurn} per turn, budget ${c.imageTokenBudget ?: "fixed"} tok per image, offered ${c.imageTokenBudgets.joinToString("|").ifEmpty { "none" }}")
        append("\nattempts: ").append(m.attempts.joinToString(", ") { "${it.accelerator} ${it.outcome} ${it.millis} ms${it.nativeCode?.let { n -> " native=$n" } ?: ""}" })
        if (m.warnings.isNotEmpty()) append("\nwarnings: ").append(m.warnings.joinToString(", "))
        m.memory?.let { append("\nmemory: ${it.fit} estimate ${size(it.estimateBytes)} of ${size(it.deviceTotalBytes)}, available ${size(it.availableBytes)}") }
        append("\n").append(reasoningLine(c.reasoning))
    }

    fun statsLine(s: GenerationStats): String = buildString {
        append("${s.finish} in ${s.totalMillis} ms")
        s.prefillTokens?.let { append(" · prefill $it tok") }
        s.prefillTokensPerSecond?.let { append(" @ ${rate(it)} tok/s") }
        if (s.thoughtChunks > 0 || s.thoughtEnd != app.tapir.agent.llm.core.ThoughtEnd.NONE) {
            append("\nthought: first ${s.firstThoughtMillis} ms, ${s.thoughtTokens ?: s.thoughtChunks} tok in ${s.thoughtMillis} ms")
            s.thoughtTokensPerSecond?.let { append(" = ${rate(it)} tok/s") }
            append(", ${s.thoughtEnd}")
        }
        append("\nanswer: TTFT ${s.timeToFirstAnswerMillis ?: "-"} ms, ${s.answerTokens ?: s.answerChunks} tok")
        s.answerTokensPerSecond?.let { append(" = ${rate(it)} tok/s") }
        s.decodeTokens?.let { append(" · engine decode $it tok") }
        if (s.images > 0) append("\nimages: ${s.images}, budget ${s.imageTokenBudget ?: "fixed"} tok per image (upper bound; 'imagecost' measures)")
        s.contextTokensUsed?.let { append(" · context used $it") }
        if (s.tokenCountsAreEstimates) append(" · counts are chunk estimates")
    }

    suspend fun storageLine(): String {
        val s = llm.storage()
        return "models ${size(s.modelBytes)} · partial ${size(s.partialBytes)} · cache ${size(s.cacheBytes)} · free ${size(s.freeBytes)}"
    }

    /** Device and process memory. Debug.getPss walks /proc, so call it off the main thread. */
    suspend fun memLine(): String = withContext(Dispatchers.Default) {
        val d = llm.deviceMemory()
        val pssKb = Debug.getPss()
        "device ${size(d?.availableBytes)} free of ${size(d?.totalBytes)} · app PSS ${size(pssKb * 1024)} · native heap ${size(Debug.getNativeHeapAllocatedSize())}" +
            "\nhold=${llm.hold.status.value} · ${ProcessInfo.importance()}"
    }

    /** Read-only survival facts: process (re)start, engine, time since load, hold, importance, last exit. */
    private suspend fun aliveLine(ctx: Context): String = withContext(Dispatchers.Default) {
        val m = loadedModel()
        val since = loadedAt?.let { ProcessInfo.duration(SystemClock.elapsedRealtime() - it) }
        ProcessInfo.checkpoint(ctx) +
            "\nengine=${engineLine(llm.engineState.value)} ready=${m != null}" + (since?.let { " loaded-for=$it" } ?: "") +
            "\nhold=${llm.hold.status.value} ${ProcessInfo.importance()}" +
            "\n" + ProcessInfo.lastExit(ctx)
    }

    fun size(b: Long?): String = when {
        b == null -> "?"
        b >= 1_000_000_000 -> String.format(Locale.ROOT, "%.2f GB", b / 1e9)
        b >= 1_000_000 -> String.format(Locale.ROOT, "%.1f MB", b / 1e6)
        b >= 1_000 -> String.format(Locale.ROOT, "%.0f kB", b / 1e3)
        else -> "$b B"
    }

    private fun pct(b: Long, total: Long?): String = if (total == null || total <= 0) "" else " (${b * 100 / total}%)"
    private fun rate(v: Double) = String.format(Locale.ROOT, "%.1f", v)

    val builtIns: List<BuiltInModels.BuiltIn> get() = BuiltInModels.ALL

    const val MAX_IMAGE_BYTES = 20 * 1024 * 1024
}
