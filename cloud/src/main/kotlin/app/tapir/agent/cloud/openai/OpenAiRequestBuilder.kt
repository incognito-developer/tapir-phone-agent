package app.tapir.agent.cloud.openai

import app.tapir.agent.cloud.CloudRequest
import app.tapir.agent.cloud.Part
import app.tapir.agent.cloud.Role
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.Base64

/**
 * The request variations servers disagree on. Starts with current OpenAI behaviour and is
 * adjusted once when a server rejects a field by name.
 *
 * @param maxTokensField `max_completion_tokens` (current OpenAI) or `max_tokens` (older servers).
 * @param streamUsage send `stream_options: {include_usage: true}`.
 */
internal data class OpenAiDialect(
    val maxTokensField: String = MAX_COMPLETION_TOKENS,
    val streamUsage: Boolean = true,
) {
    /** The dialect to retry with after a 400 whose [message] names a field we sent, or null. */
    fun adjustedFor(message: String): OpenAiDialect? {
        val m = message.lowercase()
        val names = Regex("[a-z_]+").findAll(m).map { it.value }.toSet()
        return when {
            maxTokensField in names -> copy(maxTokensField = if (maxTokensField == MAX_TOKENS) MAX_COMPLETION_TOKENS else MAX_TOKENS)
            streamUsage && ("stream_options" in names || "include_usage" in names) -> copy(streamUsage = false)
            else -> null
        }
    }

    companion object {
        const val MAX_COMPLETION_TOKENS = "max_completion_tokens"
        const val MAX_TOKENS = "max_tokens"
    }
}

/**
 * Builds the `POST {base}/chat/completions` body in the conservative, widely compatible shape:
 * `system` role (not `developer`), text-only turns as plain strings, images as `image_url` data
 * URLs, function tools without `strict`, no `tool_choice` (defaults to auto), `reasoning_effort`
 * only when the user picked one.
 */
internal object OpenAiRequestBuilder {

    fun build(modelId: String, request: CloudRequest, dialect: OpenAiDialect): JsonObject = buildJsonObject {
        put("model", modelId)
        putJsonArray("messages") {
            if (request.system.isNotEmpty()) addJsonObject {
                put("role", "system")
                put("content", request.system)
            }
            for (turn in request.turns) {
                addJsonObject {
                    put("role", if (turn.role == Role.User) "user" else "assistant")
                    if (turn.parts.all { it is Part.Text }) {
                        put("content", turn.parts.joinToString("\n\n") { (it as Part.Text).text })
                    } else {
                        putJsonArray("content") {
                            for (part in turn.parts) when (part) {
                                is Part.Text -> if (part.text.isNotEmpty()) addJsonObject {
                                    put("type", "text")
                                    put("text", part.text)
                                }
                                is Part.Image -> addJsonObject {
                                    put("type", "image_url")
                                    putJsonObject("image_url") {
                                        put("url", "data:${part.mediaType.mime};base64," + Base64.getEncoder().encodeToString(part.bytes))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (request.tools.isNotEmpty()) {
            putJsonArray("tools") {
                for (tool in request.tools) addJsonObject {
                    put("type", "function")
                    putJsonObject("function") {
                        put("name", tool.name)
                        put("description", tool.description)
                        put("parameters", tool.inputSchema)
                    }
                }
            }
        }
        put("stream", true)
        if (dialect.streamUsage) putJsonObject("stream_options") { put("include_usage", true) }
        put(dialect.maxTokensField, request.maxOutputTokens)
        request.reasoning?.let { put("reasoning_effort", it) }
    }
}
