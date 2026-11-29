package app.tapir.agent.settings

import app.tapir.agent.brain.BrainSettings
import app.tapir.agent.brain.PriceEntry
import app.tapir.agent.brain.Prices
import app.tapir.agent.brain.SpendLimits
import app.tapir.agent.brain.UsageLedger
import app.tapir.agent.ui.settings.BrainProvider
import app.tapir.agent.ui.settings.Decimals
import app.tapir.agent.ui.settings.LimitValues
import app.tapir.agent.ui.settings.LimitsUiState
import app.tapir.agent.ui.settings.PriceRowUi
import app.tapir.agent.ui.settings.UsageUi
import java.time.LocalDate

/** The "Limits and prices" screen's state from the settings and the ledger, and back. Pure. */
internal object LimitsMapping {
    /** Price fields accept up to this many decimals (e.g. $0.075 per million tokens). */
    const val PRICE_DECIMALS = 6

    fun state(s: BrainSettings, ledger: UsageLedger, today: LocalDate, modelIds: List<String>): LimitsUiState {
        val l = s.limits
        val cycle = UsageLedger.cycle(today, l.cycleStartDay)
        val model = s.model()
        val unpriced = model?.takeIf {
            l.anyMoney && s.provider != BrainProvider.Local && !Prices.hasPrice(s.provider, it, s.prices)
        }
        return LimitsUiState(
            taskBudget = s.taskBudgetTokens,
            limits = LimitValues(l.dailyTokens, l.dailyCents, l.cycleTokens, l.cycleCents, l.cycleStartDay),
            today = ledger.day(today).let { UsageUi(it.tokens, it.usd, it.unpricedTokens) },
            cycle = ledger.sum(cycle.start, cycle.end).let { UsageUi(it.tokens, it.usd, it.unpricedTokens) },
            cycleStart = cycle.start,
            cycleEnd = cycle.end,
            unpricedModel = unpriced,
            prices = Prices.rows(s.prices).map { r ->
                PriceRowUi(
                    modelId = r.entry.modelId,
                    input = Decimals.plain(r.entry.input),
                    output = Decimals.plain(r.entry.output),
                    cacheRead = r.entry.cacheRead?.let(Decimals::plain).orEmpty(),
                    cacheWrite = r.entry.cacheWrite?.let(Decimals::plain).orEmpty(),
                    builtIn = r.builtIn,
                    overridden = r.overridden,
                )
            },
            modelIds = modelIds.distinct(),
        )
    }

    fun limits(v: LimitValues) = SpendLimits(v.dailyTokens, v.dailyCents, v.cycleTokens, v.cycleCents, v.cycleStartDay.coerceIn(1, 31))

    /**
     * A price entry from the editor's text, or null when the model id is empty, the input or
     * output price is missing or bad, or a price is above [Prices.MAX_PRICE]. Empty cache prices
     * stay empty (charged at the input price).
     */
    fun entry(modelId: String, input: String, output: String, cacheRead: String, cacheWrite: String): PriceEntry? {
        val id = modelId.trim().takeIf { it.isNotEmpty() && it.length <= 200 && it.none(Char::isWhitespace) } ?: return null
        fun price(t: String) = Decimals.parse(t, PRICE_DECIMALS)?.toDouble()?.takeIf { it <= Prices.MAX_PRICE }
        fun optional(t: String): Result<Double?> = if (t.isBlank()) Result.success(null) else price(t)?.let { Result.success(it) } ?: Result.failure(IllegalArgumentException())
        val read = optional(cacheRead).getOrElse { return null }
        val write = optional(cacheWrite).getOrElse { return null }
        return PriceEntry(id, price(input) ?: return null, price(output) ?: return null, read, write)
    }
}
