package app.tapir.agent.cloud.internal

import app.tapir.agent.cloud.Timeouts
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** One HTTP request. Header values may contain the key; never log or stringify them. */
internal class HttpRequest(
    val method: String,
    val url: String,
    val headers: List<Pair<String, String>>,
    val body: ByteArray? = null,
) {
    override fun toString(): String = "HttpRequest($method $url)"
}

/**
 * A response whose body can be read once, within size caps. Once the call is cancelled
 * ([stopped]), every read of a body fails: nothing more is read, so nothing more is parsed.
 */
internal class HttpResponse(
    val status: Int,
    private val conn: HttpURLConnection,
    private val stopped: () -> Boolean = { false },
) {
    fun header(name: String): String? = conn.getHeaderField(name)

    val contentType: String? get() = conn.contentType

    /** The success body, capped at [maxBytes] and buffered (no need to buffer it again). */
    fun body(maxBytes: Long): InputStream =
        StoppableInputStream(BufferedInputStream(CappedInputStream(conn.inputStream, maxBytes)), stopped)

    /** The (error) body as text, truncated at [maxBytes]; empty if there is none. */
    fun bodyText(maxBytes: Int = MAX_ERROR_BODY): String {
        val stream = (if (status >= 400) conn.errorStream else runCatching { conn.inputStream }.getOrNull())
            ?: return ""
        return StoppableInputStream(stream, stopped).use { readUpTo(it, maxBytes).toString(Charsets.UTF_8) }
    }

    companion object {
        const val MAX_ERROR_BODY = 64 * 1024

        private fun readUpTo(input: InputStream, max: Int): ByteArray {
            val buf = ByteArray(max)
            var n = 0
            while (n < max) {
                val r = input.read(buf, n, max - n)
                if (r < 0) break
                n += r
            }
            return buf.copyOf(n)
        }
    }
}

/** The body exceeded its cap. */
internal class ResponseTooLargeException : IOException("Response exceeded the size limit")

/** Malformed stream framing (e.g. an over-long SSE line). */
internal class MalformedStreamException(message: String) : IOException(message)

internal class CappedInputStream(input: InputStream, private val max: Long) : FilterInputStream(input) {
    private var count = 0L

    override fun read(): Int {
        val b = super.read()
        if (b >= 0) bump(1)
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = super.read(b, off, len)
        if (n > 0) bump(n.toLong())
        return n
    }

    private fun bump(n: Long) {
        count += n
        if (count > max) throw ResponseTooLargeException()
    }
}

/** Fails every read once [stopped] says so. It sits above any buffer, so nothing buffered is passed on either. */
internal class StoppableInputStream(input: InputStream, private val stopped: () -> Boolean) : FilterInputStream(input) {
    override fun read(): Int {
        check()
        return super.read()
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        check()
        return super.read(b, off, len)
    }

    override fun skip(n: Long): Long {
        check()
        return super.skip(n)
    }

    private fun check() {
        if (stopped()) throw InterruptedIOException(CANCELLED)
    }

    companion object {
        const val CANCELLED = "The call was cancelled"
    }
}

/**
 * Passes events to [sink] until [close]. [close] waits for a delivery in progress, so no event
 * reaches [sink] once it has returned: a client closes its gate when its call ends, also when the
 * call is cancelled and [HttpEngine.execute] did not wait for the I/O thread. Sinks run on the
 * I/O thread and must stay short.
 */
internal class EventGate<E>(private val sink: (E) -> Unit) : (E) -> Unit {
    private val lock = Any()
    private var open = true

    override fun invoke(event: E) = synchronized(lock) {
        if (open) sink(event)
    }

    fun close() = synchronized(lock) { open = false }
}

