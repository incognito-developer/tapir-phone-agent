package app.tapir.agent.llm.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

// The model-agnostic engine contract. Plain text (and optional images) in, plain text out, with
// the model's reasoning kept apart from its answer. No engine type (LiteRT-LM or other) appears
// here; callers never depend on a model's native prompt, tool-call or thinking format.

enum class Accelerator { CPU, GPU, NPU }

enum class AcceleratorPreference {
    /** NPU when the model is built for it and the device has the libraries, else GPU, else CPU. */
    AUTO,
    GPU,
    CPU,
    NPU,
}

/** What an engine needs to load a model. Built by the model store from an installed entry. */
data class ModelFile(
    val modelId: String,
    val path: String,
    val format: ModelFormat,
    /** Rough peak memory need, if known; drives [LoadOptions.allowNotAdvised]. */
    val memoryEstimateBytes: Long? = null,
    /** Reasoning controls derived from the model's chat template (catalog); null = read the file. */
    val reasoning: ReasoningCapability? = null,
) {
    override fun toString() = "ModelFile($modelId, $format)"
}

data class LoadOptions(
    val accelerator: AcceleratorPreference = AcceleratorPreference.AUTO,
    /** Try only [accelerator]; no fallback (lab use: prove that GPU really works). */
    val strictAccelerator: Boolean = false,
    /** KV-cache size (input + output tokens). Clamped to the model's maximum when it is known. */
    val maxContextTokens: Int = 4096,
    /** Load the vision encoder too (more memory). Needed before any image can be sent. */
    val enableVision: Boolean = false,
    val maxImagesPerTurn: Int = 1,
    /**
     * Upper limit of image tokens per image for this load, one of the model's
     * [ModelCapabilities.imageTokenBudgets]; null = the model's largest. A lower limit means the
     * engine prepares (and keeps in memory) only the vision graphs up to it. A per-turn budget
     * ([GenerationParams.imageTokenBudget]) can then go no higher than this.
     */
    val imageTokenBudget: Int? = null,
    /** CPU threads for the CPU backend; null = engine default. */
    val cpuThreads: Int? = null,
    /** Ask the engine for its own prefill/decode counters (exact token counts) after each turn. */
    val engineCounters: Boolean = false,
    /** Load even when the memory estimate says the model is not advisable on this device. */
    val allowNotAdvised: Boolean = false,
)

enum class AttemptOutcome { SUCCEEDED, FAILED, SKIPPED_UNSUPPORTED, SKIPPED_NOT_AVAILABLE, SKIPPED_PREVIOUS_INIT_UNFINISHED }

data class AcceleratorAttempt(
    val accelerator: Accelerator,
    val outcome: AttemptOutcome,
    val millis: Long = 0,
    /** Native status code of a failed attempt, if any. */
    val nativeCode: Int? = null,
)

enum class LoadWarning {
    /** The memory estimate is a large share of this device's RAM: Android may stop the app. */
    MEMORY_TIGHT,
    /** Loaded although the estimate said "not advised" (allowNotAdvised). */
    MEMORY_NOT_ADVISED,
    /** Less memory is available right now than the model is expected to use. */
    LOW_AVAILABLE_MEMORY,
    /** A faster accelerator failed and a slower one is in use. */
    FELL_BACK,
    /** GPU was skipped because an earlier GPU start did not finish (the app likely died in it). */
    GPU_SKIPPED_AFTER_UNFINISHED_INIT,
    /** The requested context was larger than the model's maximum and was reduced. */
    CONTEXT_CLAMPED,
}

// ---- reasoning ("thinking") ----
// The model's chat template decides which reasoning controls exist (see TemplateInspector): an
// on/off switch if the template has one, a level if the template takes one, nothing otherwise.
// Nothing is emulated; the output-token limit is a safety cap, not a reasoning strength.

enum class ReasoningSupport {
    /** The template offers no reasoning control (the model may still write inline thoughts). */
    NONE,
    /** The template has an on/off switch for reasoning. */
    SWITCHABLE,
    /** The template always opens a thought before the answer; nothing can switch it off. */
    ALWAYS_ON,
}

