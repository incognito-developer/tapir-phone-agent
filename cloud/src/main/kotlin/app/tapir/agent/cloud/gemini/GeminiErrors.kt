package app.tapir.agent.cloud.gemini

import app.tapir.agent.cloud.CloudError
import app.tapir.agent.cloud.internal.Failure
import app.tapir.agent.cloud.internal.Failures
import app.tapir.agent.cloud.internal.ProviderError
import app.tapir.agent.cloud.internal.Redactor
import app.tapir.agent.cloud.internal.long
import app.tapir.agent.cloud.internal.obj
import app.tapir.agent.cloud.internal.parseJson
import app.tapir.agent.cloud.internal.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.util.Locale

/**
 * Gemini error bodies in both shapes: the classic Google one
 * `{"error": {"code": 400, "message", "status": "INVALID_ARGUMENT"}}` and the newer one the docs
 * show, `{"error": {"code": "invalid_request", "message"}}`; either may come wrapped in a JSON
 * array (a streaming call answered without SSE).
 */
internal object GeminiErrors {

    /** What an error object said; [status] is the numeric `code`, if it had one. */
    class Parsed(val provider: ProviderError, val status: Int?)

    /** The `error` object of [json] (or of its first element), or null if there is none. */
    fun errorOf(json: JsonElement?): JsonObject? {
        val root = (json as? JsonArray)?.firstOrNull() ?: json
        return (root as? JsonObject)?.obj("error")
    }

    fun parse(body: String, redactor: Redactor): Parsed = parse(errorOf(parseJson(redactor.redact(body))), redactor)

    fun parse(err: JsonObject?, redactor: Redactor): Parsed {
        val numeric = err?.long("code")?.toInt()
        val provider = ProviderError(
            message = err?.str("message")?.let(redactor::redact),
            type = err?.str("status"),
            code = err?.str("code"),
            param = null,
        )
        return Parsed(provider, numeric)
    }

    /** Classifies an HTTP error response ([httpStatus]) or an error inside a 200 stream (null). */
    fun failure(httpStatus: Int?, parsed: Parsed, retryAfterMillis: Long?): Failure {
        val err = parsed.provider
        val status = httpStatus ?: parsed.status ?: err.code?.let { STATUS_OF_CODE[it.lowercase(Locale.ROOT)] }
            ?: return Failures.inStream(err)
        val msg = err.message?.takeIf { it.isNotBlank() } ?: "HTTP $status"
        val code = err.code?.lowercase(Locale.ROOT)
        val text = msg.lowercase(Locale.ROOT)
        return when {
            // A wrong key comes back as 400 INVALID_ARGUMENT "API key not valid" from generateContent.
            status == 401 || code == "authentication" || "api key not valid" in text ->
                Failure(CloudError.InvalidKey(msg, status), retryable = false)
            status == 429 && code == "quota_exceeded" -> Failure(CloudError.QuotaExceeded(msg, status), retryable = false)
            status == 400 && "input token count" in text && "exceeds" in text ->
                Failure(CloudError.ContextTooLong(msg, status), retryable = false)
            else -> Failures.http(status, err, retryAfterMillis, null)
        }
    }

    /** HTTP statuses of the snake_case error codes (Gemini API errors page, 2026-11). */
    private val STATUS_OF_CODE = mapOf(
        "invalid_request" to 400, "failed_precondition" to 400, "parameter_unknown" to 400,
        "authentication" to 401, "payment_required" to 402, "permission_denied" to 403,
        "not_found" to 404, "model_not_found" to 404, "rate_limit_exceeded" to 429, "quota_exceeded" to 429,
        "too_many_requests" to 429, "api_error" to 500, "unimplemented" to 501, "service_unavailable" to 503,
        "deadline_exceeded" to 504,
    )
}
