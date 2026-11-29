package app.tapir.agent.cloud

import app.tapir.agent.cloud.claude.ClaudeClient
import app.tapir.agent.cloud.gemini.GeminiClient
import app.tapir.agent.cloud.internal.Endpoint
import app.tapir.agent.cloud.internal.HttpEngine
import app.tapir.agent.cloud.internal.RetryPolicy
import app.tapir.agent.cloud.openai.ChatCompletionsClient
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** A request the fake server received. */
class Recorded(val method: String, val path: String, val headers: Map<String, String>, val body: String)

/** What the fake server answers. */
fun interface Responder {
    fun respond(exchange: HttpExchange)
}

/**
 * Local plain-HTTP server on 127.0.0.1 for tests. Responders are used in order; the last one
 * repeats. Requests are recorded with lower-cased header names.
 */
internal class FakeServer : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    private val responders = ConcurrentLinkedQueue<Responder>()
    @Volatile private var last: Responder = Responder { respond(it, 500, "text/plain", "no responder") }
    val requests = CopyOnWriteArrayList<Recorded>()

    init {
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val headers = ex.requestHeaders.entries.associate { (k, v) -> k.lowercase() to v.joinToString(",") }
            requests += Recorded(ex.requestMethod, ex.requestURI.toString(), headers, body)
            val r = responders.poll()?.also { last = it } ?: last
            try {
                r.respond(ex)
            } catch (_: java.io.IOException) {
                // client went away
            } finally {
                ex.close()
            }
        }
        server.start()
    }

    val root: String get() = "http://127.0.0.1:${server.address.port}"

    fun enqueue(vararg r: Responder): FakeServer {
        responders.addAll(r)
        return this
    }

    override fun close() {
        server.stop(0)
        (server.executor as java.util.concurrent.ExecutorService).shutdownNow()
    }

    fun claude(
        key: String = TEST_KEY,
        model: String = "claude-opus-5-5",
        fallback: Boolean = false,
        retry: RetryPolicy = noWaitRetry(),
        timeouts: Timeouts = Timeouts(2_000, 5_000),
        known: ModelInfo? = null,
    ) = ClaudeClient(
        ProviderConfig.Claude(key, model, fallback),
        HttpEngine(timeouts),
        Endpoint.parse(root, allowCleartextLan = true)!!,
        retry,
        known,
    )

    fun openAi(
        key: String = TEST_KEY,
        model: String = "gpt-test",
        path: String = "/v1",
        retry: RetryPolicy = noWaitRetry(),
        timeouts: Timeouts = Timeouts(2_000, 5_000),
    ) = ChatCompletionsClient(
        ProviderConfig.OpenAiCompatible(root + path, key, model, allowCleartextLan = true),
        HttpEngine(timeouts),
        Endpoint.parse(root + path, allowCleartextLan = true)!!,
        retry,
    )

    /** The [ProviderConfig.OpenAi] preset, pointed at this server through the internal endpoint seam. */
    fun openAiPreset(key: String = TEST_KEY, model: String = "gpt-test") = ChatCompletionsClient(
        ProviderConfig.OpenAi(key, model),
        HttpEngine(Timeouts(2_000, 5_000)),
        Endpoint.parse("$root/v1", allowCleartextLan = true)!!,
        noWaitRetry(),
    )

    /** The [ProviderConfig.Gemini] client, pointed at this server through the internal endpoint seam. */
    fun gemini(
        key: String = TEST_KEY,
        model: String = "gemini-test",
        retry: RetryPolicy = noWaitRetry(),
        known: ModelInfo? = null,
    ) = GeminiClient(
        ProviderConfig.Gemini(key, model),
        HttpEngine(Timeouts(2_000, 5_000)),
        Endpoint.parse("$root/v1beta", allowCleartextLan = true)!!,
        retry,
        known,
    )

    companion object {
        /** A fake key; never a real one. */
        const val TEST_KEY = "sk-test-0123456789abcdefSECRET"

        fun respond(ex: HttpExchange, status: Int, type: String, body: String, headers: Map<String, String> = emptyMap()) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", type)
            headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
            ex.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) }
        }

        fun json(status: Int, body: String, headers: Map<String, String> = emptyMap()) =
            Responder { respond(it, status, "application/json", body, headers) }

        fun sse(body: String) = Responder { respond(it, 200, "text/event-stream", body) }

        /** Builds an SSE body from (event, data) pairs. */
        fun events(vararg pairs: Pair<String?, String>): String = pairs.joinToString("") { (event, data) ->
            (if (event != null) "event: $event\n" else "") + "data: $data\n\n"
        }
    }
}

/** Retries without sleeping; records the delays that would have been waited. */
internal fun noWaitRetry(delays: MutableList<Long> = mutableListOf()) = RetryPolicy(sleep = { delays += it })
