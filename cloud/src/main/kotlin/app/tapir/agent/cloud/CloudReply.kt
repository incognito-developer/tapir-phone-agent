package app.tapir.agent.cloud

import kotlinx.serialization.json.JsonObject

/**
 * The complete result of a generation.
 *
 * @param thought the model's reasoning summary (Claude `display: "summarized"`, or
 *   `reasoning_content` / `reasoning` on OpenAI-compatible servers). May be empty.
 * @param answer the visible answer text. May be empty, e.g. when the model only calls tools.
 * @param toolCalls the tool calls in the order the model made them.
 * @param usage token counts, or null if the server did not report them.
 * @param stopReason why generation ended. Check it before acting on [toolCalls]: after
 *   [StopReason.MaxTokens] or [StopReason.Refusal] they may be incomplete.
 * @param model the model that actually served the reply as reported by the server (can differ
 *   from the requested one when a Claude refusal fallback ran), or null if not reported.
 */
data class CloudReply(
    val thought: String,
    val answer: String,
    val toolCalls: List<ToolCall>,
    val usage: Usage?,
    val stopReason: StopReason,
    val model: String?,
)

/**
 * One tool call. [arguments] is always a JSON object (`{}` when the model sent none, and when
 * what it sent was not a JSON object: then [argumentsProblem] says so, for the caller to tell the
 * model instead of failing the whole reply).
 */
data class ToolCall(val id: String, val name: String, val arguments: JsonObject, val argumentsProblem: String? = null)

/**
 * Token usage of one request.
 *
 * @param inputTokens input tokens billed at the full rate (excludes the cache counts).
 * @param outputTokens generated tokens, including reasoning.
 * @param cacheReadTokens input tokens served from the prompt cache.
 * @param cacheWriteTokens input tokens written to the prompt cache (always 0 for
 *   OpenAI-compatible servers, which do not report writes).
 */
data class Usage(
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
) {
    /** Whole prompt size: [inputTokens] + [cacheReadTokens] + [cacheWriteTokens]. */
    val promptTokens: Long get() = inputTokens + cacheReadTokens + cacheWriteTokens
}

/** Why the model stopped. */
sealed interface StopReason {
    /** The model wants its [CloudReply.toolCalls] run. */
    data object ToolUse : StopReason

    /** The model finished its answer. */
    data object EndTurn : StopReason

    /** [CloudRequest.maxOutputTokens] was reached; the reply may be cut off. */
    data object MaxTokens : StopReason

    /**
     * The model or a provider safety system declined (Claude `stop_reason: "refusal"`, OpenAI
     * `refusal` text or `finish_reason: "content_filter"`). Discard partial output.
     *
     * @param category the provider's category if given (e.g. "cyber", "bio",
     *   "content_filter"); null is a valid value.
     * @param explanation the provider's explanation or refusal text, if any.
     */
    data class Refusal(val category: String?, val explanation: String?) : StopReason

    /** Any other reason, as the provider named it (e.g. "pause_turn"). */
    data class Other(val raw: String) : StopReason
}

/**
 * Progress while a reply streams in. Delivered on a background thread, in order; keep handlers
 * short. Never contains the API key.
 */
sealed interface CloudEvent {
    /** More reasoning-summary text. */
    data class ThoughtDelta(val text: String) : CloudEvent

    /** More answer text. */
    data class AnswerDelta(val text: String) : CloudEvent

    /** The model started a tool call; its arguments arrive with the final [CloudReply]. */
    data class ToolCallStarted(val id: String, val name: String) : CloudEvent

    /**
     * A transient failure happened before any output; the client waits [delayMillis] and makes
     * attempt number [nextAttempt].
     */
    data class Retrying(val nextAttempt: Int, val delayMillis: Long, val cause: CloudError) : CloudEvent

    /**
     * What this attempt has used so far, as far as the provider has said up to now; each one
     * replaces the one before, and a [Retrying] starts over. Sent so that a call cut off (the
     * caller cancelled it) can still be counted: the final [CloudReply.usage] is the one to use
     * otherwise. Not output: it does not stop a retry.
     *
     * Claude says the input (and cache) tokens at the start of the stream and the output at the
     * end; OpenAI and compatible servers say everything in their last chunk only (a cut stream
     * has none); Gemini says it in chunks along the way.
     */
    data class UsageSoFar(val usage: Usage) : CloudEvent
}
