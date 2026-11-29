package app.tapir.agent.cloud.gemini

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
 * Builds the `POST /v1beta/models/{model}:streamGenerateContent` body:
 *
 * - `contents`: the turns as `user` / `model` Contents; text parts (empty ones skipped) and images
 *   as `inlineData` parts, in the order given.
 * - `systemInstruction`: the system prompt as one text part.
 * - `tools`: one Tool holding every function declaration, each schema as `parametersJsonSchema`
 *   (plain JSON Schema, so the tool schemas go as they are; `parameters` would need the OpenAPI
 *   subset). No `toolConfig`: the default mode (AUTO) applies.
 * - `generationConfig`: `maxOutputTokens`, and `thinkingConfig.thinkingLevel` only when a level
 *   was chosen and the model takes one. Never `temperature`, `topP` or `topK` (ignored by newer
 *   models), never `includeThoughts`.
 * - `store: false`: the request is not logged in the project's Gemini API logs, whatever the
 *   project-level logging setting (new projects log by default).
 *
 * The stable-prefix marker is not sent: Gemini has no cache breakpoints.
 */
internal object GeminiRequestBuilder {

    fun build(modelId: String, request: CloudRequest): JsonObject = buildJsonObject {
        putJsonArray("contents") {
            for (turn in request.turns) addJsonObject {
                put("role", if (turn.role == Role.User) "user" else "model")
                putJsonArray("parts") {
                    for (part in turn.parts) when (part) {
                        is Part.Text -> if (part.text.isNotEmpty()) addJsonObject { put("text", part.text) }
                        is Part.Image -> addJsonObject {
                            putJsonObject("inlineData") {
                                put("mimeType", part.mediaType.mime)
                                put("data", Base64.getEncoder().encodeToString(part.bytes))
                            }
                        }
                    }
                }
            }
        }
        if (request.system.isNotEmpty()) {
            putJsonObject("systemInstruction") {
                putJsonArray("parts") { addJsonObject { put("text", request.system) } }
            }
        }
        if (request.tools.isNotEmpty()) {
            putJsonArray("tools") {
                addJsonObject {
                    putJsonArray("functionDeclarations") {
                        for (tool in request.tools) addJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            put("parametersJsonSchema", tool.inputSchema)
                        }
                    }
                }
            }
        }
        putJsonObject("generationConfig") {
            put("maxOutputTokens", request.maxOutputTokens)
            val level = request.reasoning?.takeIf { GeminiModels.takesThinkingLevel(modelId) }
            if (level != null) putJsonObject("thinkingConfig") { put("thinkingLevel", level) }
        }
        put("store", false)
    }
}