/**
 * Raw HTTPS over [HttpURLConnection]: no redirects, no caches, fixed timeouts. The blocking work
 * runs on [dispatcher].
 *
 * Cancelling the calling coroutine rethrows the CancellationException at once: the caller never
 * waits for the I/O thread, whatever it is blocked in. That thread stops at its next read of the
 * body ([HttpResponse] fails every read once cancelled) or step of the exchange, and the
 * connection is disconnected on another thread of [dispatcher], because
 * [HttpURLConnection.disconnect] can block. The JDK's client closes a chunked body before the
 * socket, under the lock that its reader holds while it waits for bytes, so a disconnect waits
 * for the next bytes (or the read timeout), and a reader that keeps receiving bytes can keep
 * re-taking that lock first. Android's client (OkHttp) closes the socket at once. Either way the
 * I/O thread and its socket end no later than the connect or read timeout.
 */
internal class HttpEngine(
    private val timeouts: Timeouts,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /**
     * Sends [request] to [endpoint]'s host and passes the response to [handle] on the I/O thread.
     * Throws [IOException] for network failures.
     */
    suspend fun <T> execute(endpoint: Endpoint, request: HttpRequest, handle: (HttpResponse) -> T): T {
        val uri = URI(request.url)
        // The key may only go to the configured host over the configured scheme.
        require(uri.host.equals(endpoint.host, ignoreCase = true) && uri.scheme == endpoint.scheme) {
            "Request host does not match the configured endpoint"
        }
        val io = dispatcher.asExecutor()
        val exchange = Exchange(uri, request, handle)
        try {
            return suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { exchange.cancel(io) }
                // After a cancellation the result (or failure) is dropped by the continuation.
                io.execute { cont.resumeWith(runCatching { exchange.run() }) }
            }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw e
        }
    }

    /** One request on the I/O thread ([run]), cancelled from any thread ([cancel]). */
    private inner class Exchange<T>(
        private val uri: URI,
        private val request: HttpRequest,
        private val handle: (HttpResponse) -> T,
    ) {
        @Volatile private var stopped = false
        private val connection = AtomicReference<HttpURLConnection?>()
        private val finished = AtomicBoolean(false)
        private val disconnected = AtomicBoolean(false)

        fun run(): T {
            checkStopped()
            val conn = uri.toURL().openConnection() as HttpURLConnection
            connection.set(conn)
            try {
                checkStopped() // cancelled before [cancel] could see conn
                configure(conn, request)
                request.body?.let { body ->
                    conn.doOutput = true
                    // No fixed-length streaming mode: in that mode the JDK's client drops
                    // the error body of a 401, which we need for a useful message.
                    conn.outputStream.use { it.write(body) }
                }
                val status = conn.responseCode
                checkStopped()
                val result = handle(HttpResponse(status, conn) { stopped })
                // Bodies are closed by [handle]; keep the socket for keep-alive reuse.
                finished.set(true)
                return result
            } catch (e: Throwable) {
                disconnect(conn)
                throw e
            }
        }

        /** Never blocks: the disconnect runs on another thread. */
        fun cancel(io: Executor) {
            stopped = true
            val conn = connection.get() ?: return // [run] sees [stopped] once it has set it
            if (!finished.get()) io.execute { disconnect(conn) }
        }

        private fun checkStopped() {
            if (stopped) throw InterruptedIOException(StoppableInputStream.CANCELLED)
        }

        /** Once per call: two concurrent disconnects of one JDK connection can fail. */
        private fun disconnect(conn: HttpURLConnection) {
            if (!disconnected.compareAndSet(false, true)) return
            try {
                conn.disconnect()
            } catch (_: Exception) {
                // The call has failed or was cancelled already; nothing to add.
            }
        }
    }

    private fun configure(conn: HttpURLConnection, request: HttpRequest) {
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        conn.connectTimeout = timeouts.connectMillis
        conn.readTimeout = timeouts.readMillis
        conn.requestMethod = request.method
        conn.setRequestProperty("User-Agent", "TapirCloud/1")
        for ((name, value) in request.headers) conn.setRequestProperty(name, value)
    }
}
