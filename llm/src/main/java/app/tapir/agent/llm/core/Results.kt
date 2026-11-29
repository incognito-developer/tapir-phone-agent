package app.tapir.agent.llm.core

// Typed outcomes of every :llm operation. A failure carries a kind the UI can explain plus a few
// numbers; it never carries prompts, generated text, URLs, paths, tokens or native messages.

sealed interface LlmResult<out T> {
    data class Ok<T>(val value: T) : LlmResult<T>
    data class Err(val failure: LlmFailure) : LlmResult<Nothing>

    val isOk: Boolean get() = this is Ok

    fun getOrNull(): T? = (this as? Ok)?.value
    fun failureOrNull(): LlmFailure? = (this as? Err)?.failure
}

fun <T> ok(value: T): LlmResult<T> = LlmResult.Ok(value)
fun err(kind: FailureKind, httpStatus: Int? = null): LlmResult<Nothing> = LlmResult.Err(LlmFailure(kind, httpStatus = httpStatus))
fun err(failure: LlmFailure): LlmResult<Nothing> = LlmResult.Err(failure)

inline fun <T, R> LlmResult<T>.map(f: (T) -> R): LlmResult<R> = when (this) {
    is LlmResult.Ok -> LlmResult.Ok(f(value))
    is LlmResult.Err -> this
}

/**
 * Why something did not happen. [kind] is the explanation; the other fields are only filled where
 * they help the user ("needs 2.6 GB, 1.1 GB free", "HTTP 503", which accelerators were tried).
 */
data class LlmFailure(
    val kind: FailureKind,
    val httpStatus: Int? = null,
    val neededBytes: Long? = null,
    val freeBytes: Long? = null,
    /** For ACCELERATORS_FAILED: every accelerator that was tried or skipped, in order. */
    val attempts: List<AcceleratorAttempt> = emptyList(),
    /** Native status code (absl::StatusCode) when the engine reported one. Never a message. */
    val nativeCode: Int? = null,
) {
    val retryable: Boolean get() = kind.retryable
}

enum class FailureKind(val retryable: Boolean = false) {
    // ---- addresses and network (user-supplied input) ----
    /** Not a usable repository address or URL (syntax, characters, length). */
    INVALID_ADDRESS,
    /** Not HTTPS, or a redirect pointed to a non-HTTPS address. */
    INSECURE_URL,
    /** The address (or a redirect, or what the name resolves to) is local, private or reserved. */
    PRIVATE_ADDRESS,
    TOO_MANY_REDIRECTS,
    /** No network at all when the user started the action. */
    NO_NETWORK(retryable = true),
    /** The connection dropped or the network went away; a partial download is kept. */
    NETWORK_LOST(retryable = true),
    /** Only a metered network is available and the user did not allow metered downloads. */
    METERED_NETWORK(retryable = true),
    TIMEOUT(retryable = true),
    /** 404/410, or the repository or file does not exist (or is private: the Hub answers 401). */
    NOT_FOUND,
    /** 401/403 other than a gated repository. */
    ACCESS_DENIED,
    /** A Hugging Face repository that needs accepting terms / a token. Not supported this round. */
    GATED,
    /** 5xx, 429 or another unexpected status. */
    SERVER_ERROR(retryable = true),

    // ---- files ----
    /** Not enough free space for the (rest of the) file plus a reserve. */
    NO_SPACE(retryable = true),
    /** The file is not in a format any engine here can run (checked by its header). */
    UNSUPPORTED_FORMAT,
    /** The downloaded file's SHA-256 is not the expected one. The file was deleted. */
    CHECKSUM_MISMATCH,
    /** The server's size differs from the expected size, or it sent more than it announced. */
    SIZE_MISMATCH,
    /** Larger than the size cap (or the announced size). */
    TOO_LARGE,
    CANCELLED,
    /** The app's process ended in the middle (download or import). */
    INTERRUPTED(retryable = true),
    /** Android stopped the background transfer (data-sync time limit). The partial file is kept. */
    TIME_LIMIT(retryable = true),
    /** Android refused to start the download service because the app was not in the foreground. */
    BACKGROUND_START_BLOCKED(retryable = true),
    /** A file picked by the user could not be opened or read. */
    IMPORT_UNREADABLE,
    IO_ERROR(retryable = true),

    // ---- catalog ----
    UNKNOWN_MODEL,
    /** The operation does not fit the model's current state (e.g. activating a partial download). */
    INVALID_STATE,
    /** This model is already in the catalog. */
    ALREADY_PRESENT,
    /** Another download or import is running; one at a time. */
    BUSY_WITH_ANOTHER_JOB(retryable = true),

    // ---- engine ----
    NOT_LOADED,
    ENGINE_BUSY(retryable = true),
    MODEL_NOT_INSTALLED,
    MODEL_FILE_MISSING,
    /** The model's memory estimate is too large for this device; load(allowNotAdvised) overrides. */
    NOT_ADVISED_ON_DEVICE,
    /** Every accelerator in the plan failed to initialise (see [LlmFailure.attempts]). */
    ACCELERATORS_FAILED,
    /** The native engine library could not be loaded on this device (e.g. no arm64 build). */
    ENGINE_UNAVAILABLE,
    /** An image was given but the model has no vision encoder, or vision was not enabled at load. */
    VISION_NOT_AVAILABLE,
    /** The image-token budget is not one the model offers (or above the load's budget). */
    UNSUPPORTED_IMAGE_BUDGET,
    /** Empty or oversized input, a misplaced role, or too many images. */
    INVALID_INPUT,
    /** The input does not fit what is left of the context window. */
    CONTEXT_FULL,
    GENERATION_FAILED,
    /** The engine or session was released (or another model was loaded) while it was in use. */
    RELEASED,
}

/** Thrown inside the module to carry a typed failure across layers; never escapes public APIs. */
class LlmFailureException(val failure: LlmFailure) : Exception(failure.kind.name) {
    constructor(kind: FailureKind, httpStatus: Int? = null) : this(LlmFailure(kind, httpStatus = httpStatus))
}
