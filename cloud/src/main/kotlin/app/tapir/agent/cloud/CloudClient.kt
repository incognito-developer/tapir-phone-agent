package app.tapir.agent.cloud

import app.tapir.agent.cloud.claude.ClaudeClient
import app.tapir.agent.cloud.gemini.GeminiClient
import app.tapir.agent.cloud.internal.Endpoint
import app.tapir.agent.cloud.internal.HttpEngine
import app.tapir.agent.cloud.openai.ChatCompletionsClient

/**
 * A remote model behind one neutral interface. Create one with [create]; it is thread-safe and
 * cheap to keep for the lifetime of a configuration.
 *
 * All functions are main-safe (blocking I/O runs on Dispatchers.IO), never throw for expected
 * failures, retry transient ones, and honour coroutine cancellation by closing the connection.
 * Nothing (prompts, screenshots, answers, keys) is logged.
 */
interface CloudClient {
    /** The configuration this client was created with. */
    val config: ProviderConfig

    /**
     * Streams one reply for [request] from [ProviderConfig.modelId].
     *
     * @param onEvent receives deltas as they arrive (background thread). A transient failure is
     *   retried only while no delta has been delivered yet.
     */
    suspend fun generate(
        request: CloudRequest,
        onEvent: (CloudEvent) -> Unit = {},
    ): CloudResult<CloudReply>

    /**
     * Lists the provider's models. An OpenAI-compatible server without a usable `/models`
     * endpoint yields `Ok` with [ModelCatalog.listingAvailable] = false, not an error.
     */
    suspend fun listModels(): CloudResult<ModelCatalog>

    /**
     * What this module knows about [modelId] without a network call (built-in tables for Claude,
     * generic defaults for OpenAI-compatible servers and Gemini). Prefer the entry from [listModels] when
     * available.
     */
    fun describe(modelId: String): ModelInfo

    /**
     * A cheap call that tells whether host, key and [ProviderConfig.modelId] work. Claude: one
     * `GET /v1/models/{id}` (no tokens). OpenAI / OpenAI-compatible: `GET /models`, plus a tiny chat
     * completion (a few tokens) when the listing is missing or does not contain the model. Gemini:
     * one tiny generation (a few tokens), since a model listing does not show that the project may
     * run models.
     */
    suspend fun testConnection(): ConnectionStatus

    companion object {
        /**
         * Creates the client for [config], or [CloudError.BadRequest] (with a user-presentable
         * reason) if an [ProviderConfig.OpenAiCompatible] base URL fails [BaseUrlPolicy].
         *
         * @param listed the model's description from an earlier [listModels] (by any client), so
         *   this client accepts exactly the reasoning options that listing offered (Claude, Gemini).
         */
        fun create(config: ProviderConfig, timeouts: Timeouts = Timeouts(), listed: ModelInfo? = null): CloudResult<CloudClient> {
            val engine = HttpEngine(timeouts)
            return when (config) {
                is ProviderConfig.Claude ->
                    CloudResult.Ok(ClaudeClient(config, engine, Endpoint.parse(ProviderConfig.Claude.HOST, false)!!, known = listed?.takeIf { it.id == config.modelId }))
                is ProviderConfig.OpenAi ->
                    CloudResult.Ok(ChatCompletionsClient(config, engine, Endpoint.parse(ProviderConfig.OpenAi.BASE_URL, false)!!))
                is ProviderConfig.Gemini ->
                    CloudResult.Ok(GeminiClient(config, engine, Endpoint.parse(ProviderConfig.Gemini.BASE_URL, false)!!, known = listed?.takeIf { it.id == config.modelId }))
                is ProviderConfig.OpenAiCompatible -> {
                    val checked = Endpoint.check(config.baseUrl, config.allowCleartextLan)
                    val endpoint = checked.endpoint
                        ?: return CloudResult.Err(CloudError.BadRequest(checked.problem ?: "Invalid base URL"))
                    CloudResult.Ok(ChatCompletionsClient(config, engine, endpoint))
                }
            }
        }
    }
}
