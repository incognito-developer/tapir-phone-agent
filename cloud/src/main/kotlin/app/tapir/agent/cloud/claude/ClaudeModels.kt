package app.tapir.agent.cloud.claude

import app.tapir.agent.cloud.CoordinateConvention
import app.tapir.agent.cloud.ImageLimits
import app.tapir.agent.cloud.ModelInfo
import app.tapir.agent.cloud.ReasoningOption
import app.tapir.agent.cloud.internal.bool
import app.tapir.agent.cloud.internal.long
import app.tapir.agent.cloud.internal.obj
import app.tapir.agent.cloud.internal.str
import kotlinx.serialization.json.JsonObject

/**
 * What a Claude model accepts, for building requests. Built from the `/v1/models` capabilities
 * when listed, else from the built-in table (Anthropic docs, 2026-11).
 *
 * @param efforts `output_config.effort` levels the model accepts (empty: no effort parameter).
 * @param adaptiveThinking whether `thinking: {type: "adaptive"}` is accepted. Thinking can't be
 *   turned off on current models, so "off" is never offered.
 * @param summarizedByDefault Opus/Sonnet 4.6 already return summaries; newer models omit thinking
 *   text unless `display: "summarized"` is sent.
 */
internal data class ClaudeTraits(
    val efforts: List<String>,
    val adaptiveThinking: Boolean,
    val summarizedByDefault: Boolean,
    val defaultEffort: String?,
    val highResImages: Boolean,
)

internal object ClaudeModels {
    val ALL_EFFORTS = listOf("low", "medium", "high", "xhigh", "max")

    private val LABELS = mapOf(
        "low" to "Low", "medium" to "Medium", "high" to "High", "xhigh" to "Extra high", "max" to "Max",
    )

    /** Pre-4.6 models: no adaptive thinking (they would need a token budget, which we don't use). */
    private val LEGACY_PREFIXES = listOf(
        "claude-2", "claude-3", "claude-instant", "claude-opus-4-0", "claude-opus-4-1", "claude-opus-4-2025",
        "claude-sonnet-4-0", "claude-sonnet-4-2025", "claude-sonnet-4-5", "claude-haiku-4-5", "claude-opus-4-5",
    )

    private const val IMAGE_BYTES = 10_000_000L

    /** Built-in knowledge; unknown (newer) ids are assumed to behave like the current models. */
    fun traits(id: String): ClaudeTraits = when {
        id.startsWith("claude-opus-4-5") ->
            ClaudeTraits(listOf("low", "medium", "high"), false, false, "high", false)
        LEGACY_PREFIXES.any { id.startsWith(it) } -> ClaudeTraits(emptyList(), false, false, null, false)
        id.startsWith("claude-opus-4-6") || id.startsWith("claude-sonnet-4-6") ->
            ClaudeTraits(listOf("low", "medium", "high", "max"), true, true, "high", false)
        else -> ClaudeTraits(
            efforts = ALL_EFFORTS,
            adaptiveThinking = true,
            summarizedByDefault = false,
            defaultEffort = if (id.startsWith("claude-opus-5-5") || id.startsWith("claude-haiku-5-5")) "medium" else "high",
            highResImages = true,
        )
    }

    /** Traits from a `/v1/models` entry's `capabilities`, falling back to [traits] per field. */
    fun traitsFrom(id: String, capabilities: JsonObject?): ClaudeTraits {
        val table = traits(id)
        if (capabilities == null) return table
        val effortCap = capabilities.obj("effort")
        val efforts = when (effortCap?.bool("supported")) {
            null -> table.efforts
            false -> emptyList()
            true -> ALL_EFFORTS.filter { effortCap.obj(it)?.bool("supported") ?: (it in table.efforts) }
        }
        val adaptive = capabilities.obj("thinking")?.obj("types")?.obj("adaptive")?.bool("supported")
            ?: table.adaptiveThinking
        return table.copy(efforts = efforts, adaptiveThinking = adaptive)
    }

    fun info(
        id: String,
        traits: ClaudeTraits,
        displayName: String?,
        contextWindow: Long?,
        maxOutput: Long?,
        supportsImages: Boolean?,
    ): ModelInfo = ModelInfo(
        id = id,
        displayName = displayName ?: id,
        contextWindowTokens = contextWindow,
        maxOutputTokens = maxOutput,
        supportsImages = supportsImages,
        reasoningOptions = traits.efforts.map { ReasoningOption(it, LABELS[it] ?: it) },
        defaultReasoningId = traits.defaultEffort?.takeIf { it in traits.efforts },
        coordinateConvention = CoordinateConvention.ImagePixels,
        imageLimits = if (traits.highResImages) ImageLimits(2576, 4784, IMAGE_BYTES) else ImageLimits(1568, 1568, IMAGE_BYTES),
    )

    /** One `/v1/models` entry, or null if it has no id. */
    fun fromListing(entry: JsonObject): Pair<ModelInfo, ClaudeTraits>? {
        val id = entry.str("id")?.takeIf { it.isNotBlank() } ?: return null
        val caps = entry.obj("capabilities")
        val traits = traitsFrom(id, caps)
        val images = caps?.obj("image_input")?.bool("supported")
        val info = info(id, traits, entry.str("display_name"), entry.long("max_input_tokens"), entry.long("max_tokens"), images)
        return info to traits
    }
}
