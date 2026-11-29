package app.tapir.agent.cloud

/**
 * The models a provider offers.
 *
 * @param models what the provider listed (empty when [listingAvailable] is false).
 * @param listingAvailable false when the server has no usable `/models` endpoint; then let the
 *   user type a model id and use [CloudClient.describe] for it.
 * @param preselectedId the model to preselect in a picker (Claude: `claude-opus-5-5` when listed),
 *   or null.
 */
data class ModelCatalog(
    val models: List<ModelInfo>,
    val listingAvailable: Boolean,
    val preselectedId: String?,
)

/**
 * What is knowable about one model. Null fields mean "the provider does not say".
 *
 * @param reasoningOptions the choices to offer for [CloudRequest.reasoning], in increasing depth.
 *   Sending null instead always means "provider default".
 * @param defaultReasoningId which of [reasoningOptions] the provider uses when none is sent, if
 *   known.
 * @param coordinateConvention how to ask the model for screen coordinates.
 * @param imageLimits Claude's per-model image limits; null for OpenAI-compatible servers.
 */
data class ModelInfo(
    val id: String,
    val displayName: String,
    val contextWindowTokens: Long?,
    val maxOutputTokens: Long?,
    val supportsImages: Boolean?,
    val reasoningOptions: List<ReasoningOption>,
    val defaultReasoningId: String?,
    val coordinateConvention: CoordinateConvention,
    val imageLimits: ImageLimits?,
)

/** One selectable reasoning depth, e.g. id "high", label "High". */
data class ReasoningOption(val id: String, val label: String)

/** How a model expresses positions in a screenshot. */
enum class CoordinateConvention {
    /**
     * Absolute pixels of the image as sent (Claude: accurate 1:1 as long as the image is within
     * [ImageLimits], so it is not downscaled server-side).
     */
    ImagePixels,

    /**
     * Normalised 0..1000 on each axis, robust to servers that resize images before the model sees
     * them. Used for OpenAI-compatible servers.
     */
    Normalized1000,
}

/**
 * Image limits of a Claude model (Anthropic vision docs, 2026-11). Larger images are downscaled
 * by the API, which breaks the 1:1 pixel mapping.
 *
 * @param maxLongEdgePx images up to this long edge are used as sent (2576 on Claude 4.7 and
 *   later, 1568 on older models).
 * @param maxVisualTokens the per-image visual-token budget (about width * height / 750).
 * @param maxEncodedBytes the API's per-image size limit after base64 encoding.
 */
data class ImageLimits(
    val maxLongEdgePx: Int,
    val maxVisualTokens: Int,
    val maxEncodedBytes: Long,
)

/** Result of [CloudClient.testConnection], for the settings screen. */
sealed interface ConnectionStatus {
    /** Host reachable, key accepted, model usable. */
    data object Works : ConnectionStatus

    /** The host rejected the key. */
    data class KeyRejected(val message: String) : ConnectionStatus

    /** The host could not be reached (offline, DNS, timeout, TLS). */
    data class HostUnreachable(val problem: NetworkProblem, val message: String) : ConnectionStatus

    /** Key works but the configured model is unknown or not available to it. */
    data class ModelUnknown(val message: String) : ConnectionStatus

    /** Any other failure. */
    data class Failed(val error: CloudError) : ConnectionStatus
}
