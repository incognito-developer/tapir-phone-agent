package app.tapir.agent.cloud.gemini

import app.tapir.agent.cloud.CloudClient
import app.tapir.agent.cloud.CloudError
import app.tapir.agent.cloud.CloudEvent
import app.tapir.agent.cloud.CloudReply
import app.tapir.agent.cloud.CloudRequest
import app.tapir.agent.cloud.CloudResult
import app.tapir.agent.cloud.ConnectionStatus
import app.tapir.agent.cloud.ModelCatalog
import app.tapir.agent.cloud.ModelInfo
import app.tapir.agent.cloud.Part
import app.tapir.agent.cloud.ProviderConfig
import app.tapir.agent.cloud.Role
import app.tapir.agent.cloud.Turn
import app.tapir.agent.cloud.internal.Attempt
import app.tapir.agent.cloud.internal.Endpoint
import app.tapir.agent.cloud.internal.EventGate
import app.tapir.agent.cloud.internal.Failure
import app.tapir.agent.cloud.internal.Failures
import app.tapir.agent.cloud.internal.HttpEngine
import app.tapir.agent.cloud.internal.HttpRequest
import app.tapir.agent.cloud.internal.HttpResponse
import app.tapir.agent.cloud.internal.Redactor
import app.tapir.agent.cloud.internal.RetryPolicy
import app.tapir.agent.cloud.internal.SseReader
import app.tapir.agent.cloud.internal.arr
import app.tapir.agent.cloud.internal.encode
import app.tapir.agent.cloud.internal.parseJson
import app.tapir.agent.cloud.internal.parseObject
import app.tapir.agent.cloud.internal.pathSegment
import app.tapir.agent.cloud.internal.problem
import app.tapir.agent.cloud.internal.str
import app.tapir.agent.cloud.internal.toConnectionStatus
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * [CloudClient] for Google's Gemini API, `generateContent` streamed over SSE
 * (`:streamGenerateContent?alt=sse`). The key goes only in the `x-goog-api-key` header.
 */
