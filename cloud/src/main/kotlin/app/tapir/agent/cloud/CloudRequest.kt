package app.tapir.agent.cloud

import kotlinx.serialization.json.JsonObject

/**
 * One generation request, provider-neutral.
 *
 * Prompt caching: the stable prefix is [system] + [tools], optionally extended by the leading text
 * parts of the first turn up to (and including) the one marked [Part.Text.endsStablePrefix]. The
 * Claude client places exactly one cache breakpoint at the end of that prefix; anything that
 * changes every call (screenshots, step history) must come after it. OpenAI-compatible servers
 * cache by prefix automatically and ignore the marker.
 *
 * @param system the system prompt. Keep it byte-identical across calls (no timestamps).
 * @param tools the tools the model may call, in a fixed order (order is part of the cache key).
 * @param turns the conversation; must start and end with a [Role.User] turn. Images are allowed
 *   in user turns only.
 * @param reasoning the [ReasoningOption.id] the user picked from [ModelInfo.reasoningOptions], or
 *   null for the provider's default.
 * @param maxOutputTokens upper bound on generated tokens, including reasoning tokens.
 * @param promptCaching false disables the Claude cache breakpoint entirely.
 */
data class CloudRequest(
    val system: String,
    val tools: List<ToolSpec>,
    val turns: List<Turn>,
    val reasoning: String? = null,
    val maxOutputTokens: Int,
    val promptCaching: Boolean = true,
)

/**
 * A tool the model may call.
 *
 * @param inputSchema a JSON Schema object (`"type": "object"`) for the arguments.
 * @param strict ask Claude to guarantee schema-valid arguments (`strict: true`). The schema must
 *   then set `additionalProperties: false` and `required` on every object and avoid numeric and
 *   string-length constraints, or the API rejects the request. Not sent to OpenAI-compatible
 *   servers, whose support for it varies.
 */
data class ToolSpec(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    val strict: Boolean = true,
)

/** Who said a [Turn]. */
enum class Role { User, Assistant }

/** One message of the conversation. */
data class Turn(val role: Role, val parts: List<Part>)

/** A piece of a [Turn]. */
sealed interface Part {
    /**
     * Plain text.
     *
     * @param endsStablePrefix marks the last part of the cacheable prefix (see [CloudRequest]).
     *   At most one part per request may set it, it must be in the first turn, and no image may
     *   precede it.
     */
    data class Text(val text: String, val endsStablePrefix: Boolean = false) : Part

    /**
     * An encoded image, sent as-is (never resized by this module). For Claude, keep the long edge
     * within [ImageLimits.maxLongEdgePx] so coordinates map 1:1 to the image's pixels.
     */
    class Image(
        val bytes: ByteArray,
        val mediaType: ImageMediaType,
        val width: Int,
        val height: Int,
    ) : Part {
        override fun toString(): String = "Image(${mediaType.mime}, ${width}x$height, ${bytes.size} bytes)"
    }
}

/** Image encodings both providers accept. */
enum class ImageMediaType(val mime: String) {
    Png("image/png"),
    Jpeg("image/jpeg"),
}
