package app.tapir.agent.brain

import android.content.Context
import app.tapir.agent.llm.Llm
import app.tapir.agent.llm.core.ChatMessage
import app.tapir.agent.llm.core.EngineState
import app.tapir.agent.llm.core.FailureKind
import app.tapir.agent.llm.core.GenerationEvent
import app.tapir.agent.llm.core.GenerationParams
import app.tapir.agent.llm.core.GenerationStats
import app.tapir.agent.llm.core.ImageInput
import app.tapir.agent.llm.core.LlmResult
import app.tapir.agent.llm.core.LoadOptions
import app.tapir.agent.llm.core.LoadedModel
import app.tapir.agent.llm.core.ReasoningChoice
import app.tapir.agent.llm.core.SessionOptions
import app.tapir.agent.pilot.BrainFailure
import app.tapir.agent.pilot.Part
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.TextGenerator
import app.tapir.agent.pilot.TextRequest
import app.tapir.agent.pilot.TextResult
import app.tapir.agent.pilot.TokenUsage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What [LocalTextGenerator] needs from `:llm` (a seam so the mapping is unit-tested). */
internal interface LocalModelAccess {
    /** Loads the user's active model unless it is already loaded. */
    suspend fun ensureLoaded(options: LoadOptions): LlmResult<LoadedModel>
    fun generate(messages: List<ChatMessage>, params: GenerationParams, options: SessionOptions): Flow<GenerationEvent>
    suspend fun release()

    /** [Llm.hold]: keeps the process at foreground priority while the model is loaded. */
    fun hold(enabled: Boolean)
}

internal class AndroidLocalModelAccess(context: Context) : LocalModelAccess {
    private val llm = Llm.get(context)

    /** The id of the user's active on-device model (for task records). */
    fun activeModelId(): String? = llm.models.value.activeId

    override suspend fun ensureLoaded(options: LoadOptions): LlmResult<LoadedModel> {
        val active = llm.models.value.activeId
        val s = llm.engineState.value
        if (active != null && s is EngineState.Ready && s.model.modelId == active) return LlmResult.Ok(s.model)
        return llm.loadActive(options)
    }

    override fun generate(messages: List<ChatMessage>, params: GenerationParams, options: SessionOptions) =
        llm.engine.generate(messages, params, options)

    override suspend fun release() = llm.engine.release()

    override fun hold(enabled: Boolean) {
        llm.hold.enabled = enabled
    }
}

/**
 * [TextGenerator] on the on-device model. One request is one fresh conversation (system + one
 * user turn); the engine puts a turn's images before its text, in the order given, so the
 * current screenshot (first in the request, see the on-device profile) stays first. Images use
 * the model's largest image budget (280 tokens on Gemma 4); the output limit is clamped to what
 * is left of the about 4k-token context. The model is loaded on first use.
 */
internal class LocalTextGenerator(
    private val access: LocalModelAccess,
) : TextGenerator {
    private val loadLock = Mutex()

    override suspend fun generate(request: TextRequest): TextResult {
        val images = request.parts.filterIsInstance<Part.Image>()
        val text = request.parts.filterIsInstance<Part.Text>().joinToString("\n\n") { it.text }
        val model = when (val r = loadLock.withLock { access.ensureLoaded(LOAD_OPTIONS) }) {
            is LlmResult.Err -> return TextResult.Failed(LocalMapping.failure(r.failure.kind), "load: ${r.failure.kind}")
            is LlmResult.Ok -> r.value
        }
        val caps = model.capabilities
        if (images.isNotEmpty() && !caps.vision) return TextResult.Failed(BrainFailure.MODEL_UNAVAILABLE, "model has no vision")
        val budget = caps.imageTokenBudget ?: LocalMapping.DEFAULT_IMAGE_TOKENS
        val maxOut = LocalMapping.outputTokens(
            requested = request.maxOutputTokens,
            contextTokens = caps.contextTokens,
            promptChars = request.system.length + text.length,
            images = images.size,
            imageTokens = budget,
        )
        val reasoning = if (caps.reasoning.switchable) ReasoningChoice(enabled = request.thinking) else ReasoningChoice.DEFAULT
        val messages = listOf(
            ChatMessage.system(request.system),
            ChatMessage.user(text, images.map { ImageInput(it.image.bytes) }),
        )
        val thought = StringBuilder()
        val answer = StringBuilder()
        var stats: GenerationStats? = null
        var failed: FailureKind? = null
        access.generate(messages, GenerationParams(maxOutputTokens = maxOut), SessionOptions(reasoning = reasoning, prefillPrefix = false))
            .collect { e ->
                when (e) {
                    is GenerationEvent.Thought -> thought.append(e.text)
                    is GenerationEvent.Answer -> answer.append(e.text)
                    is GenerationEvent.Done -> stats = e.stats
                    is GenerationEvent.Failed -> failed = e.failure.kind
                }
            }
        failed?.let { return TextResult.Failed(LocalMapping.failure(it), "generate: $it") }
        val usage = LocalMapping.usage(stats, request.system.length + text.length, images.size, budget)
        return TextResult.Answer(answer.toString(), thought.toString(), usage)
    }

    companion object {
        /** Vision on, two images per turn (current + previous screenshot), ~4k context, largest image budget. */
        val LOAD_OPTIONS = LoadOptions(maxContextTokens = 4096, enableVision = true, maxImagesPerTurn = 2, imageTokenBudget = null)
    }
}

