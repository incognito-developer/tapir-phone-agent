package app.tapir.agent.cloud

/** Either a value or a typed [CloudError]. Expected failures are never thrown. */
sealed interface CloudResult<out T> {
    data class Ok<out T>(val value: T) : CloudResult<T>
    data class Err(val error: CloudError) : CloudResult<Nothing>
}

/** The value, or null on [CloudResult.Err]. */
fun <T> CloudResult<T>.valueOrNull(): T? = (this as? CloudResult.Ok)?.value

/**
 * Why a call failed. Messages are short, user-presentable and come from the provider where
 * possible; any echo of the API key is redacted before it reaches this object.
 *
 * Transient failures ([RateLimited], [ServerError], most [Network]) have already been retried
 * (at most 3 attempts in total) by the time you see them.
 */
sealed interface CloudError {
    val message: String

    // `httpStatus` (where present): the status of the HTTP response the error came from; null
    // for errors found locally (request checks, configuration) or reported inside a stream.

    /** The key is missing, malformed or rejected (HTTP 401). */
    data class InvalidKey(override val message: String, val httpStatus: Int? = null) : CloudError

    /** The key is valid but not allowed to do this (HTTP 403). */
    data class PermissionDenied(override val message: String, val httpStatus: Int? = null) : CloudError

    /** The model (or endpoint) does not exist or this key cannot use it (HTTP 404). */
    data class ModelNotFound(override val message: String, val httpStatus: Int? = null) : CloudError

    /**
     * Too many requests (HTTP 429).
     *
     * @param retryAfterMillis how long the provider asked to wait, if it said.
     */
    data class RateLimited(val retryAfterMillis: Long?, override val message: String, val httpStatus: Int? = null) : CloudError

    /** Out of credit, spend cap or billing problem (HTTP 402, or a 429 that will not clear by waiting). */
    data class QuotaExceeded(override val message: String, val httpStatus: Int? = null) : CloudError

    /**
     * The provider failed or is overloaded (HTTP 5xx / 529, or an error event mid-stream).
     *
     * @param httpStatus the status code, or null for an error reported inside the stream.
     */
    data class ServerError(
        val httpStatus: Int?,
        val overloaded: Boolean,
        override val message: String,
    ) : CloudError

    /** The request never got a complete answer from the host. */
    data class Network(val problem: NetworkProblem, override val message: String) : CloudError

    /** The provider rejected the request (HTTP 400/413/422, or local validation). */
    data class BadRequest(override val message: String, val httpStatus: Int? = null) : CloudError

    /** The prompt does not fit the model's context window. */
    data class ContextTooLong(override val message: String, val httpStatus: Int? = null) : CloudError

    /** The server answered with something that is not valid for this API (bad JSON/SSE, wrong type). */
    data class MalformedResponse(override val message: String) : CloudError

    /**
     * The blocking I/O was interrupted without the calling coroutine being cancelled (e.g. a
     * thread interrupt). When the calling coroutine itself is cancelled, the client closes the
     * connection and rethrows the CancellationException, per coroutine convention.
     */
    data object Cancelled : CloudError {
        override val message: String get() = "Cancelled"
    }
}

/** What kind of network failure a [CloudError.Network] is. */
enum class NetworkProblem {
    /** Host name did not resolve, or the connection was refused / unroutable (offline?). */
    NoConnection,

    /** Connecting or waiting for data took longer than [Timeouts]. */
    Timeout,

    /** TLS handshake or certificate failure. */
    Tls,

    /** The connection broke while the answer was arriving. */
    ConnectionLost,
}