internal class GeminiClient(
    override val config: ProviderConfig.Gemini,
    private val engine: HttpEngine,
    private val endpoint: Endpoint,
    private val retry: RetryPolicy = RetryPolicy(),
    known: ModelInfo? = null,
) : CloudClient {

    private val redactor = Redactor(config.apiKey)

    /** Descriptions from the last listing (or the one passed in), preferred over [GeminiModels.describe]. */
    private val listed = ConcurrentHashMap<String, ModelInfo>()

    private val modelId = GeminiModels.bareId(config.modelId)

    init {
        known?.let { listed[GeminiModels.bareId(it.id)] = it }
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
        if (request.reasoning != null && describe(modelId).reasoningOptions.none { it.id == request.reasoning }) {
            return CloudResult.Err(CloudError.BadRequest("Reasoning option '${request.reasoning}' is not offered for $modelId"))
        }
        val body = GeminiRequestBuilder.build(modelId, request).encode()
        val url = endpoint.url("/models/" + pathSegment(modelId) + ":streamGenerateContent?alt=sse")
        return retry.run(onRetry = { n, wait, f -> onEvent(CloudEvent.Retrying(n, wait, f.error)) }) {
            val parser = GeminiStreamParser(redactor, onEvent)
            call(HttpRequest("POST", url, headers(stream = true), body), { parser.delivered }) { resp ->
                val type = resp.contentType.orEmpty()
                when {
                    type.contains("text/event-stream", ignoreCase = true) ->
                        resp.body(MAX_STREAM_BYTES).use { parser.parseStream(SseReader(it)) }
                    type.contains("json", ignoreCase = true) -> {
                        val json = resp.body(MAX_JSON_BYTES).use { parseJson(it.readBytes().toString(Charsets.UTF_8)) }
                        json?.let(parser::parseBody) ?: Attempt.Failed(Failures.malformed("Invalid JSON response"))
                    }
                    else -> {
                        resp.bodyText()
                        Attempt.Failed(Failures.malformed("Unexpected response type '$type'"))
                    }
                }
            }
        }
    }

    override suspend fun listModels(): CloudResult<ModelCatalog> {
        missingKey()?.let { return CloudResult.Err(it) }
        val models = mutableListOf<ModelInfo>()
        var token: String? = null
        for (page in 0 until MAX_PAGES) {
            val query = token?.let { "?pageToken=" + pathSegment(it) } ?: ""
            val result = retry.run(onRetry = { _, _, _ -> }) {
                call(HttpRequest("GET", endpoint.url("/models$query"), headers(stream = false)), { false }, ::readJson)
            }
            val json = when (result) {
                is CloudResult.Err -> return result
                is CloudResult.Ok -> result.value
            }
            val entries = json.arr("models")
            if (entries == null && page == 0 && json.isNotEmpty()) return CloudResult.Err(CloudError.MalformedResponse("Model list has no 'models'"))
            entries?.forEach { e ->
                (e as? JsonObject)?.let(GeminiModels::fromListing)?.let { info ->
                    listed[info.id] = info
                    models += info
                }
            }
            token = json.str("nextPageToken")?.takeIf { it.isNotEmpty() } ?: break
        }
        val preselected = models.firstOrNull { it.id == modelId }?.id
        return CloudResult.Ok(ModelCatalog(models, listingAvailable = true, preselectedId = preselected))
    }

    override fun describe(modelId: String): ModelInfo =
        listed[GeminiModels.bareId(modelId)] ?: GeminiModels.describe(GeminiModels.bareId(modelId))

    /** A tiny generation: a listing only shows that the key exists, not that the project may run models. */
    override suspend fun testConnection(): ConnectionStatus {
        val probe = CloudRequest(
            system = "",
            tools = emptyList(),
            turns = listOf(Turn(Role.User, listOf(Part.Text("Reply with OK.")))),
            maxOutputTokens = PROBE_TOKENS,
            promptCaching = false,
        )
        return when (val reply = generate(probe)) {
            is CloudResult.Ok -> ConnectionStatus.Works
            is CloudResult.Err -> reply.error.toConnectionStatus()
        }
    }

    private fun missingKey(): CloudError? =
        if (config.apiKey.isEmpty()) CloudError.InvalidKey("No Gemini API key is set") else null

    private fun headers(stream: Boolean): List<Pair<String, String>> = buildList {
        add("x-goog-api-key" to config.apiKey)
        if (stream) {
            add("Content-Type" to "application/json")
            add("Accept" to "text/event-stream")
        } else {
            add("Accept" to "application/json")
        }
    }

    private fun readJson(resp: HttpResponse): Attempt<JsonObject> {
        val text = resp.body(MAX_JSON_BYTES).use { it.readBytes().toString(Charsets.UTF_8) }
        return parseObject(text)?.let { Attempt.Success(it) } ?: Attempt.Failed(Failures.malformed("Invalid JSON from the models endpoint"))
    }

    private suspend fun <T> call(
        request: HttpRequest,
        notRetryableIf: () -> Boolean,
        onSuccess: (HttpResponse) -> Attempt<T>,
    ): Attempt<T> = try {
        engine.execute(endpoint, request) { resp ->
            if (resp.status in 200..299) onSuccess(resp) else Attempt.Failed(httpFailure(resp))
        }
    } catch (e: IOException) {
        val f = Failures.network(e, redactor)
        Attempt.Failed(if (notRetryableIf()) f.notRetryable() else f)
    }

    private fun httpFailure(resp: HttpResponse): Failure =
        GeminiErrors.failure(resp.status, GeminiErrors.parse(resp.bodyText(), redactor), Failures.retryAfterMillis(resp::header))

    private companion object {
        const val MAX_STREAM_BYTES = 64L * 1024 * 1024
        const val MAX_JSON_BYTES = 8L * 1024 * 1024
        const val MAX_PAGES = 10
        const val PROBE_TOKENS = 32
    }
}
