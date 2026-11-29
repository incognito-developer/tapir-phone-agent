package app.tapir.agent.cloud.internal

import app.tapir.agent.cloud.CloudError
import app.tapir.agent.cloud.NetworkProblem
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import javax.net.ssl.SSLException

/** A failed attempt and whether trying again may help. */
internal class Failure(
    val error: CloudError,
    val retryable: Boolean,
    val retryAfterMillis: Long? = null,
) {
    fun notRetryable(): Failure = if (retryable) Failure(error, false, retryAfterMillis) else this
}

/** What a provider said in an error body or error event. Text is already redacted. */
internal class ProviderError(
    val message: String?,
    /** `error.type` (Anthropic, OpenAI). */
    val type: String?,
    /** `error.code` (OpenAI) or `error.details.error_code` (Anthropic). */
    val code: String?,
    /** `error.param` (OpenAI). */
    val param: String?,
)

internal object Failures {

    fun network(e: IOException, redactor: Redactor): Failure {
        val detail = redactor.redact(e.message ?: e.javaClass.simpleName)
        return when (e) {
            is ResponseTooLargeException, is MalformedStreamException ->
                Failure(CloudError.MalformedResponse(detail), retryable = false)
            is UnknownHostException ->
                Failure(CloudError.Network(NetworkProblem.NoConnection, "Host not found: $detail"), retryable = true)
            is ConnectException, is NoRouteToHostException, is PortUnreachableException ->
                Failure(CloudError.Network(NetworkProblem.NoConnection, "Cannot connect: $detail"), retryable = true)
            is SocketTimeoutException ->
                Failure(CloudError.Network(NetworkProblem.Timeout, "Timed out: $detail"), retryable = true)
            is InterruptedIOException -> Failure(CloudError.Cancelled, retryable = false)
            is SSLException ->
                Failure(CloudError.Network(NetworkProblem.Tls, "Secure connection failed: $detail"), retryable = false)
            else ->
                Failure(CloudError.Network(NetworkProblem.ConnectionLost, "Connection lost: $detail"), retryable = true)
        }
    }

    fun malformed(what: String): Failure = Failure(CloudError.MalformedResponse(what), retryable = false)

    /** [ToolCall.argumentsProblem] when a model's tool arguments are not a complete JSON object. */
    const val BAD_TOOL_ARGUMENTS = "the arguments were not a complete JSON object (cut off or malformed)"

    /**
     * Classifies a non-2xx HTTP response.
     *
     * @param retryAfterMillis parsed `retry-after(-ms)` header.
     * @param shouldRetry the provider's `x-should-retry` header, if present.
     */
    fun http(status: Int, err: ProviderError, retryAfterMillis: Long?, shouldRetry: Boolean?): Failure {
        val msg = err.message?.takeIf { it.isNotBlank() } ?: "HTTP $status"
        val base: Failure = when {
            status in 300..399 ->
                Failure(CloudError.BadRequest("Unexpected redirect (HTTP $status); check the base URL", status), false)
            status == 401 -> Failure(CloudError.InvalidKey(msg, status), false)
            status == 402 -> Failure(CloudError.QuotaExceeded(msg, status), false)
            status == 403 -> Failure(CloudError.PermissionDenied(msg, status), false)
            status == 404 -> Failure(CloudError.ModelNotFound(msg, status), false)
            status == 408 -> Failure(CloudError.ServerError(status, false, msg), true)
            status == 429 && isQuota(err) -> Failure(CloudError.QuotaExceeded(msg, status), false)
            status == 429 -> Failure(CloudError.RateLimited(retryAfterMillis, msg, status), true, retryAfterMillis)
            status >= 500 -> Failure(CloudError.ServerError(status, status == 529 || status == 503 || err.type == "overloaded_error", msg), true, retryAfterMillis)
            isContextTooLong(err) -> Failure(CloudError.ContextTooLong(msg, status), false)
            else -> Failure(CloudError.BadRequest(msg, status), false)
        }
        return when (shouldRetry) {
            true -> Failure(base.error, true, base.retryAfterMillis)
            false -> base.notRetryable()
            null -> base
        }
    }

    /** Classifies an error reported inside a 200 stream (no HTTP status). */
    fun inStream(err: ProviderError): Failure {
        val msg = err.message?.takeIf { it.isNotBlank() } ?: "The provider reported an error"
        val key = (err.type ?: err.code ?: "").lowercase(Locale.ROOT)
        return when {
            isContextTooLong(err) -> Failure(CloudError.ContextTooLong(msg), false)
            isQuota(err) -> Failure(CloudError.QuotaExceeded(msg), false)
            "overloaded" in key -> Failure(CloudError.ServerError(null, true, msg), true)
            "rate_limit" in key -> Failure(CloudError.RateLimited(null, msg), true)
            "authentication" in key || "invalid_api_key" in key -> Failure(CloudError.InvalidKey(msg), false)
            "permission" in key -> Failure(CloudError.PermissionDenied(msg), false)
            "not_found" in key -> Failure(CloudError.ModelNotFound(msg), false)
            "invalid_request" in key || "request_too_large" in key -> Failure(CloudError.BadRequest(msg), false)
            else -> Failure(CloudError.ServerError(null, false, msg), true)
        }
    }

    private fun isQuota(err: ProviderError): Boolean {
        val markers = listOf(err.code, err.type).mapNotNull { it?.lowercase(Locale.ROOT) }
        return markers.any { it == "insufficient_quota" || it == "enforced_spend_limit_reached" || it == "billing_error" }
    }

    private val CONTEXT_MARKERS = listOf(
        "prompt is too long", "context_length_exceeded", "maximum context length", "context window",
        "context length", "too many tokens", "input is too long",
    )

    private fun isContextTooLong(err: ProviderError): Boolean {
        if (err.code.equals("context_length_exceeded", ignoreCase = true)) return true
        val m = err.message?.lowercase(Locale.ROOT) ?: return false
        return CONTEXT_MARKERS.any { it in m }
    }

    /** Parses `retry-after-ms` (milliseconds) or `retry-after` (seconds or an HTTP date). */
    fun retryAfterMillis(header: (String) -> String?, now: () -> ZonedDateTime = { ZonedDateTime.now() }): Long? {
        header("retry-after-ms")?.trim()?.toDoubleOrNull()?.let { if (it >= 0) return it.toLong() }
        val raw = header("retry-after")?.trim() ?: return null
        raw.toDoubleOrNull()?.let { return if (it >= 0) (it * 1000).toLong() else null }
        return try {
            val at = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME)
            java.time.Duration.between(now(), at).toMillis().coerceAtLeast(0)
        } catch (_: DateTimeParseException) {
            null
        }
    }

    fun shouldRetryHeader(value: String?): Boolean? = when (value?.trim()?.lowercase(Locale.ROOT)) {
        "true" -> true
        "false" -> false
        else -> null
    }
}
