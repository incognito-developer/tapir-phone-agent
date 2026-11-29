package app.tapir.agent.cloud.claude

import app.tapir.agent.cloud.CloudRequest
import app.tapir.agent.cloud.Part
import app.tapir.agent.cloud.Role
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.Base64

/**
 * Builds the `POST /v1/messages` body. Key order is fixed (render order tools -> system ->
 * messages is the API's, not ours), so identical requests serialise to identical bytes.
 *
 * Exactly one `cache_control` breakpoint is placed at the end of the stable prefix: on the
 * marked text part if there is one, else on the system block (caching tools + system), else on
 * the last tool. Volatile parts (images, later text) always come after it.
 */
internal object ClaudeRequestBuilder {

    fun build(modelId: String, request: CloudRequest, traits: ClaudeTraits, refusalFallback: Boolean): JsonObject {
        val marker = request.promptCaching &&
            request.turns.first().parts.any { it is Part.Text && it.endsStablePrefix }
        val cacheOnSystem = request.promptCaching && !marker && request.system.isNotEmpty()
        val cacheOnLastTool = request.promptCaching && !marker && !cacheOnSystem && request.tools.isNotEmpty()
        return buildJsonObject {
            put("model", modelId)
            put("max_tokens", request.maxOutputTokens)
            put("stream", true)
            if (request.tools.isNotEmpty()) {
                putJsonArray("tools") {
                    request.tools.forEachIndexed { i, tool ->
                        addJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            put("input_schema", tool.inputSchema)
                            if (tool.strict) put("strict", true)
                            if (cacheOnLastTool && i == request.tools.lastIndex) cacheControl()
                        }
                    }
                }
                putJsonObject("tool_choice") { put("type", "auto") }
            }
            if (request.system.isNotEmpty()) {
                putJsonArray("system") {
                    addJsonObject {
                        put("type", "text")
                        put("text", request.system)
                        if (cacheOnSystem) cacheControl()
                    }
                }
            }
            if (traits.adaptiveThinking) {
                putJsonObject("thinking") {
                    put("type", "adaptive")
                    if (!traits.summarizedByDefault) put("display", "summarized")
                }
            }
            request.reasoning?.let { effort -> putJsonObject("output_config") { put("effort", effort) } }
            if (refusalFallback) put("fallbacks", "default")
            putJsonArray("messages") {
                for (turn in request.turns) {
                    addJsonObject {
                        put("role", if (turn.role == Role.User) "user" else "assistant")
                        putJsonArray("content") {
                            for (part in turn.parts) {
                                when (part) {
                                    is Part.Text -> if (part.text.isNotEmpty()) addJsonObject {
                                        put("type", "text")
                                        put("text", part.text)
                                        if (request.promptCaching && part.endsStablePrefix) cacheControl()
                                    }
                                    is Part.Image -> addJsonObject {
                                        put("type", "image")
                                        putJsonObject("source") {
                                            put("type", "base64")
                                            put("media_type", part.mediaType.mime)
                                            put("data", Base64.getEncoder().encodeToString(part.bytes))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun JsonObjectBuilder.cacheControl() {
        putJsonObject("cache_control") { put("type", "ephemeral") }
    }
}
