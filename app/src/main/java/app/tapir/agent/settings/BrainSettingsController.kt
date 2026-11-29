package app.tapir.agent.settings

import app.tapir.agent.R
import app.tapir.agent.brain.BrainSettings
import app.tapir.agent.brain.BrainSettingsStore
import app.tapir.agent.brain.PriceEntry
import app.tapir.agent.brain.Prices
import app.tapir.agent.brain.SpendLimits
import app.tapir.agent.brain.KeyVault
import app.tapir.agent.ui.settings.TokenAmounts
import app.tapir.agent.brain.ModelInfoCache
import app.tapir.agent.brain.keySlot
import app.tapir.agent.cloud.BaseUrlPolicy
import app.tapir.agent.cloud.BaseUrlProblem
import app.tapir.agent.cloud.BaseUrlVerdict
import app.tapir.agent.cloud.CloudClient
import app.tapir.agent.cloud.CloudError
import app.tapir.agent.cloud.CloudResult
import app.tapir.agent.cloud.ConnectionStatus
import app.tapir.agent.cloud.ModelInfo
import app.tapir.agent.cloud.ProviderConfig
import app.tapir.agent.ui.settings.BrainAccess
import app.tapir.agent.ui.settings.BrainCheck
import app.tapir.agent.ui.settings.BrainCheckState
import app.tapir.agent.ui.settings.BrainOption
import app.tapir.agent.ui.settings.BrainProvider
import app.tapir.agent.ui.settings.BrainSetupState
import app.tapir.agent.ui.settings.LoginMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** The string for a base-URL verdict (null: nothing to say). Only for the OpenAI-compatible server. Pure. */
internal fun addressNoteRes(verdict: BaseUrlVerdict): Int? = when (verdict) {
    BaseUrlVerdict.Secure -> null
    BaseUrlVerdict.Cleartext -> R.string.brain_address_cleartext
    is BaseUrlVerdict.Rejected -> when (verdict.problem) {
        BaseUrlProblem.EMPTY -> R.string.url_empty
        BaseUrlProblem.INVALID_CHARACTERS -> R.string.url_characters
        BaseUrlProblem.MALFORMED -> R.string.url_malformed
        BaseUrlProblem.MISSING_SCHEME -> R.string.url_scheme
        BaseUrlProblem.USER_INFO -> R.string.url_user_info
        BaseUrlProblem.QUERY_OR_FRAGMENT -> R.string.url_query
        BaseUrlProblem.NO_HOST -> R.string.url_no_host
        BaseUrlProblem.INVALID_HOST -> R.string.url_host
        BaseUrlProblem.INVALID_PORT -> R.string.url_port
        BaseUrlProblem.HTTPS_ONLY -> R.string.url_https_only
        BaseUrlProblem.CLEARTEXT_NOT_PRIVATE -> R.string.url_cleartext_private
    }
}

/** Why the key (or server) could not be verified, from a model-list failure. Never the server's own text. Pure. */
internal fun accessProblemRes(error: CloudError): Int = when (error) {
    is CloudError.InvalidKey -> R.string.brain_access_key_rejected
    is CloudError.PermissionDenied -> R.string.brain_access_no_permission
    is CloudError.Network -> R.string.brain_access_unreachable
    is CloudError.RateLimited, is CloudError.QuotaExceeded -> R.string.brain_access_limited
    is CloudError.ServerError, is CloudError.MalformedResponse -> R.string.brain_access_server_error
    else -> R.string.brain_access_failed
}

/** Words in OpenAI model ids that mark models Tapir cannot chat with. */
private val NOT_CHAT = listOf(
    "embedding", "whisper", "tts", "dall-e", "moderation", "transcribe", "realtime", "audio", "image", "sora", "babbage", "davinci",
)

/** OpenAI's own list without the clearly non-chat models, sorted by id. Not for the compatible server. Pure. */
internal fun chatModelsOnly(models: List<ModelInfo>): List<ModelInfo> =
    models.filter { m -> NOT_CHAT.none { m.id.contains(it, ignoreCase = true) } }.sortedBy { it.id }

/** The OpenAI-compatible server's address rules: clear text allowed only to the phone itself and private addresses. */
internal fun compatibleVerdict(url: String): BaseUrlVerdict = BaseUrlPolicy.evaluate(url, allowCleartextLan = true)

