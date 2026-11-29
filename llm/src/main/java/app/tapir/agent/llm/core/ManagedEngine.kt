package app.tapir.agent.llm.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.coroutineContext

/** Device RAM as Android reports it. */
data class DeviceMemory(val totalBytes: Long, val availableBytes: Long)

/**
 * [LlmEngine] over a [NativeBackend]. Holds all engine-independent behaviour so that it is tested
 * once on the JVM (against a fake backend) and shared by every local engine.
 *
 * Threading: every backend call runs on [worker] (one thread). Native callbacks only enqueue.
 * Locks: [lifecycle] (load/release/sessions) is always taken before [turnLock] (one turn at a
 * time); a turn holds only [turnLock].
 */
class ManagedEngine(
    private val backend: NativeBackend,
    private val worker: CoroutineDispatcher,
    private val markers: InitMarkers = InitMarkers.InMemory(),
    private val memory: () -> DeviceMemory? = { null },
    private val cacheDirFor: (modelId: String) -> String? = { null },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val busyWaitMillis: Long = 10_000,
    private val cancelWaitMillis: Long = 15_000,
) : LlmEngine {
    override val engineName: String get() = backend.name

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + worker)
    private val lifecycle = Mutex()
    private val turnLock = Mutex()

    private class Loaded(val native: NativeModel, val info: LoadedModel, val config: NativeOpenConfig) {
        val sessions = LinkedHashSet<SessionImpl>()
    }

    @Volatile private var current: Loaded? = null
    @Volatile private var activeRun: Run? = null

    override fun supportsFormat(format: ModelFormat) = format in backend.formats

    override fun resetAcceleratorHistory() = markers.clearAll()

    // ------------------------------------------------------------------------------------ load

    override suspend fun load(model: ModelFile, options: LoadOptions): LlmResult<LoadedModel> = lifecycle.withLockNc {
        withContext(NonCancellable) { releaseLocked() }
        _state.value = EngineState.Loading(model.modelId, null)
        val result = try {
            loadLocked(model, options)
        } catch (e: CancellationException) {
            // A model that finished opening as the caller went away stays loaded (and owned).
            _state.value = current?.let { EngineState.Ready(it.info, generating = false) } ?: EngineState.Idle
            throw e
        }
        when (result) {
            is LlmResult.Ok -> _state.value = EngineState.Ready(result.value, generating = false)
            is LlmResult.Err -> _state.value = EngineState.LoadFailed(model.modelId, result.failure)
        }
        result
    }

    private suspend fun loadLocked(model: ModelFile, options: LoadOptions): LlmResult<LoadedModel> {
        val callerJob = coroutineContext[Job]
        if (!supportsFormat(model.format)) return err(FailureKind.UNSUPPORTED_FORMAT)
        val file = File(model.path)
        val headerOk = withContext(worker) {
            if (!file.isFile || file.length() == 0L) null else ModelFormat.sniff(file) == model.format
        } ?: return err(FailureKind.MODEL_FILE_MISSING)
        if (!headerOk) return err(FailureKind.UNSUPPORTED_FORMAT)
        if (options.maxContextTokens <= 0 || options.maxImagesPerTurn !in 1..16) return err(FailureKind.INVALID_INPUT)

        val mem = memory()
        val estimate = model.memoryEstimateBytes ?: MemoryAdvisor.heuristicEstimate(file.length())
        val assessment = MemoryAdvisor.assess(estimate, model.memoryEstimateBytes == null, mem?.totalBytes, mem?.availableBytes)
        val warnings = ArrayList<LoadWarning>()
        when (assessment.fit) {
            MemoryFit.NOT_ADVISED -> {
                if (!options.allowNotAdvised) return LlmResult.Err(LlmFailure(FailureKind.NOT_ADVISED_ON_DEVICE, neededBytes = estimate, freeBytes = mem?.totalBytes))
                warnings += LoadWarning.MEMORY_NOT_ADVISED
            }
            MemoryFit.TIGHT -> warnings += LoadWarning.MEMORY_TIGHT
            else -> Unit
        }
        if (mem != null && mem.availableBytes < estimate) warnings += LoadWarning.LOW_AVAILABLE_MEMORY

        val probe = try {
            withContext(NonCancellable + worker) { backend.probe(model.path) }
        } catch (t: Throwable) {
            val f = backend.classify(t)
            return err(if (f.kind == FailureKind.ENGINE_UNAVAILABLE) f else LlmFailure(FailureKind.UNSUPPORTED_FORMAT, nativeCode = f.nativeCode))
        }
        coroutineContext.ensureActive()

        var context = options.maxContextTokens
        probe.maxContextTokens?.takeIf { it > 0 && it < context }?.let { context = it; warnings += LoadWarning.CONTEXT_CLAMPED }
        val reasoning = mergeReasoning(probe.reasoning, model.reasoning)
        val budgets = probe.imageTokenBudgets.filter { it > 0 }.distinct().sorted()
        options.imageTokenBudget?.let { if (it !in budgets) return err(FailureKind.UNSUPPORTED_IMAGE_BUDGET) }
        val imageCap = options.imageTokenBudget ?: probe.defaultImageTokenBudget?.takeIf { it in budgets } ?: budgets.lastOrNull()

        val gpuUnfinished = markers.isPending(model.modelId)
        val plan = AcceleratorPlan.plan(options.accelerator, options.strictAccelerator, probe.backends, backend.npuAvailable, gpuUnfinished)
        val attempts = ArrayList<AcceleratorAttempt>(plan.skipped)
        if (plan.skipped.any { it.outcome == AttemptOutcome.SKIPPED_PREVIOUS_INIT_UNFINISHED }) warnings += LoadWarning.GPU_SKIPPED_AFTER_UNFINISHED_INIT

        for (acc in plan.order) {
            _state.value = EngineState.Loading(model.modelId, acc)
            val vision = if (options.enableVision && probe.vision) (if (acc == Accelerator.CPU) Accelerator.CPU else Accelerator.GPU) else null
            val channel = (reasoning.thoughts as? ThoughtFormat.EngineChannel)?.channel
            val cfg = NativeOpenConfig(
                acc, vision, context, options.maxImagesPerTurn, options.cpuThreads, cacheDirFor(model.modelId), options.engineCounters, channel,
                imageTokenBudget = options.imageTokenBudget,
            )
            val t0 = clock()
            val usesGpu = acc == Accelerator.GPU || vision == Accelerator.GPU
            // Native init cannot be interrupted: run it to the end, then honour cancellation. Who
            // owns the opened model is settled inside this block (closed, or made current), so a
            // cancellation arriving at any moment cannot leak it.
            val opened: Result<LoadedModel?> = withContext(NonCancellable + worker) {
                if (usesGpu) markers.set(model.modelId)
                val native = try {
                    backend.open(model.path, cfg)
                } catch (t: Throwable) {
                    return@withContext Result.failure(t)
                } finally {
                    if (usesGpu) markers.clear(model.modelId)
                }
                if (callerJob?.isActive == false) {
                    runCatching { native.close() }
                    return@withContext Result.success(null)
                }
                val ms = clock() - t0
                attempts += AcceleratorAttempt(acc, AttemptOutcome.SUCCEEDED, ms)
                if (attempts.any { it.outcome == AttemptOutcome.FAILED }) warnings += LoadWarning.FELL_BACK
                val caps = ModelCapabilities(
                    accelerator = acc,
                    visionAccelerator = vision,
                    vision = vision != null,
                    visionInModel = probe.vision,
                    audioInModel = probe.audio,
                    contextTokens = context,
                    maxContextTokens = probe.maxContextTokens,
                    reasoning = reasoning,
                    prefixCache = true,
                    exactTokenCounts = options.engineCounters,
                    maxImagesPerTurn = if (vision != null) options.maxImagesPerTurn else 0,
                    imageTokenBudgets = budgets.filter { imageCap == null || it <= imageCap },
                    imageTokenBudget = imageCap,
                )
                val info = LoadedModel(model.modelId, caps, ms, attempts.toList(), warnings.toList(), assessment)
                current = Loaded(native, info, cfg)
                Result.success(info)
            }
            opened.exceptionOrNull()?.let { t ->
                val f = backend.classify(t)
                if (f.kind == FailureKind.ENGINE_UNAVAILABLE) return err(f)
                attempts += AcceleratorAttempt(acc, AttemptOutcome.FAILED, clock() - t0, f.nativeCode)
                continue
            }
            val info = opened.getOrNull()
            if (info == null) {
                coroutineContext.ensureActive()
                return err(FailureKind.CANCELLED)
            }
            return ok(info)
        }
        return LlmResult.Err(LlmFailure(FailureKind.ACCELERATORS_FAILED, attempts = attempts))
    }

    /**
     * The template inside the file is what the engine renders, so what it says wins. The catalog's
     * entry (from the repository or a built-in pin) is used only when the file's could not be read.
     */
    private fun mergeReasoning(probed: ReasoningCapability, known: ReasoningCapability?): ReasoningCapability =
        if (probed.source == CapabilitySource.FILE_TEMPLATE || known == null) probed else known

    /** Runs to the end even if the caller is cancelled: a half-done release would leak the model. */
    override suspend fun release() = withContext(NonCancellable) { lifecycle.withLockNc { releaseLocked() } }

    /** Caller holds [lifecycle]. Stops the turn, closes sessions and the model. */
    private suspend fun releaseLocked() {
        val loaded = current ?: return
        _state.value = EngineState.Releasing
        activeRun?.let { r -> withContext(NonCancellable + worker) { runCatching { r.conv.cancel() } } }
        val locked = withContext(NonCancellable) { withTimeoutOrNull(cancelWaitMillis) { turnLock.lock(); true } } == true
        try {
            current = null
            withContext(NonCancellable + worker) {
                for (s in loaded.sessions.toList()) s.closeNative()
                loaded.sessions.clear()
                runCatching { loaded.native.close() }
            }
        } finally {
            if (locked) turnLock.unlock()
            _state.value = EngineState.Idle
        }
    }

    override suspend fun cancelGeneration() {
        val r = activeRun ?: return
        r.userCancelled = true
        withContext(NonCancellable + worker) { runCatching { r.conv.cancel() } }
    }

    // -------------------------------------------------------------------------------- sessions

    override suspend fun openSession(prefix: List<ChatMessage>, options: SessionOptions): LlmResult<LlmSession> = lifecycle.withLockNc {
        val loaded = current ?: return@withLockNc err(FailureKind.NOT_LOADED)
        validatePrefix(prefix)?.let { return@withLockNc err(it) }
        val locked = withTimeoutOrNull(busyWaitMillis) { turnLock.lock(); true } ?: return@withLockNc err(FailureKind.ENGINE_BUSY)
        try {
            val vars = loaded.info.capabilities.reasoning.templateVariables(options.reasoning)
                ?: return@withLockNc err(FailureKind.INVALID_INPUT)
            val t0 = clock()
            val base = try {
                withContext(NonCancellable + worker) { loaded.native.conversation(prefix, options.sampling, vars, options.prefillPrefix) }
            } catch (t: Throwable) {
                return@withLockNc err(backend.classify(t))
            }
            val tokens = withContext(NonCancellable + worker) { runCatching { base.tokenCount() }.getOrNull() }
            val s = SessionImpl(loaded, prefix.toList(), options, base, tokens, clock() - t0)
            loaded.sessions += s
            ok(s)
        } finally {
            if (locked) turnLock.unlock()
        }
    }

    private inner class SessionImpl(
        val loaded: Loaded,
        val prefix: List<ChatMessage>,
        val options: SessionOptions,
        @Volatile var base: NativeConversation?,
        override val prefixTokens: Int?,
        override val openMillis: Long,
    ) : LlmSession {
        @Volatile var closed = false
        override val reasoning: ReasoningChoice get() = options.reasoning

        override fun generate(turn: ChatMessage, params: GenerationParams, mode: TurnMode): Flow<GenerationEvent> =
            turnFlow(turn, params, options.reasoning) { l ->
                if (closed || l !== loaded) throw LlmFailureException(FailureKind.RELEASED)
                val b = base ?: run {
                    val vars = l.info.capabilities.reasoning.templateVariables(options.reasoning)
                        ?: throw LlmFailureException(FailureKind.INVALID_INPUT)
                    loaded.native.conversation(prefix, options.sampling, vars, options.prefillPrefix).also { base = it }
                }
                when (mode) {
                    TurnMode.FROM_PREFIX -> Target(b.fork(), closeAfter = true, session = null)
                    TurnMode.CONTINUE -> Target(b, closeAfter = false, session = this)
                }
            }

        /** Worker thread. */
        fun closeNative() {
            closed = true
            base?.let { runCatching { it.close() } }
            base = null
        }

        /** Worker thread: the base failed; drop it, the next turn rebuilds it from the prefix. */
        fun resetBase() {
            base?.let { runCatching { it.close() } }
            base = null
        }

        override suspend fun close() = withContext(NonCancellable) { closeLocked() }

        private suspend fun closeLocked() = lifecycle.withLockNc {
            if (closed) return@withLockNc
            val locked = withContext(NonCancellable) { withTimeoutOrNull(cancelWaitMillis) { turnLock.lock(); true } } == true
            try {
                withContext(NonCancellable + worker) { closeNative() }
                loaded.sessions -= this
            } finally {
                if (locked) turnLock.unlock()
            }
        }
    }

    override fun generate(messages: List<ChatMessage>, params: GenerationParams, options: SessionOptions): Flow<GenerationEvent> {
        val last = messages.lastOrNull()
        val prefix = if (messages.isEmpty()) emptyList() else messages.dropLast(1)
        return turnFlow(last ?: ChatMessage.user(""), params, options.reasoning, prefixCheck = prefix) { l ->
            val vars = l.info.capabilities.reasoning.templateVariables(options.reasoning)
                ?: throw LlmFailureException(FailureKind.INVALID_INPUT)
            Target(l.native.conversation(prefix, options.sampling, vars, false), closeAfter = true, session = null)
        }
    }

    // ----------------------------------------------------------------------------------- turns

    /** The conversation a turn runs on. [session] is set when it is a session's own base (CONTINUE). */
    private class Target(val conv: NativeConversation, val closeAfter: Boolean, val session: SessionImpl?)

    private sealed interface NativeEvent {
        class Chunk(val answer: String, val thought: String) : NativeEvent
        class End(val error: Throwable?, val cancelled: Boolean) : NativeEvent
    }

    private class Run(val conv: NativeConversation) : NativeSink {
        val events = Channel<NativeEvent>(Channel.UNLIMITED)
        val done = CompletableDeferred<Unit>()
        @Volatile var userCancelled = false
        override fun onChunk(answer: String, thought: String) { events.trySend(NativeEvent.Chunk(answer, thought)) }
        // done first: whoever sees End may rely on the engine having finished the turn.
        override fun onDone() { done.complete(Unit); events.trySend(NativeEvent.End(null, false)) }
        override fun onError(error: Throwable, cancelled: Boolean) { done.complete(Unit); events.trySend(NativeEvent.End(error, cancelled)) }
    }

    /**
     * The splitter for inline thoughts, configured from the template: none when the engine separates
     * the reasoning channel itself or when the template names no thought markers.
     */
    private fun splitterFor(cap: ReasoningCapability, choice: ReasoningChoice): ThoughtSplitter? {
        val f = cap.thoughts as? ThoughtFormat.Inline ?: return null
        val inside = when (f.startsInside) {
            StartsInside.NEVER -> false
            StartsInside.ALWAYS -> true
            StartsInside.WHEN_ENABLED -> cap.reasoningOn(choice) == true
        }
        return ThoughtSplitter(listOf(ThoughtMarkers(f.open, f.close)), leadingOnly = true, startInside = inside)
    }

    private fun turnFlow(
        turn: ChatMessage,
        params: GenerationParams,
        reasoning: ReasoningChoice,
        prefixCheck: List<ChatMessage>? = null,
        prepare: (Loaded) -> Target,
    ): Flow<GenerationEvent> = channelFlow {
        val loaded = current
        if (loaded == null) { send(GenerationEvent.Failed(LlmFailure(FailureKind.NOT_LOADED), null)); return@channelFlow }
        (prefixCheck?.let { validatePrefix(it) } ?: validateTurn(turn, params, loaded.info.capabilities, loaded.config))?.let {
            send(GenerationEvent.Failed(LlmFailure(it), null)); return@channelFlow
        }
        val locked = withTimeoutOrNull(busyWaitMillis) { turnLock.lock(); true } ?: false
        if (!locked) { send(GenerationEvent.Failed(LlmFailure(FailureKind.ENGINE_BUSY), null)); return@channelFlow }
        var target: Target? = null
        try {
            if (loaded !== current) { send(GenerationEvent.Failed(LlmFailure(FailureKind.RELEASED), null)); return@channelFlow }
            val t = try {
                withContext(NonCancellable + worker) { prepare(loaded) }
            } catch (e: LlmFailureException) {
                send(GenerationEvent.Failed(e.failure, null)); return@channelFlow
            } catch (t: Throwable) {
                send(GenerationEvent.Failed(backend.classify(t), null)); return@channelFlow
            }
            target = t
            setGenerating(loaded, true)
            val acc = Accumulator(clock())
            val imageBudget = imageBudgetFor(turn, params, loaded.info.capabilities)
            acc.images = turn.images.size
            acc.imageBudget = imageBudget
            val result = execute(t.conv, turn, params.maxOutputTokens, imageBudget, splitterFor(loaded.info.capabilities.reasoning, reasoning), acc, this)
            val counters = withContext(NonCancellable + worker) {
                (if (loaded.config.engineCounters) runCatching { t.conv.counters() }.getOrNull() else null) to
                    runCatching { t.conv.tokenCount() }.getOrNull()
            }
            val err = result.error
            if (err != null && !result.cancelled) {
                val failure = backend.classify(err)
                // The engine cannot reuse a conversation after an error (LiteRT-LM issue #4612).
                val session = t.session
                val reset = session != null
                if (session != null) withContext(NonCancellable + worker) { session.resetBase() }
                send(GenerationEvent.Failed(failure, acc.stats(FinishReason.CANCELLED, counters.first, counters.second), reset))
            } else {
                val finish = if (result.cancelled) FinishReason.CANCELLED else FinishReason.COMPLETED
                send(GenerationEvent.Done(acc.stats(finish, counters.first, counters.second)))
            }
        } finally {
            // Everything below must run even though the collector may be cancelled: a plain
            // withContext would rethrow the cancellation on return and skip the unlock.
            withContext(NonCancellable) { finishTurn(loaded, target) }
        }
    }

    /** Ends a turn: closes its conversation, clears the generating flag and releases the turn lock. */
    private suspend fun finishTurn(loaded: Loaded, target: Target?) {
        val run = activeRun
        activeRun = null
        if (run != null && !run.done.isCompleted) {
            // The collector went away mid-turn: stop the native turn now and finish cleaning up
            // in the background (on the worker), so cancellation returns promptly. The turn lock
            // stays held until the engine really stopped, so the next turn cannot overlap it.
            withContext(worker) { runCatching { run.conv.cancel() } }
            scope.launch {
                val stopped = withTimeoutOrNull(cancelWaitMillis) { run.done.await() } != null
                // Never close a conversation the engine may still be using; a stuck one is
                // closed with the model (release) instead.
                if (stopped) closeTarget(target)
                setGenerating(loaded, false)
                turnLock.unlock()
            }
            return
        }
        withContext(worker) { closeTarget(target) }
        setGenerating(loaded, false)
        turnLock.unlock()
    }

    private fun closeTarget(t: Target?) {
        if (t != null && t.closeAfter) runCatching { t.conv.close() }
    }

    private class RunResult(val error: Throwable?, val cancelled: Boolean)

    /**
     * Streams one native turn into [out]; returns when the engine reported the end. Thought and
     * answer are sent as separate events, never mixed: what the engine separated (a reasoning
     * channel) passes through, and inline-tagged text goes through [splitter] when the template
     * names its tags.
     */
    private suspend fun execute(
        conv: NativeConversation,
        turn: ChatMessage,
        maxOutputTokens: Int,
        imageBudget: Int?,
        splitter: ThoughtSplitter?,
        acc: Accumulator,
        out: ProducerScope<GenerationEvent>,
    ): RunResult {
        val run = Run(conv)
        activeRun = run
        try {
            withContext(NonCancellable + worker) { conv.send(turn, maxOutputTokens, imageBudget, run) }
        } catch (t: Throwable) {
            run.done.complete(Unit)
            activeRun = null
            return RunResult(t, cancelled = false)
        }
        for (e in run.events) {
            when (e) {
                is NativeEvent.Chunk -> {
                    if (e.thought.isNotEmpty()) emitPiece(ThoughtSplitter.Piece.Thought(e.thought), acc, out)
                    if (e.answer.isNotEmpty()) {
                        if (splitter == null) emitPiece(ThoughtSplitter.Piece.Answer(e.answer), acc, out)
                        else for (p in splitter.feed(e.answer)) emitPiece(p, acc, out)
                    }
                    if (e.answer.isNotEmpty()) acc.channelOpen = false else if (e.thought.isNotEmpty()) acc.channelOpen = true
                }
                is NativeEvent.End -> {
                    if (splitter != null) {
                        for (p in splitter.finish()) emitPiece(p, acc, out)
                        acc.inlineOpen = splitter.inThought
                    }
                    activeRun = null
                    val cancelled = e.cancelled || run.userCancelled
                    return RunResult(if (cancelled) null else e.error, cancelled = cancelled)
                }
            }
        }
        activeRun = null
        return RunResult(null, cancelled = true)
    }

    private suspend fun emitPiece(p: ThoughtSplitter.Piece, acc: Accumulator, out: ProducerScope<GenerationEvent>) {
        when (p) {
            is ThoughtSplitter.Piece.Thought -> { acc.thought(clock()); out.send(GenerationEvent.Thought(p.text)) }
            is ThoughtSplitter.Piece.Answer -> { acc.answer(clock()); out.send(GenerationEvent.Answer(p.text)) }
        }
    }

    /** Timing and counts for one turn. Counts only sizes, never text. */
    private inner class Accumulator(val t0: Long) {
        var firstThought: Long? = null
        var lastThought: Long? = null
        var thoughtChunks = 0
        var firstAnswer: Long? = null
        var lastAnswer: Long? = null
        var answerChunks = 0
        /** An inline thought was still open at the end. */
        var inlineOpen = false
        /** The engine's reasoning channel was still streaming when the turn ended (no answer after it). */
        var channelOpen = false
        var images = 0
        var imageBudget: Int? = null

        fun thought(now: Long) {
            if (firstThought == null) firstThought = now
            lastThought = now
            thoughtChunks++
        }

        fun answer(now: Long) {
            if (firstAnswer == null) firstAnswer = now
            lastAnswer = now
            answerChunks++
        }

        fun stats(finish: FinishReason, counters: EngineCounters?, tokens: Int?): GenerationStats {
            val end = clock()
            val thoughtEnd = when {
                thoughtChunks == 0 -> ThoughtEnd.NONE
                inlineOpen || channelOpen -> ThoughtEnd.UNTERMINATED
                else -> ThoughtEnd.CLOSED
            }
            return GenerationStats(
                finish = finish,
                totalMillis = end - t0,
                firstThoughtMillis = firstThought?.let { it - t0 },
                thoughtMillis = if (firstThought != null && lastThought != null) lastThought!! - firstThought!! else null,
                thoughtChunks = thoughtChunks,
                thoughtTokens = thoughtChunks.takeIf { it > 0 },
                thoughtTokensPerSecond = rate(thoughtChunks, firstThought, lastThought),
                thoughtEnd = thoughtEnd,
                timeToFirstAnswerMillis = firstAnswer?.let { it - t0 },
                answerChunks = answerChunks,
                answerTokens = answerChunks.takeIf { it > 0 },
                answerTokensPerSecond = rate(answerChunks, firstAnswer, lastAnswer),
                prefillTokens = counters?.prefillTokens,
                prefillTokensPerSecond = counters?.prefillTokensPerSecond,
                contextTokensUsed = tokens,
                decodeTokens = counters?.decodeTokens,
                tokenCountsAreEstimates = true,
                images = images,
                imageTokenBudget = imageBudget,
            )
        }
    }

    private fun rate(chunks: Int, first: Long?, last: Long?): Double? {
        if (chunks < 2 || first == null || last == null || last <= first) return null
        return (chunks - 1) * 1000.0 / (last - first)
    }

    private fun setGenerating(loaded: Loaded, generating: Boolean) {
        if (current === loaded) _state.value = EngineState.Ready(loaded.info, generating)
    }

    // ------------------------------------------------------------------------------ validation

    private fun validatePrefix(prefix: List<ChatMessage>): FailureKind? {
        var chars = 0L
        prefix.forEachIndexed { i, m ->
            if (m.role == Role.SYSTEM && i != 0) return FailureKind.INVALID_INPUT
            if (m.images.isNotEmpty()) return FailureKind.INVALID_INPUT
            chars += m.text.length
        }
        return if (chars > MAX_PREFIX_CHARS) FailureKind.INVALID_INPUT else null
    }

    private fun validateTurn(turn: ChatMessage, params: GenerationParams, caps: ModelCapabilities, cfg: NativeOpenConfig): FailureKind? {
        params.imageTokenBudget?.let { if (it !in caps.imageTokenBudgets) return FailureKind.UNSUPPORTED_IMAGE_BUDGET }
        if (turn.role != Role.USER) return FailureKind.INVALID_INPUT
        if (turn.text.isBlank() && turn.images.isEmpty()) return FailureKind.INVALID_INPUT
        if (turn.text.length > MAX_TURN_CHARS) return FailureKind.INVALID_INPUT
        if (turn.images.isNotEmpty()) {
            if (!caps.vision) return FailureKind.VISION_NOT_AVAILABLE
            if (turn.images.size > cfg.maxImages) return FailureKind.INVALID_INPUT
            if (turn.images.any { it.encoded.isEmpty() || it.encoded.size > MAX_IMAGE_BYTES }) return FailureKind.INVALID_INPUT
        }
        return null
    }

    /** The per-image budget that applies to [turn]: the turn's choice, else the load's; null without images. */
    private fun imageBudgetFor(turn: ChatMessage, params: GenerationParams, caps: ModelCapabilities): Int? =
        if (turn.images.isEmpty() || caps.imageTokenBudgets.isEmpty()) null else params.imageTokenBudget ?: caps.imageTokenBudget

    private suspend inline fun <T> Mutex.withLockNc(block: () -> T): T {
        lock()
        try {
            return block()
        } finally {
            unlock()
        }
    }


    companion object {
        const val MAX_TURN_CHARS = 200_000
        const val MAX_PREFIX_CHARS = 1_000_000L
        const val MAX_IMAGE_BYTES = 20 * 1024 * 1024
    }
}
