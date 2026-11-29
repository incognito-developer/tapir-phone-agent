package app.tapir.agent.brain

import app.tapir.agent.cloud.ClaudePricing
import app.tapir.agent.cloud.Usage
import app.tapir.agent.pilot.SpendLimit
import app.tapir.agent.ui.settings.BrainProvider
import app.tapir.agent.ui.settings.Decimals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.LocalDate
import java.time.format.DateTimeParseException

// Overall spending limits, computed on the phone: the APIs return token counts, not prices or
// billed amounts, so every cost here is an estimate from the price table below. All pure
// (unit-tested) except UsageLedgerFile.

/**
 * One price-table entry in USD per million tokens. Empty cache prices take [Prices.cost]'s
 * defaults. An entry whose [modelId] is a built-in Claude id overrides that built-in.
 */
internal data class PriceEntry(
    val modelId: String,
    val input: Double,
    val output: Double,
    val cacheRead: Double? = null,
    val cacheWrite: Double? = null,
)

/** A row of the price table as shown: a built-in (maybe overridden) or the user's own entry. */
internal data class PriceRow(val entry: PriceEntry, val builtIn: Boolean, val overridden: Boolean)

internal object Prices {
    /** The largest price accepted, USD per million tokens. */
    const val MAX_PRICE = 100_000.0

    /**
     * The cost of one call: uncached input × input + output × output + cache read × cache-read
     * price + cache write × cache-write price. One rule for every provider: an empty cache price
     * is charged at the entry's input price (built-in Claude entries come pre-filled with their
     * real cache prices as visible, editable values).
     */
    fun cost(e: PriceEntry, u: Usage): Double {
        val read = e.cacheRead ?: e.input
        val write = e.cacheWrite ?: e.input
        return (u.inputTokens * e.input + u.outputTokens * e.output + u.cacheReadTokens * read + u.cacheWriteTokens * write) / 1_000_000.0
    }

    /**
     * The estimated cost of one call, or null (no price: unknown). The user's entry for the exact
     * id wins; with Claude, an override of a built-in also covers its dated snapshots, then the
     * built-in table itself ([ClaudePricing], which also knows Haiku 5.5's two rate cards).
     * No built-in prices for any other provider.
     */
    fun estimate(provider: BrainProvider, modelId: String, u: Usage, entries: List<PriceEntry>): Double? {
        if (provider == BrainProvider.Local) return null
        entries.firstOrNull { it.modelId == modelId }?.let { return cost(it, u) }
        if (provider != BrainProvider.Claude) return null
        val base = ClaudePricing.listPriceFor(modelId) ?: return null
        entries.firstOrNull { it.modelId == base.modelId }?.let { return cost(it, u) }
        return ClaudePricing.estimate(modelId, u)?.usd
    }

    fun hasPrice(provider: BrainProvider, modelId: String, entries: List<PriceEntry>): Boolean =
        entries.any { it.modelId == modelId } || (provider == BrainProvider.Claude && ClaudePricing.listPriceFor(modelId) != null)

    /** Built-ins first (the user's override in their place), then the user's own entries. */
    fun rows(entries: List<PriceEntry>): List<PriceRow> {
        val builtIns = ClaudePricing.LIST_PRICES.map { b ->
            val o = entries.firstOrNull { it.modelId == b.modelId }
            PriceRow(o ?: PriceEntry(b.modelId, b.input, b.output, b.cacheRead, b.cacheWrite), builtIn = true, overridden = o != null)
        }
        val ids = ClaudePricing.LIST_PRICES.map { it.modelId }.toSet()
        return builtIns + entries.filter { it.modelId !in ids }.map { PriceRow(it, builtIn = false, overridden = false) }
    }

    /** Adds or replaces the entry for its model id. */
    fun put(entries: List<PriceEntry>, e: PriceEntry): List<PriceEntry> = entries.filter { it.modelId != e.modelId } + e

    /** Deletes the user's entry (for a built-in: restores the default). */
    fun remove(entries: List<PriceEntry>, modelId: String): List<PriceEntry> = entries.filter { it.modelId != modelId }

    fun encode(entries: List<PriceEntry>): JsonArray = buildJsonArray {
        entries.forEach { e ->
            add(
                buildJsonObject {
                    put("modelId", e.modelId)
                    put("input", e.input)
                    put("output", e.output)
                    e.cacheRead?.let { put("cacheRead", it) }
                    e.cacheWrite?.let { put("cacheWrite", it) }
                },
            )
        }
    }

