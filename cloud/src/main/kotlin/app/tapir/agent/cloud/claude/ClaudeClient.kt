package app.tapir.agent.cloud.claude

import app.tapir.agent.cloud.CloudClient
import app.tapir.agent.cloud.CloudError
import app.tapir.agent.cloud.CloudEvent
import app.tapir.agent.cloud.CloudReply
import app.tapir.agent.cloud.CloudRequest
import app.tapir.agent.cloud.CloudResult
import app.tapir.agent.cloud.ConnectionStatus
import app.tapir.agent.cloud.ModelCatalog
import app.tapir.agent.cloud.ModelInfo
import app.tapir.agent.cloud.ProviderConfig
import app.tapir.agent.cloud.internal.Attempt
import app.tapir.agent.cloud.internal.Endpoint
import app.tapir.agent.cloud.internal.EventGate
import app.tapir.agent.cloud.internal.Failure
import app.tapir.agent.cloud.internal.Failures
import app.tapir.agent.cloud.internal.HttpEngine
import app.tapir.agent.cloud.internal.HttpRequest
import app.tapir.agent.cloud.internal.HttpResponse
import app.tapir.agent.cloud.internal.ProviderError
import app.tapir.agent.cloud.internal.Redactor
import app.tapir.agent.cloud.internal.RetryPolicy
import app.tapir.agent.cloud.internal.SseReader
import app.tapir.agent.cloud.internal.arr
import app.tapir.agent.cloud.internal.bool
import app.tapir.agent.cloud.internal.encode
import app.tapir.agent.cloud.internal.obj
import app.tapir.agent.cloud.internal.parseObject
import app.tapir.agent.cloud.internal.pathSegment
import app.tapir.agent.cloud.internal.problem
import app.tapir.agent.cloud.internal.str
import app.tapir.agent.cloud.internal.toConnectionStatus
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** [CloudClient] for Anthropic's Messages API (raw HTTPS + SSE, API version [API_VERSION]). */
internal class ClaudeClient(
    override val config: ProviderConfig.Claude,
    private val engine: HttpEngine,
    private val endpoint: Endpoint,
    private val retry: RetryPolicy = RetryPolicy(),
    known: ModelInfo? = null,
) : CloudClient {

    private val redactor = Redactor(config.apiKey)

    /**
     * How the key is sent. Starts as `Authorization: Bearer` (what official clients of
     * [API_VERSION] send); switches to `x-api-key` for good once that header worked after a
     * Bearer 401 (i.e. it got a 2xx). Shared by every call on this instance; never logged.
     */
    @Volatile private var auth: AuthScheme = AuthScheme.Bearer

    /** Traits learned from the last listing, preferred over the built-in table. */
    private val listed = ConcurrentHashMap<String, ClaudeTraits>()

    init {
        // A model description from an earlier listing (by another client): its efforts are the
        // ones offered to the user, so the check below agrees with what the caller may send.
        known?.let { info ->
            listed[info.id] = ClaudeModels.traits(info.id).copy(
                efforts = ClaudeModels.ALL_EFFORTS.filter { e -> info.reasoningOptions.any { it.id == e } },
            )
        }
    }

    override suspend fun generate(request: CloudRequest, onEvent: (CloudEvent) -> Unit): CloudResult<CloudReply> {
        // No event after this returns, also when it was cancelled before the I/O thread stopped.
        val events = EventGate(onEvent)
        return try {
            streamReply(request, events)
        } finally {
            events.close()
        }
    }

    private suspend fun streamReply(request: CloudRequest, onEvent: (CloudEvent) -> Unit): CloudResult<CloudReply> {
        missingKey()?.let { return CloudResult.Err(it) }
        request.problem()?.let { return CloudResult.Err(CloudError.BadRequest(it)) }
        val traits = traitsFor(config.modelId)
        if (request.reasoning != null && request.reasoning !in traits.efforts) {
            return CloudResult.Err(CloudError.BadRequest("Reasoning option '${request.reasoning}' is not offered for ${config.modelId}"))
        }
        val body = ClaudeRequestBuilder.build(config.modelId, request, traits, config.refusalFallback).encode()
        return retry.run(onRetry = { n, wait, f -> onEvent(CloudEvent.Retrying(n, wait, f.error)) }) {
            val parser = ClaudeStreamParser(redactor, onEvent)
            call("POST", "/v1/messages", stream = true, body = body, notRetryableIf = { parser.delivered }) { resp ->
                if (resp.contentType?.contains("text/event-stream", ignoreCase = true) != true) {
                    resp.bodyText()
                    Attempt.Failed(Failures.malformed("Expected an event stream, got '${resp.contentType}'"))
                } else {
                    resp.body(MAX_STREAM_BYTES).use { parser.parse(SseReader(it)) }
                }
            }
        }
    }

    override suspend fun listModels(): CloudResult<ModelCatalog> {
        missingKey()?.let { return CloudResult.Err(it) }
        val models = mutableListOf<ModelInfo>()
        var after: String? = null
        for (page in 0 until MAX_PAGES) {
            val query = "?limit=1000" + (after?.let { "&after_id=" + pathSegment(it) } ?: "")
            val result = retry.run(onRetry = { _, _, _ -> }) {
                call("GET", "/v1/models$query", stream = false) { resp ->
                    readJson(resp)
                }
            }
            val json = when (result) {
                is CloudResult.Err -> return result
                is CloudResult.Ok -> result.value
            }
            val data = json.arr("data") ?: return CloudResult.Err(CloudError.MalformedResponse("Model list has no 'data'"))
            for (entry in data) {
                val (info, traits) = (entry as? JsonObject)?.let(ClaudeModels::fromListing) ?: continue
                listed[info.id] = traits
                models += info
            }
            after = json.str("last_id")
            if (json.bool("has_more") != true || after == null) break
        }
        val preselected = models.firstOrNull { it.id == ProviderConfig.Claude.DEFAULT_MODEL }?.id ?: models.firstOrNull()?.id
        return CloudResult.Ok(ModelCatalog(models, listingAvailable = true, preselectedId = preselected))
    }

    override fun describe(modelId: String): ModelInfo =
        ClaudeModels.info(modelId, traitsFor(modelId), null, null, null, null)

    override suspend fun testConnection(): ConnectionStatus {
        missingKey()?.let { return it.toConnectionStatus() }
        val result = retry.run(onRetry = { _, _, _ -> }) {
            call("GET", "/v1/models/" + pathSegment(config.modelId), stream = false) { resp ->
                readJson(resp)
            }
        }
        return when (result) {
            is CloudResult.Err -> result.error.toConnectionStatus()
            is CloudResult.Ok -> {
                ClaudeModels.fromListing(result.value)?.let { (info, traits) -> listed[info.id] = traits }
                ConnectionStatus.Works
            }
        }
    }

    private fun traitsFor(modelId: String): ClaudeTraits = listed[modelId] ?: ClaudeModels.traits(modelId)

    private fun missingKey(): CloudError? =
        if (config.apiKey.isEmpty()) CloudError.InvalidKey("No Anthropic API key is set") else null

    private fun headers(stream: Boolean, scheme: AuthScheme): List<Pair<String, String>> = buildList {
        when (scheme) {
            AuthScheme.Bearer -> add("authorization" to "Bearer ${config.apiKey}")
            AuthScheme.ApiKeyHeader -> add("x-api-key" to config.apiKey)
        }
        add("anthropic-version" to API_VERSION)
        if (stream) {
            add("content-type" to "application/json")
            add("accept" to "text/event-stream")
        } else {
            add("accept" to "application/json")
        }
        if (stream && config.refusalFallback) add("anthropic-beta" to FALLBACK_BETA)
    }

    /**
     * One attempt: an HTTP exchange where non-2xx becomes a classified [Failure], network errors
     * too. If the key is refused (401) with the Bearer header, the same request is sent once more
     * with `x-api-key` inside this attempt, so it does not use up the retry budget; never once
     * [notRetryableIf] says output already reached the caller. A 401 on the last scheme is final.
     */
    private suspend fun <T> call(
        method: String,
        path: String,
        stream: Boolean,
        body: ByteArray? = null,
        notRetryableIf: () -> Boolean = { false },
        onSuccess: (HttpResponse) -> Attempt<T>,
    ): Attempt<T> {
        val url = endpoint.url(path)
        val scheme = auth
        exchange(HttpRequest(method, url, headers(stream, scheme), body), fallBackOn401 = scheme == AuthScheme.Bearer, notRetryableIf, onSuccess = onSuccess)
            ?.let { return it }
        val second = exchange(
            HttpRequest(method, url, headers(stream, AuthScheme.ApiKeyHeader), body), fallBackOn401 = false, notRetryableIf,
            onAccepted = { auth = AuthScheme.ApiKeyHeader }, onSuccess,
        )
        return checkNotNull(second)
    }

    /**
     * One HTTP exchange; null means "401 with a scheme that may fall back" (body drained).
     * [onAccepted] runs before [onSuccess] on any 2xx.
     */
    private suspend fun <T> exchange(
        request: HttpRequest,
        fallBackOn401: Boolean,
        notRetryableIf: () -> Boolean,
        onAccepted: () -> Unit = {},
        onSuccess: (HttpResponse) -> Attempt<T>,
    ): Attempt<T>? = try {
        engine.execute(endpoint, request) { resp ->
            when {
                resp.status in 200..299 -> {
                    onAccepted()
                    onSuccess(resp)
                }
                resp.status == 401 && fallBackOn401 && !notRetryableIf() -> {
                    resp.bodyText()
                    null
                }
                resp.status == 401 -> Attempt.Failed(httpFailure(resp).notRetryable())
                else -> Attempt.Failed(httpFailure(resp))
            }
        }
    } catch (e: IOException) {
        val f = Failures.network(e, redactor)
        Attempt.Failed(if (notRetryableIf()) f.notRetryable() else f)
    }

    private fun readJson(resp: HttpResponse): Attempt<JsonObject> {
        val text = resp.body(MAX_JSON_BYTES).use { it.readBytes().toString(Charsets.UTF_8) }
        return parseObject(text)?.let { Attempt.Success(it) } ?: Attempt.Failed(Failures.malformed("Invalid JSON from the models endpoint"))
    }

    private fun httpFailure(resp: HttpResponse): Failure {
        val body = redactor.redact(resp.bodyText())
        val err = parseObject(body)?.obj("error")
        val provider = ProviderError(
            message = err?.str("message")?.let(redactor::redact),
            type = err?.str("type"),
            code = err?.obj("details")?.str("error_code"),
            param = null,
        )
        return Failures.http(
            resp.status, provider,
            Failures.retryAfterMillis(resp::header),
            Failures.shouldRetryHeader(resp.header("x-should-retry")),
        )
    }

    private enum class AuthScheme { Bearer, ApiKeyHeader }

    companion object {
        const val API_VERSION = "2026-10-21"
        const val FALLBACK_BETA = "server-side-fallback-2026-07-01"
        private const val MAX_STREAM_BYTES = 64L * 1024 * 1024
        private const val MAX_JSON_BYTES = 8L * 1024 * 1024
        private const val MAX_PAGES = 10
    }
}