/** Pure mapping for the on-device brain. Unit-tested. */
internal object LocalMapping {
    const val DEFAULT_IMAGE_TOKENS = 280
    const val MIN_OUTPUT_TOKENS = 256

    /** Room kept free besides the estimated prompt (chat template, rounding). */
    private const val MARGIN_TOKENS = 128

    /** About three characters per token for mixed English/Korean prompt text: on the safe side. */
    fun promptTokens(chars: Int, images: Int, imageTokens: Int): Int = chars / 3 + images * imageTokens

    /** [requested], but no more than what is left of the context; never below [MIN_OUTPUT_TOKENS]. */
    fun outputTokens(requested: Int, contextTokens: Int, promptChars: Int, images: Int, imageTokens: Int): Int {
        val left = contextTokens - promptTokens(promptChars, images, imageTokens) - MARGIN_TOKENS
        return minOf(requested, left).coerceAtLeast(minOf(MIN_OUTPUT_TOKENS, requested)).coerceAtLeast(1)
    }

    fun usage(stats: GenerationStats?, promptChars: Int, images: Int, imageTokens: Int): TokenUsage {
        val input = stats?.prefillTokens?.toLong() ?: promptTokens(promptChars, images, imageTokens).toLong()
        val output = stats?.decodeTokens?.toLong()
            ?: ((stats?.thoughtTokens ?: 0) + (stats?.answerTokens ?: 0)).toLong()
        return TokenUsage(input = input, output = output)
    }

    fun failure(kind: FailureKind): BrainFailure = when (kind) {
        FailureKind.MODEL_NOT_INSTALLED, FailureKind.MODEL_FILE_MISSING, FailureKind.UNKNOWN_MODEL -> BrainFailure.NOT_CONFIGURED
        FailureKind.NOT_ADVISED_ON_DEVICE, FailureKind.ACCELERATORS_FAILED, FailureKind.ENGINE_UNAVAILABLE,
        FailureKind.VISION_NOT_AVAILABLE, FailureKind.UNSUPPORTED_IMAGE_BUDGET, FailureKind.UNSUPPORTED_FORMAT,
        -> BrainFailure.MODEL_UNAVAILABLE
        FailureKind.CONTEXT_FULL -> BrainFailure.CONTEXT_TOO_LONG
        FailureKind.ENGINE_BUSY, FailureKind.BUSY_WITH_ANOTHER_JOB -> BrainFailure.OVERLOADED
        FailureKind.CANCELLED, FailureKind.RELEASED, FailureKind.NOT_LOADED -> BrainFailure.CANCELLED
        else -> BrainFailure.BAD_REQUEST
    }
}

/**
 * Keeps the on-device model while tasks use it: [Llm.hold] on while the pilot works or waits for
 * the user, and the model released [RELEASE_DELAY_MILLIS] after the task ends or pauses (a new
 * task in that time keeps it). Only while the local provider is selected; switching away
 * releases at once.
 */
internal class LocalModelKeeper(
    private val scope: CoroutineScope,
    private val access: LocalModelAccess,
    private val localSelected: () -> Boolean,
) {
    private var releaseJob: Job? = null
    private var holding = false

    fun follow(state: StateFlow<PilotState>) {
        scope.launch { state.collect { onState(it) } }
    }

    fun onState(s: PilotState) {
        val busy = s is PilotState.Working || s is PilotState.WaitingForUser
        if (busy && localSelected()) {
            releaseJob?.cancel()
            releaseJob = null
            if (!holding) {
                holding = true
                access.hold(true)
            }
        } else if (holding && releaseJob == null) {
            releaseJob = scope.launch {
                delay(RELEASE_DELAY_MILLIS)
                releaseNow()
            }
        }
    }

    /** The user chose another provider (or freed the memory). */
    fun releaseNow() {
        releaseJob?.cancel()
        releaseJob = null
        if (holding) {
            holding = false
            access.hold(false)
        }
        scope.launch { access.release() }
    }

    companion object {
        /** How long a loaded model stays after its task ended or paused. */
        const val RELEASE_DELAY_MILLIS = 3 * 60_000L
    }
}
