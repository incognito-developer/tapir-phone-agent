package app.tapir.agent.cloud.openai

import app.tapir.agent.cloud.CoordinateConvention
import app.tapir.agent.cloud.ModelInfo
import app.tapir.agent.cloud.ReasoningOption
import app.tapir.agent.cloud.internal.long
import app.tapir.agent.cloud.internal.obj
import app.tapir.agent.cloud.internal.str
import kotlinx.serialization.json.JsonObject

/**
 * Model metadata for OpenAI-compatible servers. `/models` entries carry little beyond `id`; a
 * few servers add a context size (`context_length` on OpenRouter, `max_model_len` on vLLM, ...).
 */
internal object OpenAiModels {
    /**
     * `reasoning_effort` values offered: the three every reasoning-capable server we know of
     * accepts. (OpenAI also documents none / minimal / xhigh / max, not supported everywhere.)
     */
    val EFFORTS = listOf(ReasoningOption("low", "Low"), ReasoningOption("medium", "Medium"), ReasoningOption("high", "High"))

    /** Values accepted in [app.tapir.agent.cloud.CloudRequest.reasoning] for this provider. */
    val ACCEPTED_EFFORTS = setOf("none", "minimal", "low", "medium", "high", "xhigh", "max")

    fun describe(
        id: String,
        displayName: String? = null,
        context: Long? = null,
        maxOutput: Long? = null,
        defaultEffort: String? = null,
    ) = ModelInfo(
        id = id,
        displayName = displayName ?: id,
        contextWindowTokens = context,
        maxOutputTokens = maxOutput,
        supportsImages = null,
        reasoningOptions = EFFORTS,
        defaultReasoningId = defaultEffort,
        coordinateConvention = CoordinateConvention.Normalized1000,
        imageLimits = null,
    )

    fun fromListing(entry: JsonObject, defaultEffort: String?): ModelInfo? {
        val id = entry.str("id")?.takeIf { it.isNotBlank() } ?: return null
        val context = entry.long("context_length") ?: entry.long("context_window") ?: entry.long("max_model_len")
            ?: entry.long("max_context_length")
        val maxOutput = entry.obj("top_provider")?.long("max_completion_tokens") ?: entry.long("max_output_tokens")
        return describe(id, entry.str("name") ?: entry.str("display_name"), context, maxOutput, defaultEffort)
    }

    /** Whether [listedId] names [wanted] (Gemini lists ids as `models/<id>`). */
    fun sameModel(listedId: String, wanted: String): Boolean =
        listedId == wanted || listedId.removePrefix("models/") == wanted.removePrefix("models/")
}
