package app.tapir.agent.llm.core

// The small per-engine SPI under ManagedEngine. A new local engine (e.g. GGUF) implements these
// four interfaces; ManagedEngine supplies everything else (accelerator plan and fallback, memory
// check, one-turn-at-a-time, cancellation, thought/answer split, timing, sessions).
// All methods are blocking and are called on the engine's single worker thread only, except
// NativeSink callbacks, which an engine may invoke from any thread of its own.

data class ModelProbe(
    val vision: Boolean,
    val audio: Boolean,
    val maxContextTokens: Int?,
    /** Text backends the file lists, in its priority order; empty = not stated. */
    val backends: List<Accelerator>,
    val reasoning: ReasoningCapability,
    /** Per-image token budgets the file offers (ascending), or empty when it has none to choose. */
    val imageTokenBudgets: List<Int> = emptyList(),
    /** The engine's per-image budget when none is chosen (the file's default), or null. */
    val defaultImageTokenBudget: Int? = null,
)

data class NativeOpenConfig(
    val accelerator: Accelerator,
    val visionAccelerator: Accelerator?,
    val contextTokens: Int,
    val maxImages: Int,
    val cpuThreads: Int?,
    /** Writable directory for the engine's caches (compiled kernels etc.); deleted with the model. */
    val cacheDir: String?,
    val engineCounters: Boolean,
    /** The model's reasoning channel when the engine separates it (from the file's metadata). */
    val thoughtChannel: String? = null,
    /** Largest image-token budget per image to prepare for (null = the model's default). */
    val imageTokenBudget: Int? = null,
)

data class EngineCounters(
    val prefillTokens: Int?,
    val decodeTokens: Int?,
    val prefillTokensPerSecond: Double?,
    val decodeTokensPerSecond: Double?,
)

interface NativeSink {
    /** One streamed piece. [answer] and [thought] are what the engine itself separated. */
    fun onChunk(answer: String, thought: String)
    fun onDone()
    fun onError(error: Throwable, cancelled: Boolean)
}

interface NativeConversation {
    /**
     * Starts a turn and returns at once; results arrive on [sink]. [imageTokenBudget]: per-image
     * budget for this turn's images (validated), or null when the model has none to choose.
     */
    fun send(turn: ChatMessage, maxOutputTokens: Int, imageTokenBudget: Int?, sink: NativeSink)
    /** Asks the running turn to stop; the sink then reports onError(cancelled = true) or onDone. */
    fun cancel()
    /** A new conversation with this one's state (history and KV cache). */
    fun fork(): NativeConversation
    fun tokenCount(): Int?
    fun counters(): EngineCounters?
    fun close()
}

interface NativeModel {
    /**
     * [templateVariables]: values for the model's own chat-template variables (e.g.
     * enable_thinking = false), already validated against what the template accepts. The backend
     * applies them to every render of this conversation (prefix and each turn) and its forks.
     */
    fun conversation(prefix: List<ChatMessage>, sampling: Sampling?, templateVariables: Map<String, Any>, prefill: Boolean): NativeConversation
    fun close()
}

interface NativeBackend {
    val name: String
    val formats: Set<ModelFormat>
    /** NPU libraries for this device are present (none are bundled today). */
    val npuAvailable: Boolean

    fun probe(path: String): ModelProbe
    fun open(path: String, config: NativeOpenConfig): NativeModel

    /** Maps any engine error to a failure. Must not keep native messages (they may quote input). */
    fun classify(error: Throwable): LlmFailure
}
