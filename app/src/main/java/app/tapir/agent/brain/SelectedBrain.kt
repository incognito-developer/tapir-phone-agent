package app.tapir.agent.brain

import app.tapir.agent.cloud.CloudClient
import app.tapir.agent.cloud.CloudResult
import app.tapir.agent.cloud.ModelInfo
import app.tapir.agent.cloud.ProviderConfig
import app.tapir.agent.cloud.Usage
import app.tapir.agent.pilot.Brain
import app.tapir.agent.pilot.BrainFailure
import app.tapir.agent.pilot.BrainProfile
import app.tapir.agent.pilot.BrainRequest
import app.tapir.agent.pilot.BrainResult
import app.tapir.agent.pilot.CoordinateConvention
import app.tapir.agent.pilot.TextProtocolBrain
import app.tapir.agent.ui.settings.BrainProvider

/**
 * The one brain the user chose, as `:pilot` sees it. Exactly one provider at a time: nothing
 * falls back to or mixes with another. The choice is re-read from the settings only when `:pilot`
 * reads [profile] while no task is running or waiting (the start of a run, also a continued
 * one), so a run never switches models half-way.
 */
internal class SelectedBrain(
    private val settings: () -> BrainSettings,
    private val keys: KeyVault,
    private val catalog: ModelInfoCache,
    /** The client for a config; the model's listed description (if any) is passed on to it. */
    private val clientFor: (ProviderConfig, ModelInfo?) -> CloudResult<CloudClient> = { c, listed -> CloudClient.create(c, listed = listed) },
    private val localGenerator: () -> app.tapir.agent.pilot.TextGenerator,
    private val taskRunning: () -> Boolean,
    private val onThought: (String) -> Unit = {},
    /** Every API call's token usage (step and summary calls; never the on-device model). */
    private val onUsage: (provider: BrainProvider, modelId: String, usage: Usage) -> Unit = { _, _, _ -> },
) : Brain {
    private var current: Built? = null
    private var stale = true

    /** What was built, and for which settings. */
    private class Built(val brain: Brain, val info: ModelInfo?, val provider: BrainProvider, val modelId: String? = null)

    /** The settings or a key changed: the next run (not the current one) uses them. */
    fun invalidate() {
        stale = true
    }

    override val profile: BrainProfile
        get() = built().brain.profile

    /** The screenshot limits of the model the current (or next) run uses; null: any size. */
    fun imageLimits(): ImageSizing.Limits? = CloudMapping.sizeLimits(built().info?.imageLimits)

    /**
     * The provider and model id of the last run, without re-reading the settings (for task
     * records); null before any run. The model id is null for the on-device model.
     */
    fun lastUsed(): Pair<BrainProvider, String?>? = current?.let { it.provider to it.modelId }

    /** The provider of the current (or next) run. */
    fun provider(): BrainProvider = built().provider

    override suspend fun call(request: BrainRequest): BrainResult {
        val r = built().brain.call(request)
        if (r is BrainResult.Reply && r.thought.isNotBlank()) onThought(r.thought.trim())
        return r
    }

    private fun built(): Built {
        val c = current
        if (c != null && (!stale || taskRunning())) return c
        stale = false
        return build(settings()).also { current = it }
    }

    private fun build(s: BrainSettings): Built {
        val p = s.provider
        if (p == BrainProvider.Local) {
            return Built(TextProtocolBrain(localGenerator(), thinking = s.localReasoning), null, p)
        }
        val model = s.model(p) ?: return notConfigured(p, "no model chosen")
        val key = p.keySlot()?.let { keys.load(it) }
        val config = when (p) {
            BrainProvider.Claude -> ProviderConfig.Claude(key ?: return notConfigured(p, "no key"), model, refusalFallback = false)
            BrainProvider.OpenAi -> ProviderConfig.OpenAi(key ?: return notConfigured(p, "no key"), model)
            BrainProvider.Gemini -> ProviderConfig.Gemini(key ?: return notConfigured(p, "no key"), model)
            BrainProvider.OpenAiCompatible -> {
                if (s.compatibleBaseUrl.isBlank()) return notConfigured(p, "no address")
                ProviderConfig.OpenAiCompatible(s.compatibleBaseUrl, key.orEmpty(), model, allowCleartextLan = true)
            }
            BrainProvider.Local -> error("handled above")
        }
        // One source for the reasoning options: the listing the user chose from, if there was one,
        // is what both the request mapping and the client's own check go by.
        val listed = catalog.get(p, model)
        val client = when (val r = clientFor(config, listed)) {
            is CloudResult.Ok -> r.value
            is CloudResult.Err -> return notConfigured(p, "client: ${r.error.javaClass.simpleName}")
        }
        val info = listed ?: client.describe(model)
        val reasoning = s.reasoningFor(p)?.takeIf { id -> info.reasoningOptions.any { it.id == id } } ?: info.defaultReasoningId
        return Built(
            CloudBrain(
                client = client,
                info = info,
                reasoning = reasoning,
                raiseOutputForReasoning = p != BrainProvider.OpenAiCompatible,
                onUsage = { id, u -> onUsage(p, id, u) },
            ),
            info,
            p,
            model,
        )
    }

    private fun notConfigured(p: BrainProvider, why: String) = Built(FailingBrain(BrainFailure.NOT_CONFIGURED, why), null, p)

    override fun toString() = "SelectedBrain(${current?.brain})"
}

/** A brain that cannot work (nothing set up yet): every call fails with [failure]. */
internal class FailingBrain(private val failure: BrainFailure, private val detail: String) : Brain {
    override val profile = BrainProfile(CoordinateConvention.PIXELS)
    override suspend fun call(request: BrainRequest): BrainResult = BrainResult.Failed(failure, detail)
}

/** Model descriptions from the last model list, per provider (memory only). */
internal class ModelInfoCache {
    private val byProvider = HashMap<BrainProvider, List<ModelInfo>>()

    fun put(p: BrainProvider, models: List<ModelInfo>) {
        byProvider[p] = models
    }

    fun get(p: BrainProvider, id: String): ModelInfo? = byProvider[p]?.firstOrNull { it.id == id }
    fun all(p: BrainProvider): List<ModelInfo> = byProvider[p].orEmpty()
}

/**
 * The estimated cost of the current task, call by call, from the price table (prices depend on
 * each request's size for some models, so the total is the sum of per-call estimates). An
 * estimate: the provider's bill is what counts.
 */
internal class CostMeter {
    private var usd = 0.0
    private var known = true
    private var any = false

    /** One call's estimated cost; null: the model has no price, so the total is unknown. */
    @Synchronized
    fun add(callUsd: Double?) {
        any = true
        if (callUsd == null) known = false else usd += callUsd
    }

    @Synchronized
    fun reset() {
        usd = 0.0
        known = true
        any = false
    }

    /** Null when nothing was priced or a call had no known price. */
    @Synchronized
    fun totalUsd(): Double? = if (any && known) usd else null
}