enum class LevelKind {
    /** One of [ReasoningLevelOption.values] (strings the template compares against). */
    CHOICE,
    /** An integer (e.g. a thinking budget); [ReasoningLevelOption.values] are the ones the template names. */
    INTEGER,
    /** The template inserts any string as-is and names no values: not offered (nothing to choose from). */
    FREE_TEXT,
}

/** A reasoning effort / level / budget variable the template takes. */
data class ReasoningLevelOption(
    val variable: String,
    val kind: LevelKind,
    /** Values found in the template, in order (for INTEGER: ascending). */
    val values: List<String>,
    /** The template's own default, if it sets one. */
    val default: String?,
) {
    /** Whether a UI should offer it: a real choice between at least two values the template knows. */
    val offerable: Boolean get() = kind != LevelKind.FREE_TEXT && values.size >= 2
}

/** How thoughts arrive in the output, so the answer and the thought can be told apart. */
sealed interface ThoughtFormat {
    /** No thought markers known for this model. */
    data object None : ThoughtFormat

    /** The engine separates them itself (a reasoning channel declared in the model file). */
    data class EngineChannel(val channel: String) : ThoughtFormat

    /** Inline between tags in the text. */
    data class Inline(val open: String, val close: String, val startsInside: StartsInside) : ThoughtFormat
}

enum class StartsInside {
    /** The model writes the open tag itself. */
    NEVER,
    /** The template's generation prompt already opens the thought. */
    ALWAYS,
    /** The generation prompt opens the thought when reasoning is switched on. */
    WHEN_ENABLED,
}

enum class CapabilitySource {
    /** Read from the chat template inside the model file (what the engine renders). */
    FILE_TEMPLATE,
    /** From the repository's chat_template.jinja / tokenizer_config.json, before download. */
    REPO_TEMPLATE,
    /** Pinned for a built-in model (derived from its embedded template; re-derived after download). */
    BUILT_IN,
    /** No template could be read. */
    NONE,
}

data class ReasoningCapability(
    val support: ReasoningSupport,
    /** Template variable of the on/off switch (e.g. "enable_thinking"), if SWITCHABLE. */
    val switchVariable: String? = null,
    /** What the template does when the switch is not set; null = could not tell. */
    val switchDefault: Boolean? = null,
    val level: ReasoningLevelOption? = null,
    val thoughts: ThoughtFormat = ThoughtFormat.None,
    val source: CapabilitySource = CapabilitySource.NONE,
) {
    val switchable: Boolean get() = support == ReasoningSupport.SWITCHABLE && switchVariable != null
    val levelOffered: Boolean get() = level?.offerable == true

    /**
     * Template variables for a [choice], or null if the choice asks for something this template
     * does not offer. Unset parts of the choice leave the template's defaults alone.
     */
    fun templateVariables(choice: ReasoningChoice): Map<String, Any>? {
        val out = LinkedHashMap<String, Any>()
        choice.enabled?.let { on ->
            if (!switchable) return null
            out[switchVariable!!] = on
        }
        choice.level?.let { v ->
            val opt = level?.takeIf { it.offerable } ?: return null
            if (v !in opt.values) return null
            out[opt.variable] = if (opt.kind == LevelKind.INTEGER) v.toLong() else v
        }
        return out
    }

    /** Whether reasoning is on for [choice] (template default when unset); null = unknown. */
    fun reasoningOn(choice: ReasoningChoice): Boolean? = when (support) {
        ReasoningSupport.ALWAYS_ON -> true
        ReasoningSupport.SWITCHABLE -> choice.enabled ?: switchDefault
        ReasoningSupport.NONE -> null
    }

    companion object {
        val NONE = ReasoningCapability(ReasoningSupport.NONE)
    }
}

/** The user's reasoning settings for one conversation. null fields = the template's default. */
data class ReasoningChoice(
    val enabled: Boolean? = null,
    /** One of [ReasoningLevelOption.values]. */
    val level: String? = null,
) {
    companion object {
        val DEFAULT = ReasoningChoice()
        val OFF = ReasoningChoice(enabled = false)
        val ON = ReasoningChoice(enabled = true)
    }
}

