package app.tapir.agent.cloud.gemini

import app.tapir.agent.cloud.CoordinateConvention
import app.tapir.agent.cloud.ModelInfo
import app.tapir.agent.cloud.ReasoningOption
import app.tapir.agent.cloud.internal.arr
import app.tapir.agent.cloud.internal.bool
import app.tapir.agent.cloud.internal.long
import app.tapir.agent.cloud.internal.str
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Model metadata for the Gemini API (`GET /v1beta/models`, Google docs 2026-11). No built-in
 * table: what a model offers comes from its listing entry.
 */
internal object GeminiModels {
    /**
     * `thinkingConfig.thinkingLevel` values offered: the three every Gemini 3 and 4 model accepts
     * (MINIMAL is missing on some, XHIGH exists only on some). Sent as written here, in lower case,
     * as the docs' REST examples do.
     */
    val LEVELS = listOf(ReasoningOption("low", "Low"), ReasoningOption("medium", "Medium"), ReasoningOption("high", "High"))

    /** `thinkingLevel` is for Gemini 3 and later; these older models answer it with an error. */
    fun takesThinkingLevel(modelId: String): Boolean = !bareId(modelId).startsWith("gemini-2.")

    /** [modelId] without the API's `models/` resource prefix. */
    fun bareId(modelId: String): String = modelId.trim().removePrefix("models/")

    /**
     * A model known only by its id: no reasoning options, since only a listing says whether a
     * model thinks; sending nothing always means the model's own default.
     */
    fun describe(id: String, displayName: String? = null, context: Long? = null, maxOutput: Long? = null, thinking: Boolean = false) = ModelInfo(
        id = id,
        displayName = displayName?.takeIf { it.isNotBlank() } ?: id,
        contextWindowTokens = context,
        maxOutputTokens = maxOutput,
        supportsImages = null,
        reasoningOptions = if (thinking && takesThinkingLevel(id)) LEVELS else emptyList(),
        defaultReasoningId = null,
        // Gemini reads positions on a 0..1000 scale of the image (its object-detection format),
        // whatever size the image is sent at.
        coordinateConvention = CoordinateConvention.Normalized1000,
        imageLimits = null,
    )

    /** One `models[]` entry, or null if it has no name or cannot `generateContent`. */
    fun fromListing(entry: JsonObject): ModelInfo? {
        val id = entry.str("name")?.let(::bareId)?.takeIf { it.isNotBlank() } ?: return null
        val methods = entry.arr("supportedGenerationMethods")?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        if (methods?.any { it.equals(GENERATE_CONTENT, ignoreCase = true) } != true) return null
        return describe(id, entry.str("displayName"), entry.long("inputTokenLimit"), entry.long("outputTokenLimit"), entry.bool("thinking") == true)
    }

    private const val GENERATE_CONTENT = "generateContent"
}
