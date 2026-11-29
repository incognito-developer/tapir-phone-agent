package app.tapir.agent.cloud

/**
 * Which provider a [CloudClient] talks to, with the credentials and model it uses.
 *
 * The API key is never part of [toString], and the client sends it only in the auth header of
 * requests to the configured host. Store it securely yourself (e.g. Android Keystore); this
 * module never persists it.
 */
sealed class ProviderConfig {
    /** The model every generation request and the connection test use. */
    abstract val modelId: String

    internal abstract val apiKey: String

    /**
     * Anthropic's Claude Messages API at the fixed host [HOST].
     *
     * @param apiKey the user's Anthropic API key, sent as `Authorization: Bearer <key>`; after a
     *   401 the request is repeated once with `x-api-key: <key>`, and that header is kept for the
     *   client's later calls if it worked. API keys only (no OAuth/sign-in tokens). A blank key
     *   fails fast with [CloudError.InvalidKey] without any network call.
     * @param modelId a model id exactly as `GET /v1/models` lists it (never add a date suffix).
     * @param refusalFallback opt into Anthropic's server-side refusal fallback
     *   (`fallbacks: "default"`, beta `server-side-fallback-2026-07-01`): when a safety classifier
     *   declines, the API re-runs the request on another model that is billed at that model's
     *   rates. OFF by default because the owner pays per model and must choose. Only some models
     *   accept it (Fable 5.x, Opus 5 / 5.5, Sonnet 5.5); others answer [CloudError.BadRequest].
     */
    class Claude(
        apiKey: String,
        override val modelId: String = DEFAULT_MODEL,
        val refusalFallback: Boolean = false,
    ) : ProviderConfig() {
        override val apiKey: String = apiKey.trim()

        override fun toString(): String =
            "ProviderConfig.Claude(modelId=$modelId, refusalFallback=$refusalFallback, apiKey=${redactedLabel()})"

        override fun equals(other: Any?): Boolean =
            other is Claude && other.apiKey == apiKey && other.modelId == modelId &&
                other.refusalFallback == refusalFallback

        override fun hashCode(): Int = 31 * (31 * apiKey.hashCode() + modelId.hashCode()) + refusalFallback.hashCode()

        companion object {
            /** The only host this client ever talks to. */
            const val HOST: String = "https://api.anthropic.com"

            /** Preselected when the account lists it. */
            const val DEFAULT_MODEL: String = "claude-opus-5-5"
        }
    }

    /**
     * OpenAI's own API at the fixed root [BASE_URL] (Chat Completions).
     *
     * @param apiKey the user's OpenAI key, sent as `Authorization: Bearer <key>`. Required: a blank
     *   key fails fast with [CloudError.InvalidKey] without any network call.
     * @param modelId e.g. one of the ids [CloudClient.listModels] returns.
     */
    class OpenAi(
        apiKey: String,
        override val modelId: String,
    ) : ProviderConfig() {
        override val apiKey: String = apiKey.trim()

        override fun toString(): String = "ProviderConfig.OpenAi(modelId=$modelId, apiKey=${redactedLabel()})"

        override fun equals(other: Any?): Boolean = other is OpenAi && other.apiKey == apiKey && other.modelId == modelId

        override fun hashCode(): Int = 31 * apiKey.hashCode() + modelId.hashCode()

        companion object {
            /** The only root this config ever talks to. */
            const val BASE_URL: String = "https://api.openai.com/v1"
        }
    }

    /**
     * Google's Gemini API in its own format (`generateContent`, version `v1beta`) at the fixed host
     * [HOST]. Stateless: every request carries the whole conversation, and each one is sent with
     * `store: false` so it is not kept in the project's request logs.
     *
     * @param apiKey the user's Gemini API key, sent only as the `x-goog-api-key` header (never in
     *   the URL). A blank key fails fast with [CloudError.InvalidKey] without any network call.
     * @param modelId a model id as [CloudClient.listModels] returns it (without the `models/`
     *   prefix of the API's resource names; a leading `models/` is tolerated).
     */
    class Gemini(
        apiKey: String,
        override val modelId: String,
    ) : ProviderConfig() {
        override val apiKey: String = apiKey.trim()

        override fun toString(): String = "ProviderConfig.Gemini(modelId=$modelId, apiKey=${redactedLabel()})"

        override fun equals(other: Any?): Boolean = other is Gemini && other.apiKey == apiKey && other.modelId == modelId

        override fun hashCode(): Int = 31 * apiKey.hashCode() + modelId.hashCode()

        companion object {
            /** The only host this config ever talks to. */
            const val HOST: String = "https://generativelanguage.googleapis.com"

            /** The API root every path is appended to. */
            const val BASE_URL: String = "$HOST/v1beta"
        }
    }

    /**
     * The user's own or a third-party server implementing OpenAI's Chat Completions API (Gemini's
     * OpenAI-compatible endpoint, OpenRouter, a self-hosted server, ...). Parsing is as tolerant
     * as possible and `/models` may be missing.
     *
     * @param baseUrl the API root that `/chat/completions` and `/models` are appended to. Must
     *   satisfy [BaseUrlPolicy] (checked by [CloudClient.create]).
     * @param apiKey sent as `Authorization: Bearer <key>`; blank = keyless server, no auth header.
     * @param modelId the model id the server expects, typed by the user or picked from
     *   [CloudClient.listModels].
     * @param allowCleartextLan accept `http://` for localhost and literal private-network IP
     *   addresses (see [BaseUrlPolicy]). OFF by default: HTTPS only.
     */
    class OpenAiCompatible(
        baseUrl: String,
        apiKey: String = "",
        override val modelId: String,
        val allowCleartextLan: Boolean = false,
    ) : ProviderConfig() {
        /** [baseUrl] without surrounding whitespace and trailing slashes. */
        val baseUrl: String = baseUrl.trim().trimEnd('/')

        override val apiKey: String = apiKey.trim()

        /** What [BaseUrlPolicy] says about [baseUrl] under [allowCleartextLan]. */
        val urlVerdict: BaseUrlVerdict get() = BaseUrlPolicy.evaluate(baseUrl, allowCleartextLan)

        /** True if this server would be contacted over unencrypted `http://` (warn the user). */
        val sendsCleartext: Boolean get() = urlVerdict == BaseUrlVerdict.Cleartext

        override fun toString(): String =
            "ProviderConfig.OpenAiCompatible(baseUrl=$baseUrl, modelId=$modelId, apiKey=${redactedLabel()}, " +
                "allowCleartextLan=$allowCleartextLan)"

        override fun equals(other: Any?): Boolean =
            other is OpenAiCompatible && other.baseUrl == baseUrl && other.apiKey == apiKey &&
                other.modelId == modelId && other.allowCleartextLan == allowCleartextLan

        override fun hashCode(): Int =
            31 * (31 * (31 * baseUrl.hashCode() + apiKey.hashCode()) + modelId.hashCode()) + allowCleartextLan.hashCode()
    }

    internal fun redactedLabel(): String = if (apiKey.isEmpty()) "<none>" else "<redacted>"
}

/**
 * Socket timeouts for every request.
 *
 * @param connectMillis time allowed to establish the TCP + TLS connection.
 * @param readMillis longest allowed silence between two reads. Streams keep it alive with data or
 *   pings; a model that reasons silently for longer than this fails with
 *   [NetworkProblem.Timeout].
 */
data class Timeouts(
    val connectMillis: Int = 15_000,
    val readMillis: Int = 180_000,
)