/** "Check connection" outcome → the string to show (null: it works). Pure. */
internal fun checkMessageRes(status: ConnectionStatus): Int? = when (status) {
    ConnectionStatus.Works -> null
    is ConnectionStatus.KeyRejected -> R.string.brain_check_key_rejected
    is ConnectionStatus.HostUnreachable -> R.string.brain_check_unreachable
    is ConnectionStatus.ModelUnknown -> R.string.brain_check_model_unknown
    is ConnectionStatus.Failed -> when (status.error) {
        is CloudError.InvalidKey, is CloudError.PermissionDenied -> R.string.brain_check_key_rejected
        is CloudError.ModelNotFound -> R.string.brain_check_model_unknown
        is CloudError.QuotaExceeded -> R.string.brain_check_quota
        is CloudError.RateLimited -> R.string.brain_check_rate
        is CloudError.Network -> R.string.brain_check_unreachable
        else -> R.string.brain_check_failed
    }
}

/**
 * The model settings behind [app.tapir.agent.ui.settings.BrainSetup]: which provider, the key
 * (written to the [KeyVault] and never read back to the screen: only "saved" and its last four
 * characters), the model (from the provider's list once a key is saved; a typed id where there
 * is no list), the reasoning level the model offers, the compatible server's address (validated
 * as typed) and the connection check. Every change reaches the brain through [onChanged]; it
 * applies from the next run. Main thread only.
 */
