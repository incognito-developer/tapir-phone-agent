package app.tapir.agent.cloud.openai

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
import app.tapir.agent.cloud.internal.parseObject
import app.tapir.agent.cloud.internal.problem
import app.tapir.agent.cloud.internal.toConnectionStatus
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/**
 * [CloudClient] for Chat Completions: serves both [ProviderConfig.OpenAi] (fixed host, key
 * required, OpenAI defaults) and [ProviderConfig.OpenAiCompatible] (any server, optional key).
 */
internal class ChatCompletionsClient(
    override val config: ProviderConfig,
    private val engine: HttpEngine,
    private val endpoint: Endpoint,
    private val retry: RetryPolicy = RetryPolicy(),
) : CloudClient {

    init {
        require(config is ProviderConfig.OpenAi || config is ProviderConfig.OpenAiCompatible) { "Not a Chat Completions config" }
    }

    private val isOpenAi = config is ProviderConfig.OpenAi

    private val redactor = Redactor(config.apiKey)

    /** OpenAI documents `medium` as its default effort; other servers don't say. */
    private val defaultEffort = if (isOpenAi) "medium" else null

    /** Learned request dialect, kept once a request with it succeeded. */
    private val dialect = AtomicReference(OpenAiDialect())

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
        if (request.reasoning != null && request.reasoning !in OpenAiModels.ACCEPTED_EFFORTS) {
            return CloudResult.Err(CloudError.BadRequest("Unknown reasoning option '${request.reasoning}'"))
        }
        var current = dialect.get()
        repeat(MAX_DIALECT_ADJUSTMENTS + 1) { adjustment ->
            val body = OpenAiRequestBuilder.build(config.modelId, request, current).encode()
            val result = retry.run(onRetry = { n, wait, f -> onEvent(CloudEvent.Retrying(n, wait, f.error)) }) {
                val parser = OpenAiStreamParser(redactor, onEvent)
                call(HttpRequest("POST", endpoint.url("/chat/completions"), headers(stream = true), body), { parser.delivered }) { resp ->
                    val type = resp.contentType.orEmpty()
                    when {
                        type.contains("text/event-stream", ignoreCase = true) ->
                            resp.body(MAX_STREAM_BYTES).use { parser.parseStream(SseReader(it)) }
                        type.contains("json", ignoreCase = true) -> {
                            val json = resp.body(MAX_JSON_BYTES).use { parseObject(it.readBytes().toString(Charsets.UTF_8)) }
                            json?.let(parser::parseCompletion) ?: Attempt.Failed(Failures.malformed("Invalid JSON completion"))
                        }
                        else -> {
                            resp.bodyText()
                            Attempt.Failed(Failures.malformed("Unexpected response type '$type'"))
                        }
                    }
                }
            }
            val error = (result as? CloudResult.Err)?.error
            val next = (error as? CloudError.BadRequest)?.let { current.adjustedFor(it.message) }
            if (next == null || adjustment == MAX_DIALECT_ADJUSTMENTS) {
                if (result is CloudResult.Ok) dialect.set(current)
                return result
            }
            current = next
        }
        error("unreachable")
    }

    override suspend fun listModels(): CloudResult<ModelCatalog> {
        missingKey()?.let { return CloudResult.Err(it) }
        val result = retry.run(onRetry = { _, _, _ -> }) {
            call(HttpRequest("GET", endpoint.url("/models"), headers(stream = false)), { false }, ::readListing)
        }
        val listing = when (result) {
            is CloudResult.Ok -> result.value
            is CloudResult.Err -> return when (result.error) {
                is CloudError.ModelNotFound, is CloudError.BadRequest ->
                    CloudResult.Ok(ModelCatalog(emptyList(), listingAvailable = false, preselectedId = null))
                else -> result
            }
        }
        val models = listing?.arr("data")?.mapNotNull { (it as? JsonObject)?.let { e -> OpenAiModels.fromListing(e, defaultEffort) } }
            ?: return CloudResult.Ok(ModelCatalog(emptyList(), listingAvailable = false, preselectedId = null))
        val preselected = models.firstOrNull { OpenAiModels.sameModel(it.id, config.modelId) }?.id
        return CloudResult.Ok(ModelCatalog(models, listingAvailable = true, preselectedId = preselected))
    }

    override fun describe(modelId: String): ModelInfo = OpenAiModels.describe(modelId, defaultEffort = defaultEffort)

    private fun missingKey(): CloudError? =
        if (isOpenAi && config.apiKey.isEmpty()) CloudError.InvalidKey("No OpenAI API key is set") else null

    override suspend fun testConnection(): ConnectionStatus {
        val catalog = when (val listed = listModels()) {
            is CloudResult.Err -> return listed.error.toConnectionStatus()
            is CloudResult.Ok -> listed.value
        }
        if (catalog.models.any { OpenAiModels.sameModel(it.id, config.modelId) }) return ConnectionStatus.Works
        // Listing missing or incomplete (many servers list only some models): ask the model itself.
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

    private fun headers(stream: Boolean): List<Pair<String, String>> = buildList {
        if (config.apiKey.isNotEmpty()) add("Authorization" to "Bearer ${config.apiKey}")
        if (stream) {
            add("Content-Type" to "application/json")
            add("Accept" to "text/event-stream")
        } else {
            add("Accept" to "application/json")
        }
    }

    /** A `/models` body, or null (as success) when the endpoint answers with something unusable. */
    private fun readListing(resp: HttpResponse): Attempt<JsonObject?> {
        if (resp.contentType?.contains("json", ignoreCase = true) != true) {
            resp.bodyText()
            return Attempt.Success(null)
        }
        val text = resp.body(MAX_JSON_BYTES).use { it.readBytes().toString(Charsets.UTF_8) }
        return Attempt.Success(parseObject(text))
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

    private fun httpFailure(resp: HttpResponse): Failure {
        // 405/501: the endpoint does not exist on this server - same meaning as 404 for listings.
        val status = if (resp.status == 405 || resp.status == 501) 404 else resp.status
        return Failures.http(
            status,
            OpenAiErrors.parse(resp.bodyText(), redactor),
            Failures.retryAfterMillis(resp::header),
            Failures.shouldRetryHeader(resp.header("x-should-retry")),
        )
    }

    private companion object {
        const val MAX_DIALECT_ADJUSTMENTS = 2
        const val MAX_STREAM_BYTES = 64L * 1024 * 1024
        const val MAX_JSON_BYTES = 8L * 1024 * 1024
        const val PROBE_TOKENS = 32
    }
}
