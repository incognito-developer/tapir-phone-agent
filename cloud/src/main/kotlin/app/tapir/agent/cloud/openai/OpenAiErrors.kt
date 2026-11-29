package app.tapir.agent.cloud.openai

import app.tapir.agent.cloud.internal.ProviderError
import app.tapir.agent.cloud.internal.Redactor
import app.tapir.agent.cloud.internal.long
import app.tapir.agent.cloud.internal.parseJson
import app.tapir.agent.cloud.internal.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Reads error bodies in the shapes compatible servers actually send: OpenAI's
 * `{"error": {"message", "type", "code", "param"}}`, a bare `{"error": "text"}`, an array
 * wrapping either (Gemini), or `{"message"}` / `{"detail"}` (FastAPI-style servers).
 */
internal object OpenAiErrors {

    fun parse(body: String, redactor: Redactor): ProviderError =
        parseJson(redactor.redact(body))?.let { parse(it, redactor) } ?: ProviderError(null, null, null, null)

    fun parse(json: JsonElement, redactor: Redactor): ProviderError {
        val root = (json as? JsonArray)?.firstOrNull() as? JsonObject ?: json as? JsonObject
            ?: return ProviderError(null, null, null, null)
        return when (val err = root["error"]) {
            is JsonObject -> ProviderError(
                message = err.str("message")?.let(redactor::redact),
                type = err.str("type") ?: err.str("status"),
                code = err.str("code") ?: err.long("code")?.toString(),
                param = err.str("param"),
            )
            is JsonPrimitive -> ProviderError(err.takeIf { it.isString }?.content?.let(redactor::redact), null, null, null)
            else -> ProviderError((root.str("message") ?: root.str("detail"))?.let(redactor::redact), root.str("type"), root.str("code"), null)
        }
    }
}