internal class BrainSettingsController(
    /** A string resource's text (the app's getString; tests pass their own). */
    private val text: (Int) -> String,
    private val scope: CoroutineScope,
    private val store: BrainSettingsStore,
    private val keys: KeyVault,
    private val catalog: ModelInfoCache,
    private val onChanged: () -> Unit,
    private val clientFor: (ProviderConfig) -> CloudResult<CloudClient> = { CloudClient.create(it) },
    /**
     * False until the user accepted the first-run notice: no request reaches an AI service before
     * that (the key is then not verified; [reloadModels] once it is accepted).
     */
    private val mayContact: () -> Boolean = { true },
) {
    private var settings: BrainSettings = store.read()
    private val _settings = MutableStateFlow(settings)

    /** The saved settings (provider, models, login method, local reasoning). */
    val current: StateFlow<BrainSettings> = _settings.asStateFlow()

    private var draftUrl: String? = null
    private var loading = false

    /** Whether the key (compatible server: the server) answered; for the settings screen only, never for tasks. */
    private var access = BrainAccess.NeedsKey
    private var accessProblem: Int? = null

    /** False when the compatible server answered but has no model list. */
    private var listing = true
    private var check = BrainCheck()
    private var loadJob: Job? = null
    private var checkJob: Job? = null

    private val _state = MutableStateFlow(compute())
    val state: StateFlow<BrainSetupState> = _state.asStateFlow()

    init {
        refreshModels()
    }

    fun selectProvider(p: BrainProvider) {
        if (p == settings.provider) return
        save(settings.copy(provider = p))
        check = BrainCheck()
        draftUrl = null
        refreshModels()
    }

    fun saveKey(key: String) {
        val slot = settings.provider.keySlot() ?: return
        if (key.isBlank()) return
        keys.save(slot, key)
        onChanged()
        check = BrainCheck()
        publish()
        refreshModels()
    }

    fun forgetKey() {
        val slot = settings.provider.keySlot() ?: return
        keys.forget(slot)
        onChanged()
        check = BrainCheck()
        // Claude / OpenAI / Gemini: back to NeedsKey (model and reasoning lock); the compatible server is asked again without a key.
        refreshModels()
    }

    /** "Try again" after a failed verification. */
    fun reloadModels() = refreshModels()

    /** The settings screen opened: verify again unless that is under way or already done with a list. */
    fun onScreenOpened() {
        val done = access == BrainAccess.Verified && (!listing || catalog.all(settings.provider).isNotEmpty())
        if (access != BrainAccess.Verifying && !done) refreshModels()
    }

    /** As the user types: only the note changes. */
    fun baseUrlChanged(url: String) {
        draftUrl = url
        publish()
    }

    fun saveBaseUrl(url: String) {
        draftUrl = url
        if (compatibleVerdict(url) is BaseUrlVerdict.Rejected) {
            publish()
            return
        }
        draftUrl = null
        save(settings.copy(compatibleBaseUrl = url.trim().trimEnd('/')))
        check = BrainCheck()
        refreshModels()
    }

    fun chooseModel(id: String) {
        if (access != BrainAccess.Verified) return // locked until the key (or server) is verified
        val p = settings.provider
        save(settings.withModel(p, id).withReasoning(p, null))
        check = BrainCheck()
        publish()
    }

    fun chooseReasoning(id: String) {
        save(settings.withReasoning(settings.provider, id))
    }

    fun setLoginMethod(m: LoginMethod) = save(settings.copy(loginMethod = m))

    fun setLocalReasoning(on: Boolean) = save(settings.copy(localReasoning = on))

    /** Applies at the next step check, also to a running or paused task. */
    fun setTaskBudget(tokens: Long?) = save(settings.copy(taskBudgetTokens = tokens?.takeIf { it in 1..TokenAmounts.MAX }))

    /** The overall limits; the cycle start day is kept within 1–31. */
    fun setLimits(limits: SpendLimits) = save(settings.copy(limits = limits.copy(cycleStartDay = limits.cycleStartDay.coerceIn(1, 31))))

    /** Adds or replaces the price entry for its model id (an override, for a built-in id). */
    fun putPrice(entry: PriceEntry) {
        val id = entry.modelId.trim()
        if (id.isEmpty()) return
        save(settings.copy(prices = Prices.put(settings.prices, entry.copy(modelId = id))))
    }

    /** Deletes the user's entry; for a built-in that restores the default. */
    fun removePrice(modelId: String) = save(settings.copy(prices = Prices.remove(settings.prices, modelId)))

    fun check() {
        val p = settings.provider
        if (p == BrainProvider.Local) return
        val problem = when {
            p != BrainProvider.OpenAiCompatible && p.keySlot()?.let(keys::saved) != true -> R.string.brain_check_no_key
            keyUnreadable(p) -> R.string.brain_key_unreadable
            p == BrainProvider.OpenAiCompatible && settings.compatibleBaseUrl.isBlank() -> R.string.brain_check_no_address
            settings.model(p) == null -> R.string.brain_check_no_model
            else -> null
        }
        if (problem != null) {
            check = BrainCheck(BrainCheckState.Failed, text(problem))
            publish()
            return
        }
        if (!mayContact()) return
        val client = client(withKey = true) ?: run {
            check = BrainCheck(BrainCheckState.Failed, text(R.string.brain_check_failed))
            publish()
            return
        }
        check = BrainCheck(BrainCheckState.Checking)
        publish()
        checkJob?.cancel()
        checkJob = scope.launch {
            val status = client.testConnection()
            check = checkMessageRes(status)?.let { BrainCheck(BrainCheckState.Failed, text(it)) } ?: BrainCheck(BrainCheckState.Ok)
            publish()
        }
    }

    /**
     * Verifies the key (compatible server: that the server answers) by fetching the model list:
     * NeedsKey / NeedsAddress → Verifying → Verified or Failed (with a reason, never server text).
     */
    private fun refreshModels() {
        loadJob?.cancel()
        loading = false
        accessProblem = null
        listing = true
        val p = settings.provider
        access = when (p) {
            BrainProvider.Local -> BrainAccess.Verified // nothing to verify: no key, no server
            BrainProvider.OpenAiCompatible -> if (settings.compatibleBaseUrl.isBlank()) BrainAccess.NeedsAddress else BrainAccess.Verifying
            else -> if (p.keySlot()?.let(keys::saved) == true) BrainAccess.Verifying else BrainAccess.NeedsKey
        }
        if (access != BrainAccess.Verifying) {
            publish()
            return
        }
        if (keyUnreadable(p)) {
            // Not the server's verdict: the vault lost the key. No request is made.
            access = BrainAccess.Failed
            accessProblem = R.string.brain_key_unreadable
            publish()
            return
        }
        if (!mayContact()) {
            // Not verified yet; nothing is sent before the first-run notice is accepted.
            publish()
            return
        }
        val client = client(withKey = true)
        if (client == null) {
            access = BrainAccess.Failed
            accessProblem = R.string.brain_access_failed
            publish()
            return
        }
        loading = true
        publish()
        loadJob = scope.launch {
            val r = client.listModels()
            loading = false
            if (settings.provider != p) return@launch
            when (r) {
                is CloudResult.Ok -> {
                    access = BrainAccess.Verified
                    listing = r.value.listingAvailable
                    if (r.value.listingAvailable) {
                        val models = if (p == BrainProvider.OpenAi) chatModelsOnly(r.value.models) else r.value.models
                        catalog.put(p, models)
                        if (settings.model(p) == null) {
                            r.value.preselectedId?.takeIf { id -> models.any { it.id == id } }?.let { save(settings.withModel(p, it)) }
                        }
                    } else {
                        catalog.put(p, emptyList()) // the server has no list: the model name is typed
                    }
                }
                is CloudResult.Err -> {
                    access = BrainAccess.Failed
                    accessProblem = accessProblemRes(r.error)
                }
            }
            publish()
        }
    }

    /**
     * A key is marked saved but the vault cannot give it back (e.g. the Keystore key was lost).
     * Sending it would only earn a misleading "not accepted", so callers say so instead.
     */
    private fun keyUnreadable(p: BrainProvider): Boolean {
        val slot = p.keySlot() ?: return false
        return keys.saved(slot) && keys.load(slot).isNullOrBlank()
    }

    /** A client for the selected provider; [withKey] false is enough for describing a model (no request is made). */
    private fun client(withKey: Boolean): CloudClient? {
        val p = settings.provider
        val key = if (withKey) p.keySlot()?.let(keys::load).orEmpty() else ""
        val model = settings.model(p) ?: DESCRIBE_PLACEHOLDER
        val config = when (p) {
            BrainProvider.Claude -> ProviderConfig.Claude(key, model)
            BrainProvider.OpenAi -> ProviderConfig.OpenAi(key, model)
            BrainProvider.Gemini -> ProviderConfig.Gemini(key, model)
            BrainProvider.OpenAiCompatible -> ProviderConfig.OpenAiCompatible(
                settings.compatibleBaseUrl.ifBlank { return null }, key, model, allowCleartextLan = true,
            )
            BrainProvider.Local -> return null
        }
        return (clientFor(config) as? CloudResult.Ok)?.value
    }

    private fun info(p: BrainProvider, model: String?): ModelInfo? {
        model ?: return null
        catalog.get(p, model)?.let { return it }
        if (p == BrainProvider.OpenAiCompatible && settings.compatibleBaseUrl.isBlank()) return null
        return client(withKey = false)?.describe(model)
    }

    private fun save(s: BrainSettings) {
        settings = s
        store.write(s)
        _settings.value = s
        onChanged()
        publish()
    }

    private fun publish() {
        _state.value = compute()
    }

    private fun compute(): BrainSetupState {
        val p = settings.provider
        val slot = p.keySlot()
        val model = settings.model(p)
        val info = if (p == BrainProvider.Local) null else info(p, model)
        val note = if (p == BrainProvider.OpenAiCompatible) {
            val url = draftUrl ?: settings.compatibleBaseUrl
            if (url.isBlank() && draftUrl == null) null else addressNoteRes(compatibleVerdict(url))?.let(text)
        } else {
            null
        }
        return BrainSetupState(
            provider = p,
            keySaved = slot?.let(keys::saved) == true,
            keyTail = slot?.let(keys::tail),
            baseUrl = settings.compatibleBaseUrl,
            addressNote = note,
            model = model,
            models = catalog.all(p).map { BrainOption(it.id, it.displayName) },
            modelsLoading = loading,
            reasoning = settings.reasoningFor(p)?.takeIf { id -> info?.reasoningOptions?.any { it.id == id } == true } ?: info?.defaultReasoningId,
            reasoningOptions = info?.reasoningOptions.orEmpty().map { BrainOption(it.id, it.label) },
            check = check,
            access = access,
            accessProblem = accessProblem?.let(text),
            modelListOffered = listing,
        )
    }

    private companion object {
        /** Model id used only to build a client before a model is chosen. */
        const val DESCRIBE_PLACEHOLDER = "model"
    }
}
