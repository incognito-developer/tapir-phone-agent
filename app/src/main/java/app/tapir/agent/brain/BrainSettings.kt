package app.tapir.agent.brain

import android.content.Context
import app.tapir.agent.cloud.ProviderConfig
import app.tapir.agent.ui.settings.BrainProvider
import app.tapir.agent.ui.settings.LoginMethod
import app.tapir.agent.ui.settings.TokenAmounts
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * The user's model choices. No secret ever lives here: API keys are in [KeyVault]. Stored as
 * plain JSON in app-private preferences (excluded from backup and device transfer).
 *
 * @param provider the one provider Tapir uses; never switched by Tapir itself.
 * @param models the chosen model id per provider (the Local entry is unused: the on-device
 *   model is the active entry of `:llm`'s store).
 * @param reasoning the chosen reasoning option id per cloud provider (null: the model's default).
 * @param compatibleBaseUrl the OpenAI-compatible server address as saved (validated on save).
 * @param localReasoning on-device thinking on/off (used when the model's template can switch it).
 * @param taskBudgetTokens the token budget of one task (null = no limit); when reached the task
 *   pauses (Continue grants it again). Stored as a number; the old chip value ("taskBudget":
 *   "K500" / "M1" / "M3" / "NONE") is migrated on read.
 * @param prices the user's price-table entries (overrides of built-in Claude prices included).
 * @param limits the overall daily and monthly limits (all optional).
 */
internal data class BrainSettings(
    val provider: BrainProvider = BrainProvider.Claude,
    val models: Map<BrainProvider, String> = mapOf(BrainProvider.Claude to ProviderConfig.Claude.DEFAULT_MODEL),
    val reasoning: Map<BrainProvider, String> = emptyMap(),
    val compatibleBaseUrl: String = "",
    val loginMethod: LoginMethod = LoginMethod.LoginApp,
    val localReasoning: Boolean = true,
    val taskBudgetTokens: Long? = TokenAmounts.DEFAULT_TASK_BUDGET,
    val prices: List<PriceEntry> = emptyList(),
    val limits: SpendLimits = SpendLimits(),
) {
    fun model(p: BrainProvider = provider): String? = models[p]?.takeIf { it.isNotBlank() }
    fun reasoningFor(p: BrainProvider = provider): String? = reasoning[p]

    fun withModel(p: BrainProvider, id: String?): BrainSettings =
        copy(models = if (id.isNullOrBlank()) models - p else models + (p to id.trim()))

    fun withReasoning(p: BrainProvider, id: String?): BrainSettings =
        copy(reasoning = if (id.isNullOrBlank()) reasoning - p else reasoning + (p to id))

    fun encode(): String = buildJsonObject {
        put("version", VERSION)
        put("provider", provider.name)
        put("models", JsonObject(models.mapKeys { it.key.name }.mapValues { JsonPrimitive(it.value) }))
        put("reasoning", JsonObject(reasoning.mapKeys { it.key.name }.mapValues { JsonPrimitive(it.value) }))
        put("compatibleBaseUrl", compatibleBaseUrl)
        put("loginMethod", loginMethod.name)
        put("localReasoning", localReasoning)
        put("taskBudgetTokens", taskBudgetTokens?.let { JsonPrimitive(it) } ?: JsonNull)
        put("prices", Prices.encode(prices))
        put("limits", limits.encode())
    }.toString()

    companion object {
        private const val VERSION = 1

        /** Defaults for anything missing or unreadable (a broken file is not an error). */
        fun decode(text: String?): BrainSettings {
            if (text.isNullOrBlank()) return BrainSettings()
            val o = try {
                Json.parseToJsonElement(text).jsonObject
            } catch (e: IllegalArgumentException) {
                return BrainSettings()
            }
            val d = BrainSettings()
            fun str(key: String) = (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun map(key: String): Map<BrainProvider, String>? = (o[key] as? JsonObject)?.entries?.mapNotNull { (k, v) ->
                val p = BrainProvider.entries.firstOrNull { it.name == k } ?: return@mapNotNull null
                val s = (v as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                p to s
            }?.toMap()
            return BrainSettings(
                provider = BrainProvider.entries.firstOrNull { it.name == str("provider") } ?: d.provider,
                models = map("models") ?: d.models,
                reasoning = map("reasoning") ?: d.reasoning,
                compatibleBaseUrl = str("compatibleBaseUrl") ?: d.compatibleBaseUrl,
                loginMethod = LoginMethod.entries.firstOrNull { it.name == str("loginMethod") } ?: d.loginMethod,
                localReasoning = (o["localReasoning"] as? JsonPrimitive)?.booleanOrNull ?: d.localReasoning,
                taskBudgetTokens = if ("taskBudgetTokens" in o) TokenAmounts.decode(o["taskBudgetTokens"], d.taskBudgetTokens)
                else TokenAmounts.migrate(str("taskBudget"), d.taskBudgetTokens),
                prices = Prices.decode(o["prices"]),
                limits = SpendLimits.decode(o["limits"]),
            )
        }
    }
}

/** Where [BrainSettings] are kept. */
internal interface BrainSettingsStore {
    fun read(): BrainSettings
    fun write(settings: BrainSettings)
}

internal class MemoryBrainSettingsStore(private var value: BrainSettings = BrainSettings()) : BrainSettingsStore {
    override fun read() = value
    override fun write(settings: BrainSettings) {
        value = settings
    }
}

/** App-private SharedPreferences (excluded from backup in the manifest's rules). */
internal class PrefsBrainSettingsStore(context: Context) : BrainSettingsStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun read(): BrainSettings = BrainSettings.decode(prefs.getString(KEY, null))

    override fun write(settings: BrainSettings) {
        prefs.edit().putString(KEY, settings.encode()).apply()
    }

    private companion object {
        const val PREFS = "tapir_brain"
        const val KEY = "settings"
    }
}

/** The cloud providers that take an API key. */
internal enum class KeySlot { CLAUDE, OPENAI, GEMINI, COMPATIBLE }

internal fun BrainProvider.keySlot(): KeySlot? = when (this) {
    BrainProvider.Claude -> KeySlot.CLAUDE
    BrainProvider.OpenAi -> KeySlot.OPENAI
    BrainProvider.Gemini -> KeySlot.GEMINI
    BrainProvider.OpenAiCompatible -> KeySlot.COMPATIBLE
    BrainProvider.Local -> null
}