    /** Unreadable entries are skipped. */
    fun decode(e: JsonElement?): List<PriceEntry> = (e as? JsonArray)?.mapNotNull { item ->
        val o = item as? JsonObject ?: return@mapNotNull null
        fun num(k: String) = (o[k] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it >= 0 && it <= MAX_PRICE }
        val id = (o["modelId"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        PriceEntry(id, num("input") ?: return@mapNotNull null, num("output") ?: return@mapNotNull null, num("cacheRead"), num("cacheWrite"))
    }?.distinctBy { it.modelId }.orEmpty()
}

/**
 * The user's overall limits; null = none. Money in US cents. The monthly cycle starts on
 * [cycleStartDay] (1–31; in a shorter month on its last day).
 */
internal data class SpendLimits(
    val dailyTokens: Long? = null,
    val dailyCents: Long? = null,
    val cycleTokens: Long? = null,
    val cycleCents: Long? = null,
    val cycleStartDay: Int = 1,
) {
    val anyMoney: Boolean get() = dailyCents != null || cycleCents != null

    fun encode(): JsonObject = buildJsonObject {
        fun opt(k: String, v: Long?) = put(k, v?.let { JsonPrimitive(it) } ?: JsonNull)
        opt("dailyTokens", dailyTokens)
        opt("dailyCents", dailyCents)
        opt("cycleTokens", cycleTokens)
        opt("cycleCents", cycleCents)
        put("cycleStartDay", cycleStartDay)
    }

    companion object {
        fun decode(e: JsonElement?): SpendLimits {
            val o = e as? JsonObject ?: return SpendLimits()
            fun long(k: String, max: Long) = (o[k] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it in 1..max }
            return SpendLimits(
                dailyTokens = long("dailyTokens", TOKEN_MAX),
                dailyCents = long("dailyCents", Decimals.MAX_CENTS),
                cycleTokens = long("cycleTokens", TOKEN_MAX),
                cycleCents = long("cycleCents", Decimals.MAX_CENTS),
                cycleStartDay = (o["cycleStartDay"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull?.takeIf { it in 1..31 } ?: 1,
            )
        }

        private const val TOKEN_MAX = app.tapir.agent.ui.settings.TokenAmounts.MAX
    }
}

/** One day's API usage (the on-device model is never counted). */
internal data class DayUsage(
    val tokens: Long = 0,
    /** Estimated USD of the calls that had a price. */
    val usd: Double = 0.0,
    /** Tokens of calls without a price (not in [usd]). */
    val unpricedTokens: Long = 0,
) {
    operator fun plus(o: DayUsage) = DayUsage(tokens + o.tokens, usd + o.usd, unpricedTokens + o.unpricedTokens)
}

/** The current monthly cycle, both ends included. */
internal data class Cycle(val start: LocalDate, val end: LocalDate)

/** Per-day usage by device-local calendar date, the last [KEEP_DAYS] days kept. Pure. */
internal data class UsageLedger(val days: Map<LocalDate, DayUsage> = emptyMap()) {

    fun add(date: LocalDate, tokens: Long, usd: Double?): UsageLedger {
        val d = days[date] ?: DayUsage()
        val next = if (usd == null) d.copy(tokens = d.tokens + tokens, unpricedTokens = d.unpricedTokens + tokens)
        else d.copy(tokens = d.tokens + tokens, usd = d.usd + usd)
        val oldest = date.minusDays(KEEP_DAYS - 1)
        return UsageLedger((days + (date to next)).filterKeys { !it.isBefore(oldest) })
    }

    fun day(date: LocalDate): DayUsage = days[date] ?: DayUsage()

    fun sum(from: LocalDate, to: LocalDate): DayUsage =
        days.filterKeys { !it.isBefore(from) && !it.isAfter(to) }.values.fold(DayUsage()) { a, b -> a + b }

    fun encode(): String = buildJsonObject {
        put("version", 1)
        put(
            "days",
            buildJsonObject {
                days.toSortedMap().forEach { (date, u) ->
                    put(date.toString(), buildJsonObject {
                        put("tokens", u.tokens)
                        put("usd", u.usd)
                        put("unpricedTokens", u.unpricedTokens)
                    })
                }
            },
        )
    }.toString()

    companion object {
        const val KEEP_DAYS = 400L

        /** Anything unreadable is dropped (a broken file starts an empty ledger). */
        fun decode(text: String?): UsageLedger {
            if (text.isNullOrBlank()) return UsageLedger()
            val o = try {
                Json.parseToJsonElement(text).jsonObject
            } catch (e: IllegalArgumentException) {
                return UsageLedger()
            }
            val days = (o["days"] as? JsonObject)?.entries?.mapNotNull { (k, v) ->
                val date = try { LocalDate.parse(k) } catch (e: DateTimeParseException) { return@mapNotNull null }
                val d = v as? JsonObject ?: return@mapNotNull null
                fun long(key: String) = (d[key] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 } ?: 0L
                val usd = (d["usd"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it >= 0 && it.isFinite() } ?: 0.0
                date to DayUsage(long("tokens"), usd, long("unpricedTokens"))
            }?.toMap().orEmpty()
            return UsageLedger(days)
        }

        /**
         * The cycle [today] falls in: from the most recent [startDay] (clamped to the month's
         * last day) to the day before the next one.
         */
        fun cycle(today: LocalDate, startDay: Int): Cycle {
            val day = startDay.coerceIn(1, 31)
            fun startIn(month: LocalDate) = month.withDayOfMonth(day.coerceAtMost(month.lengthOfMonth()))
            val thisMonth = startIn(today.withDayOfMonth(1))
            val start = if (!thisMonth.isAfter(today)) thisMonth else startIn(today.withDayOfMonth(1).minusMonths(1))
            val next = startIn(start.withDayOfMonth(1).plusMonths(1))
            return Cycle(start, next.minusDays(1))
        }
    }
}

/** Which limit, if any, stops work now. Today first, then the cycle; tokens before money. Pure. */
internal object SpendCheck {
    fun blocked(ledger: UsageLedger, limits: SpendLimits, today: LocalDate): SpendLimit? {
        val day = ledger.day(today)
        val c = UsageLedger.cycle(today, limits.cycleStartDay)
        val cycle = ledger.sum(c.start, c.end)
        return when {
            limits.dailyTokens != null && day.tokens >= limits.dailyTokens -> SpendLimit.TODAY_TOKENS
            limits.dailyCents != null && day.usd * 100 >= limits.dailyCents -> SpendLimit.TODAY_MONEY
            limits.cycleTokens != null && cycle.tokens >= limits.cycleTokens -> SpendLimit.CYCLE_TOKENS
            limits.cycleCents != null && cycle.usd * 100 >= limits.cycleCents -> SpendLimit.CYCLE_MONEY
            else -> null
        }
    }

    /** Tokens of one call as the ledger and the limits count them (everything sent and received). */
    fun tokens(u: Usage): Long = u.promptTokens + u.outputTokens
}
