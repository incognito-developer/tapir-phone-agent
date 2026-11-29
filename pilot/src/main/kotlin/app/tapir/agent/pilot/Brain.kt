package app.tapir.agent.pilot

import kotlinx.serialization.json.JsonObject

/**
 * The model. One [call] is one complete, non-streaming generation. Implementations retry
 * transient failures themselves; whatever they return as [BrainResult.Failed] pauses the task.
 * Cancelling the calling coroutine must cancel the call.
 */
interface Brain {
    /** How this model sees and points at screenshots. Read once per step. */
    val profile: BrainProfile

    suspend fun call(request: BrainRequest): BrainResult
}

/**
 * Per-model choices that shape the step prompt.
 *
 * @param coordinates how the model expresses positions in a screenshot.
 * @param currentScreenshotFirst true: the current screenshot comes before the older ones.
 * @param screenshots how many screenshots each step shows (current plus older ones), 1..3.
 * @param compactPrompt use the short rules, for models with a small context (on-device).
 * @param logBudgetChars overrides [PilotConfig.logBudgetChars] for this model.
 * @param keepRecentLogLines overrides [PilotConfig.keepRecentLogLines] for this model.
 * @param historyEntries at most this many conversation entries go into the prompt (null: all
 *   that [PilotConfig.historyEntries] keeps).
 */
data class BrainProfile(
    val coordinates: CoordinateConvention,
    val currentScreenshotFirst: Boolean = false,
    val screenshots: Int = 2,
    val compactPrompt: Boolean = false,
    val logBudgetChars: Int? = null,
    val keepRecentLogLines: Int? = null,
    val historyEntries: Int? = null,
) {
    init {
        require(screenshots in 1..3) { "screenshots must be 1..3" }
        require(keepRecentLogLines == null || keepRecentLogLines > 0)
    }
}

/** How a model expresses a position in a screenshot. */
enum class CoordinateConvention {
    /** Pixels of the image as sent: x in 0..width, y in 0..height, origin top left. */
    PIXELS,

    /** 0..1000 on each axis of the image, origin top left, whatever its pixel size. */
    NORMALISED_1000,

    /**
     * A target is a box `[ymin, xmin, ymax, xmax]` on the 0..1000 scale and `:pilot` touches its
     * centre; a swipe is a start box plus a direction. The format Gemma-class models locate best.
     */
    BOX_1000,
}

/**
 * One generation request.
 *
 * Prompt caching: [system] and [tools] never change for a brain; the stable prefix continues
 * through the leading text parts of the first turn up to and including the one marked
 * [Part.Text.endsStablePrefix] (at most one part is marked). Everything after it changes per step.
 *
 * @param tools in a fixed order; empty for calls that must answer in text.
 * @param reasoning a model-specific reasoning option id, or null for the default.
 */
data class BrainRequest(
    val system: String,
    val tools: List<ToolSpec>,
    val turns: List<Turn>,
    val reasoning: String?,
    val maxOutputTokens: Int,
)

/**
 * A tool the model may call. [inputSchema] uses only basic JSON-schema features (object,
 * properties, required, additionalProperties false, enum, string, integer, number, boolean, array),
 * so strict modes and generic OpenAI-compatible servers accept it.
 */
data class ToolSpec(val name: String, val description: String, val inputSchema: JsonObject)

enum class Role { USER, ASSISTANT }

data class Turn(val role: Role, val parts: List<Part>)

sealed interface Part {
    /** [endsStablePrefix]: the cacheable prefix ends after this part. */
    data class Text(val text: String, val endsStablePrefix: Boolean = false) : Part

    /** An encoded image (for example PNG or JPEG) exactly as captured. */
    class Image(val image: Screenshot) : Part {
        override fun toString(): String = "Image(${image.mediaType}, ${image.width}x${image.height})"
    }
}

/**
 * A tool call from the model. [arguments] as the model sent them (validated by `:pilot`);
 * [argumentsProblem]: what the Brain found wrong with them (e.g. not a JSON object), told to the
 * model as a not-run step.
 */
data class ToolCall(val id: String, val name: String, val arguments: JsonObject, val argumentsProblem: String? = null)

sealed interface BrainResult {
    data class Reply(
        /** The model's summarised reasoning, if the provider returns one (logs only). */
        val thought: String,
        /** Plain text outside tool calls. */
        val answer: String,
        val toolCalls: List<ToolCall>,
        val usage: TokenUsage,
        val stopReason: StopReason,
    ) : BrainResult

    /** The call failed after the implementation's own retries. [detail] is for logs only. */
    data class Failed(val failure: BrainFailure, val detail: String? = null) : BrainResult
}

enum class StopReason { TOOL_USE, END_TURN, MAX_TOKENS, REFUSAL, OTHER }

/** Why a [Brain] call failed; the integrator words it for the user. */
enum class BrainFailure {
    AUTH,
    RATE_LIMITED,
    OVERLOADED,
    NETWORK,
    BAD_REQUEST,
    CONTEXT_TOO_LONG,
    CANCELLED,

    /** The account's quota or credit is used up (retrying later will not help by itself). */
    QUOTA,

    /** The chosen model does not exist, is not available to this account, or cannot run here. */
    MODEL_UNAVAILABLE,

    /** No brain is set up yet (no key, no model chosen, no on-device model installed). */
    NOT_CONFIGURED,
}

/** Token counts. [input] excludes cached tokens, as Claude reports it. */
data class TokenUsage(
    val input: Long = 0,
    val output: Long = 0,
    val cacheRead: Long = 0,
    val cacheWrite: Long = 0,
) {
    /** Everything counted, as used for the task's token budget. */
    val total: Long get() = input + output + cacheRead + cacheWrite

    operator fun plus(other: TokenUsage) = TokenUsage(
        input + other.input,
        output + other.output,
        cacheRead + other.cacheRead,
        cacheWrite + other.cacheWrite,
    )

    companion object {
        val ZERO = TokenUsage()
    }
}