data class ModelCapabilities(
    val accelerator: Accelerator,
    /** Accelerator of the vision encoder, or null when vision is not loaded. */
    val visionAccelerator: Accelerator?,
    /** Images can be sent now (model has vision and it was enabled at load). */
    val vision: Boolean,
    val visionInModel: Boolean,
    val audioInModel: Boolean,
    /** KV-cache size in use (input + output tokens). */
    val contextTokens: Int,
    /** The model's maximum context, if the file says. */
    val maxContextTokens: Int?,
    val reasoning: ReasoningCapability,
    /** Sessions keep their prefix in the engine's cache between turns ([LlmEngine.openSession]). */
    val prefixCache: Boolean,
    /** Token counts in [GenerationStats] come from the engine rather than from chunk counting. */
    val exactTokenCounts: Boolean,
    /** Images allowed in one turn (when [vision]). */
    val maxImagesPerTurn: Int = 0,
    /**
     * The image-token budgets this model offers per image, ascending, as the model file defines
     * them (usable up to [imageTokenBudget]). Empty = the model has a fixed image cost (or it is
     * unknown) and no budget can be chosen.
     */
    val imageTokenBudgets: List<Int> = emptyList(),
    /** The largest (and default) image-token budget per image in this load, or null. */
    val imageTokenBudget: Int? = null,
)

data class LoadedModel(
    val modelId: String,
    val capabilities: ModelCapabilities,
    val loadMillis: Long,
    val attempts: List<AcceleratorAttempt>,
    val warnings: List<LoadWarning>,
    val memory: MemoryAssessment?,
)

sealed interface EngineState {
    data object Idle : EngineState
    data class Loading(val modelId: String, val trying: Accelerator?) : EngineState
    data class Ready(val model: LoadedModel, val generating: Boolean) : EngineState
    data object Releasing : EngineState
    data class LoadFailed(val modelId: String, val failure: LlmFailure) : EngineState
}

// ---- input ----

enum class Role { SYSTEM, USER, MODEL }

/** Encoded image (PNG or JPEG bytes). Content is user data: toString never shows it. */
class ImageInput(val encoded: ByteArray) {
    override fun toString() = "ImageInput(${encoded.size} bytes)"
}

/** One message. Text is user data: toString never shows it. */
class ChatMessage(val role: Role, val text: String, val images: List<ImageInput> = emptyList()) {
    override fun toString() = "ChatMessage($role, ${text.length} chars, ${images.size} images)"

    companion object {
        fun system(text: String) = ChatMessage(Role.SYSTEM, text)
        fun user(text: String, images: List<ImageInput> = emptyList()) = ChatMessage(Role.USER, text, images)
        fun model(text: String) = ChatMessage(Role.MODEL, text)
    }
}

data class Sampling(val topK: Int, val topP: Double, val temperature: Double, val seed: Int = 0) {
    init {
        require(topK > 0 && topP in 0.0..1.0 && temperature >= 0.0) { "sampling" }
    }
}

data class GenerationParams(
    /** Cap on generated tokens for this turn (thought + answer). */
    val maxOutputTokens: Int = 1024,
    /**
     * Image tokens per image for this turn: larger images are scaled down to fit it. One of
     * [ModelCapabilities.imageTokenBudgets], at most [ModelCapabilities.imageTokenBudget]; null =
     * the load's budget. Applies to every image of the turn.
     */
    val imageTokenBudget: Int? = null,
) {
    init {
        require(maxOutputTokens > 0) { "maxOutputTokens" }
        require(imageTokenBudget == null || imageTokenBudget > 0) { "imageTokenBudget" }
    }
}

data class SessionOptions(
    /** null = the model's default sampling. */
    val sampling: Sampling? = null,
    /** Per conversation, like the templates themselves (Gemma 4 sets it in the system turn). */
    val reasoning: ReasoningChoice = ReasoningChoice.DEFAULT,
    /** Run the prefix through the model when the session opens, so the first turn is fast too. */
    val prefillPrefix: Boolean = true,
)

enum class TurnMode {
    /** Each turn starts from the session's cached state and leaves it unchanged (agent steps). */
    FROM_PREFIX,
    /** The turn and the reply are appended to the session's state (a chat). */
    CONTINUE,
}

// ---- output ----

sealed interface GenerationEvent {
    /** A piece of the model's reasoning. User data: never logged. */
    class Thought(val text: String) : GenerationEvent {
        override fun toString() = "Thought(${text.length} chars)"
    }

    /** A piece of the answer. User data: never logged. */
    class Answer(val text: String) : GenerationEvent {
        override fun toString() = "Answer(${text.length} chars)"
    }

