package app.tapir.agent.llm.core

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException

/**
 * Downloads one file into a ".part" file with HTTP Range resume. Plain blocking code over
 * [SafeHttp] (HTTPS only, every redirect re-checked, private addresses refused), so it is tested
 * on the JVM against a fake transport. Never runs by itself: the download service calls it once
 * per user action.
 *
 * Rules:
 *  - resumes from the partial's length with `Range: bytes=N-` (and `If-Range` with the validator
 *    saved from the first response, when the server gave a strong one); a 200 answer restarts
 *    from zero; a 206 must start exactly at N and agree on the total;
 *  - checks free space before streaming (rest of the file + [reserveBytes]) and again while
 *    streaming when the length is unknown;
 *  - refuses anything larger than [maxBytes] or different from the expected size, and anything
 *    whose first bytes are not the expected format (aborts early, nothing is unpacked or run);
 *  - retries a dropped connection a few times within the same user action, then reports it.
 */
class RangeDownloader(
    private val http: SafeHttp,
    private val freeSpace: (File) -> Long = { it.parentFile?.usableSpace ?: 0L },
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val reserveBytes: Long = DEFAULT_RESERVE,
    private val maxAttempts: Int = 4,
) {
    data class Request(
        val url: SafeUrl,
        val part: File,
        val expectedSize: Long?,
        val maxBytes: Long,
        /** Format whose magic bytes the file must start with; null = not checked. */
        val format: ModelFormat?,
        /** Validator saved from an earlier response for this partial (If-Range). */
        val validator: String?,
        /** Map 401 the Hub's way (missing or private repo) rather than as access denied. */
        val hubSemantics: Boolean,
    )

    data class Progress(val bytes: Long, val total: Long?)

    data class Done(val bytes: Long, val validator: String?)

    /** A failure, plus whether the partial file is still worth resuming (it was left in place). */
    data class Failed(val failure: LlmFailure, val partialKept: Boolean)

    interface Listener {
        fun onProgress(p: Progress) {}
        /** The server's validator for this file (saved so a later resume can send If-Range). */
        fun onValidator(validator: String?) {}
    }

    /** Blocking. [isCancelled] is polled between reads; a cancel returns CANCELLED promptly. */
    fun download(req: Request, isCancelled: () -> Boolean, listener: Listener = object : Listener {}): Either {
        var validator = req.validator
        var failuresInARow = 0
        var connections = 0
        var restarts = 0
        var lastFailure: LlmFailure? = null
        while (failuresInARow < maxAttempts && connections < MAX_CONNECTIONS) {
            if (isCancelled()) return Either.Bad(Failed(LlmFailure(FailureKind.CANCELLED), partialKept = true))
            if (failuresInARow > 0) sleeper(BACKOFF_MS * failuresInARow)
            connections++
            when (val r = once(req, validator, isCancelled, listener)) {
                is Step.Complete -> return Either.Good(Done(r.bytes, r.validator))
                is Step.Stop -> return Either.Bad(r.failed)
                is Step.Retry -> {
                    lastFailure = r.failure
                    validator = r.validator ?: validator
                    // A connection that delivered data does not count against the retry budget.
                    failuresInARow = if (r.progressed) 1 else failuresInARow + 1
                }
                is Step.Restart -> {
                    if (++restarts > 1) return Either.Bad(Failed(LlmFailure(FailureKind.SERVER_ERROR), partialKept = false))
                    validator = null
                    req.part.delete()
                }
            }
        }
        return Either.Bad(Failed(lastFailure ?: LlmFailure(FailureKind.NETWORK_LOST), partialKept = true))
    }

    sealed interface Either {
        data class Good(val done: Done) : Either
        data class Bad(val failed: Failed) : Either
    }

    private sealed interface Step {
        class Complete(val bytes: Long, val validator: String?) : Step
        class Retry(val failure: LlmFailure, val progressed: Boolean, val validator: String?) : Step
        class Stop(val failed: Failed) : Step
        /** The partial is unusable (resource changed, bad range): drop it and start over. */
        data object Restart : Step
    }

    private fun stop(kind: FailureKind, keep: Boolean, status: Int? = null, needed: Long? = null, free: Long? = null) =
        Step.Stop(Failed(LlmFailure(kind, httpStatus = status, neededBytes = needed, freeBytes = free), keep))

    private fun once(req: Request, validator: String?, isCancelled: () -> Boolean, listener: Listener): Step {
        val part = req.part
        var have = if (part.isFile) part.length() else 0L
        if (req.expectedSize != null && have > req.expectedSize) { part.delete(); have = 0 }
        if (have > 0 && req.format != null && ModelFormat.sniff(part) != req.format && have >= req.format.magicLength) {
            part.delete(); have = 0
        }
        if (req.expectedSize != null && have == req.expectedSize) return Step.Complete(have, validator)

        val headers = LinkedHashMap<String, String>()
        if (have > 0) {
            headers["Range"] = "bytes=$have-"
            if (validator != null) headers["If-Range"] = validator
        }
        val ex = when (val r = http.get(req.url, headers)) {
            is LlmResult.Ok -> r.value
            is LlmResult.Err -> return when {
                r.failure.kind.retryable -> Step.Retry(r.failure, progressed = false, validator = null)
                else -> Step.Stop(Failed(r.failure, partialKept = have > 0))
            }
        }
        ex.use { exchange ->
            val resp = exchange.response
            val code = resp.code
            val start: Long
            val total: Long?
            when (code) {
                206 -> {
                    val cr = ContentRange.parse(resp.header("Content-Range")) ?: return stop(FailureKind.SERVER_ERROR, keep = have > 0, status = code)
                    if (cr.start != have) return Step.Restart
                    if (cr.total != null && req.expectedSize != null && cr.total != req.expectedSize) return stop(FailureKind.SIZE_MISMATCH, keep = false)
                    start = have
                    total = cr.total
                }
                200 -> {
                    start = 0
                    total = resp.header("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
                    if (have > 0) { part.delete(); have = 0 }
                }
                416 -> {
                    // Asked past the end: complete if the server's total is what we have.
                    val cr = ContentRange.parseUnsatisfied(resp.header("Content-Range"))
                    if (have > 0 && cr != null && cr == have && (req.expectedSize == null || req.expectedSize == have)) return Step.Complete(have, validator)
                    return Step.Restart
                }
                else -> {
                    val kind = statusFailure(code, resp.header("X-Error-Code"), req.hubSemantics)
                    return if (kind.retryable) Step.Retry(LlmFailure(kind, httpStatus = code), progressed = false, validator = null)
                    else stop(kind, keep = have > 0, status = code)
                }
            }
            if (total != null) {
                if (total > req.maxBytes) return stop(FailureKind.TOO_LARGE, keep = false)
                if (req.expectedSize != null && total != req.expectedSize) return stop(FailureKind.SIZE_MISMATCH, keep = false)
            }
            val newValidator = strongValidator(resp)
            if (start == 0L) listener.onValidator(newValidator)
            val remaining = total?.let { it - start }
            if (remaining != null) {
                val free = freeSpace(part)
                if (free < remaining + reserveBytes) return stop(FailureKind.NO_SPACE, keep = have > 0, needed = remaining + reserveBytes, free = free)
            }
            return stream(resp.body, part, start, total, req, isCancelled, listener, newValidator ?: validator)
        }
    }

    private fun stream(
        body: InputStream,
        part: File,
        start: Long,
        total: Long?,
        req: Request,
        isCancelled: () -> Boolean,
        listener: Listener,
        validator: String?,
    ): Step {
        part.parentFile?.mkdirs()
        var written = start
        val buf = ByteArray(BUFFER)
        val head = ByteArray(16)
        var headLen = 0
        var lastSpaceCheck = written
        var lastReport = -1L
        val limit = total ?: req.maxBytes
        try {
            FileOutputStream(part, start > 0).use { out ->
                while (true) {
                    if (isCancelled()) return stop(FailureKind.CANCELLED, keep = true)
                    val n = try {
                        body.read(buf)
                    } catch (e: SocketTimeoutException) {
                        out.flush()
                        return Step.Retry(LlmFailure(FailureKind.TIMEOUT), written > start, validator)
                    } catch (e: IOException) {
                        out.flush()
                        return Step.Retry(LlmFailure(FailureKind.NETWORK_LOST), written > start, validator)
                    }
                    if (n < 0) break
                    if (n == 0) continue
                    if (written + n > limit) {
                        return stop(if (total == null) FailureKind.TOO_LARGE else FailureKind.SIZE_MISMATCH, keep = false)
                    }
                    if (start == 0L && req.format != null && headLen < req.format.magicLength) {
                        val take = minOf(n, head.size - headLen)
                        System.arraycopy(buf, 0, head, headLen, take)
                        headLen += take
                        if (headLen >= req.format.magicLength && !req.format.matchesHeader(head, headLen)) {
                            return stop(FailureKind.UNSUPPORTED_FORMAT, keep = false)
                        }
                    }
                    try {
                        out.write(buf, 0, n)
                    } catch (e: IOException) {
                        val free = freeSpace(part)
                        return stop(if (free < reserveBytes) FailureKind.NO_SPACE else FailureKind.IO_ERROR, keep = true, free = free)
                    }
                    written += n
                    if (total == null && written - lastSpaceCheck >= SPACE_CHECK_INTERVAL) {
                        lastSpaceCheck = written
                        val free = freeSpace(part)
                        if (free < reserveBytes) return stop(FailureKind.NO_SPACE, keep = true, free = free)
                    }
                    if (lastReport < 0 || written - lastReport >= REPORT_INTERVAL) {
                        lastReport = written
                        listener.onProgress(Progress(written, total))
                    }
                }
                try {
                    out.flush()
                    out.fd.sync()
                } catch (e: IOException) {
                    return stop(FailureKind.IO_ERROR, keep = true)
                }
            }
        } catch (e: IOException) {
            // Opening the partial for writing failed.
            return stop(FailureKind.IO_ERROR, keep = written > 0)
        }
        listener.onProgress(Progress(written, total))
        if (total != null && written != total) {
            // The body ended early: the connection was cut. Resume from here.
            return Step.Retry(LlmFailure(FailureKind.NETWORK_LOST), written > start, validator)
        }
        if (req.format != null && written < req.format.magicLength) return stop(FailureKind.UNSUPPORTED_FORMAT, keep = false)
        if (req.expectedSize != null && written != req.expectedSize) return stop(FailureKind.SIZE_MISMATCH, keep = false)
        return Step.Complete(written, validator)
    }

    private fun strongValidator(resp: HttpResponse): String? {
        val etag = resp.header("ETag")?.trim()
        if (etag != null && etag.length in 3..200 && etag.startsWith("\"") && etag.endsWith("\"") && etag.all { it in ' '..'~' }) return etag
        return null // Last-Modified is a weak validator for If-Range; the checksum covers the rest.
    }

    companion object {
        const val DEFAULT_RESERVE = 256L * 1024 * 1024
        const val BUFFER = 256 * 1024
        const val REPORT_INTERVAL = 1L shl 20
        const val SPACE_CHECK_INTERVAL = 64L shl 20
        const val BACKOFF_MS = 2_000L
        const val MAX_CONNECTIONS = 64

        fun statusFailure(code: Int, errorCode: String?, hub: Boolean): FailureKind {
            if (hub) Hub.statusFailure(code, errorCode)?.let { return it }
            return when (code) {
                401, 403 -> FailureKind.ACCESS_DENIED
                404, 410 -> FailureKind.NOT_FOUND
                else -> FailureKind.SERVER_ERROR
            }
        }
    }
}

/** `Content-Range: bytes start-end/total` (total may be `*`). */
internal data class ContentRange(val start: Long, val end: Long, val total: Long?) {
    companion object {
        private val RANGE = Regex("^bytes (\\d{1,18})-(\\d{1,18})/(\\d{1,18}|\\*)$")
        private val UNSATISFIED = Regex("^bytes \\*/(\\d{1,18})$")

        fun parse(h: String?): ContentRange? {
            val m = RANGE.matchEntire(h?.trim() ?: return null) ?: return null
            val s = m.groupValues[1].toLong()
            val e = m.groupValues[2].toLong()
            val t = m.groupValues[3].takeIf { it != "*" }?.toLong()
            if (e < s || (t != null && e >= t)) return null
            return ContentRange(s, e, t)
        }

        /** The total from `bytes * /total` (a 416 answer). */
        fun parseUnsatisfied(h: String?): Long? = UNSATISFIED.matchEntire(h?.trim() ?: return null)?.groupValues?.get(1)?.toLong()
    }
}