    data class Done(val stats: GenerationStats) : GenerationEvent

    /**
     * The turn failed. [sessionReset]: the session's appended turns were lost and it is back at its
     * prefix (the engine cannot reuse a conversation after an error).
     */
    data class Failed(val failure: LlmFailure, val stats: GenerationStats?, val sessionReset: Boolean = false) : GenerationEvent
}

enum class FinishReason { COMPLETED, CANCELLED }

enum class ThoughtEnd {
    /** No reasoning in this turn. */
    NONE,
    /** The thought was closed (by the model). */
    CLOSED,
    /** Still open when the turn ended (cancelled, or the output-token limit was reached). */
    UNTERMINATED,
}

data class GenerationStats(
    val finish: FinishReason,
    val totalMillis: Long,
    // ---- reasoning phase ----
    /** From the start of the turn to the first thought chunk. */
    val firstThoughtMillis: Long?,
    /** Duration of the reasoning phase (first to last thought chunk). */
    val thoughtMillis: Long?,
    val thoughtChunks: Int,
    val thoughtTokens: Int?,
    val thoughtTokensPerSecond: Double?,
    val thoughtEnd: ThoughtEnd,
    // ---- answer phase ----
    /** Time to first answer token, from the start of the turn (includes any reasoning). */
    val timeToFirstAnswerMillis: Long?,
    val answerChunks: Int,
    val answerTokens: Int?,
    val answerTokensPerSecond: Double?,
    // ---- whole turn ----
    val prefillTokens: Int?,
    val prefillTokensPerSecond: Double?,
    /** Tokens held in the conversation after the turn, if the engine reports it. */
    val contextTokensUsed: Int?,
    /** Engine-reported decode tokens for the whole turn (thought + answer), with engine counters. */
    val decodeTokens: Int?,
    /** Thought and answer token counts are chunk counts (one streamed chunk ≈ one token). */
    val tokenCountsAreEstimates: Boolean,
    /** Images in this turn. */
    val images: Int = 0,
    /**
     * Image-token budget per image that applied to this turn (an upper bound; the engine does not
     * report the exact count per image). Null = no images, or a model with a fixed image cost.
     */
    val imageTokenBudget: Int? = null,
)

/**
 * A conversation whose prefix (system text and earlier messages) stays in the engine's cache, so
 * repeated turns over a similar prefix skip most of the prefill. Closing is idempotent.
 */
interface LlmSession {
    /** Tokens of the cached state when the session opened, if the engine reports it. */
    val prefixTokens: Int?
    val openMillis: Long
    val reasoning: ReasoningChoice

    fun generate(
        turn: ChatMessage,
        params: GenerationParams = GenerationParams(),
        mode: TurnMode = TurnMode.FROM_PREFIX,
    ): Flow<GenerationEvent>

    suspend fun close()
}

/**
 * One model loaded at a time; loading another releases the first. All native work runs on the
 * engine's own worker thread (never the main thread). Flows from [generate] are cold: collecting
 * starts the turn and cancelling the collector cancels it promptly. One turn runs at a time; a
 * second waits briefly for the first to end and otherwise fails with ENGINE_BUSY.
 */
interface LlmEngine {
    val engineName: String
    val state: StateFlow<EngineState>

    fun supportsFormat(format: ModelFormat): Boolean

    suspend fun load(model: ModelFile, options: LoadOptions = LoadOptions()): LlmResult<LoadedModel>

    /** [prefix]: optional SYSTEM message first, then USER/MODEL history. Text only. */
    suspend fun openSession(prefix: List<ChatMessage>, options: SessionOptions = SessionOptions()): LlmResult<LlmSession>

    /** One-shot: [messages] ends with the USER turn to answer. Nothing is kept afterwards. */
    fun generate(
        messages: List<ChatMessage>,
        params: GenerationParams = GenerationParams(),
        options: SessionOptions = SessionOptions(prefillPrefix = false),
    ): Flow<GenerationEvent>

    /** Cancels the running turn, if any; its flow ends with Done(CANCELLED). */
    suspend fun cancelGeneration()

    /** Forgets that a GPU start did not finish, so AUTO tries GPU again. */
    fun resetAcceleratorHistory()

    suspend fun release()
}
