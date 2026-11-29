package app.tapir.agent.brain

import app.tapir.agent.cloud.ClaudePricing
import app.tapir.agent.cloud.Usage
import app.tapir.agent.pilot.SpendLimit
import app.tapir.agent.settings.LimitsMapping
import app.tapir.agent.ui.settings.BrainProvider
import app.tapir.agent.ui.settings.Decimals
import app.tapir.agent.ui.settings.LimitValues
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpendingTest {
    private val million = Usage(inputTokens = 1_000_000, outputTokens = 1_000_000, cacheReadTokens = 1_000_000, cacheWriteTokens = 1_000_000)

    @Test
    fun costIsEachKindTimesItsPriceAndAnEmptyCachePriceIsTheInputPrice() {
        val full = PriceEntry("m", input = 2.0, output = 10.0, cacheRead = 0.2, cacheWrite = 2.5)
        assertEquals(2.0 + 10.0 + 0.2 + 2.5, Prices.cost(full, million), 1e-9)
        // The owner's rule, for every provider: empty cache prices are charged at the input price.
        val bare = PriceEntry("m", input = 2.0, output = 10.0)
        assertEquals(2.0 + 10.0 + 2.0 + 2.0, Prices.cost(bare, million), 1e-9)
        for (p in listOf(BrainProvider.Claude, BrainProvider.OpenAi, BrainProvider.Gemini, BrainProvider.OpenAiCompatible)) {
            assertEquals(16.0, Prices.estimate(p, "m", million, listOf(bare))!!, 1e-9, p.name)
        }
    }

    @Test
    fun builtInClaudePricesArePreFilledWithTheirRealCachePricesAndCanBeOverridden() {
        val opus = Prices.rows(emptyList()).first { it.entry.modelId == "claude-opus-5-5" }
        assertTrue(opus.builtIn && !opus.overridden)
        assertEquals(PriceEntry("claude-opus-5-5", 4.0, 20.0, 0.20, 5.0), opus.entry)
        // The built-in estimate equals the pre-filled entry's cost.
        assertEquals(Prices.cost(opus.entry, million), Prices.estimate(BrainProvider.Claude, "claude-opus-5-5", million, emptyList())!!, 1e-9)
        // An override wins, for the id and its dated snapshots; its empty cache prices are the input price.
        val mine = listOf(PriceEntry("claude-haiku-4-5", 2.0, 4.0))
        assertEquals(2.0 + 4.0 + 2.0 + 2.0, Prices.estimate(BrainProvider.Claude, "claude-haiku-4-5-20251001", million, mine)!!, 1e-9)
        val rows = Prices.rows(mine)
        assertTrue(rows.first { it.entry.modelId == "claude-haiku-4-5" }.overridden)
        assertEquals(ClaudePricing.LIST_PRICES.size, rows.size, "an override replaces its built-in row")
        // Restoring the default = removing the override.
        assertEquals(ClaudePricing.estimate("claude-haiku-4-5", million)!!.usd, Prices.estimate(BrainProvider.Claude, "claude-haiku-4-5", million, Prices.remove(mine, "claude-haiku-4-5"))!!, 1e-9)
    }

    @Test
    fun lookupIsExactAndOnlyClaudeHasBuiltIns() {
        val entries = listOf(PriceEntry("gpt-5", 1.25, 10.0))
        assertEquals(1.25 + 10.0 + 1.25 + 1.25, Prices.estimate(BrainProvider.OpenAi, "gpt-5", million, entries)!!, 1e-9)
        assertNull(Prices.estimate(BrainProvider.OpenAi, "gpt-5-mini", million, entries), "exact ids only")
        assertNull(Prices.estimate(BrainProvider.OpenAi, "claude-opus-5-5", million, emptyList()), "no built-in for other providers")
        assertNull(Prices.estimate(BrainProvider.Gemini, "gemini-3.8-flash", million, emptyList()), "no built-in Gemini prices")
        assertFalse(Prices.hasPrice(BrainProvider.Gemini, "gemini-3.8-flash", emptyList()))
        assertTrue(Prices.hasPrice(BrainProvider.Gemini, "gemini-3.8-flash", listOf(PriceEntry("gemini-3.8-flash", 1.0, 2.0))))
        assertNull(Prices.estimate(BrainProvider.Claude, "claude-unknown", million, emptyList()))
        assertNull(Prices.estimate(BrainProvider.Local, "gpt-5", million, entries), "the on-device model costs nothing")
        assertTrue(Prices.hasPrice(BrainProvider.Claude, "claude-opus-5-5", emptyList()))
        assertFalse(Prices.hasPrice(BrainProvider.OpenAiCompatible, "llama", emptyList()))
        assertEquals(listOf(PriceEntry("gpt-5", 2.0, 8.0)), Prices.put(entries, PriceEntry("gpt-5", 2.0, 8.0)))
    }

    @Test
    fun decimalInputTakesDotOrComma() {
        assertEquals(BigDecimal("1.5"), Decimals.parse("1,5", 2))
        assertEquals(BigDecimal("0.075"), Decimals.parse("0.075", 6))
        assertEquals(BigDecimal("0.5"), Decimals.parse(",5", 2))
        assertNull(Decimals.parse("1.234", 2))
        assertNull(Decimals.parse("1.2.3", 6))
        assertNull(Decimals.parse("-1", 2))
        assertNull(Decimals.parse("", 2))
        assertEquals(1250L, Decimals.cents("12,5"))
        assertEquals(1999L, Decimals.cents("19.99"))
        assertNull(Decimals.cents("0"))
        assertEquals(Decimals.MAX_CENTS, Decimals.cents("99999999"))
        assertEquals("12,3", Decimals.filter("12,3", 2, "12,"))
        assertEquals("12.3", Decimals.filter("12.345", 2, "12.3"), "too many decimals keeps the old text")
        assertEquals("1", Decimals.filter("1a", 2, "1"))
        assertEquals("12.5", Decimals.plainCents(1250))
        assertEquals("0.075", Decimals.plain(0.075))
    }

    @Test
    fun theCycleRunsFromTheStartDayToTheDayBeforeTheNext() {
        fun c(today: String, day: Int) = UsageLedger.cycle(LocalDate.parse(today), day).let { it.start.toString() to it.end.toString() }
        assertEquals("2026-11-01" to "2026-11-30", c("2026-11-23", 1))
        assertEquals("2026-11-15" to "2026-12-14", c("2026-11-23", 15))
        assertEquals("2026-10-25" to "2026-11-24", c("2026-11-23", 25))
        // Day 31 in shorter months: the month's last day.
        assertEquals("2026-01-31" to "2026-02-27", c("2026-02-10", 31))
        assertEquals("2026-02-28" to "2026-03-30", c("2026-02-28", 31))
        assertEquals("2026-03-31" to "2026-04-29", c("2026-04-29", 31))
        assertEquals("2026-04-30" to "2026-05-30", c("2026-04-30", 31))
        assertEquals("2028-02-29" to "2028-03-30", c("2028-03-01", 31), "leap year")
        assertEquals("2026-12-01" to "2026-12-31", c("2026-12-31", 1))
    }

    @Test
    fun theLedgerRollsOverAtMidnightAndKeeps400Days() {
        val d = LocalDate.parse("2026-11-23")
        var l = UsageLedger().add(d, 1_000, 0.5).add(d, 500, null).add(d.plusDays(1), 200, 0.1)
        assertEquals(DayUsage(1_500, 0.5, 500), l.day(d))
        assertEquals(DayUsage(200, 0.1, 0), l.day(d.plusDays(1)), "a new day starts from zero")
        assertEquals(1_700L, l.sum(d, d.plusDays(1)).tokens)
        assertEquals(l, UsageLedger.decode(l.encode()))
        l = l.add(d.plusDays(400), 1, 0.0)
        assertEquals(DayUsage(), l.day(d), "older than 400 days is dropped")
        assertEquals(DayUsage(200, 0.1, 0), l.day(d.plusDays(1)))
        assertEquals(UsageLedger(), UsageLedger.decode("not json"))
    }

    @Test
    fun limitsAreCheckedTodayThenCycleTokensBeforeMoney() {
        val d = LocalDate.parse("2026-11-23")
        val l = UsageLedger().add(d.minusDays(5), 9_000, 4.0).add(d, 1_000, 0.5).add(d, 2_000, null)
        assertNull(SpendCheck.blocked(l, SpendLimits(), d))
        assertEquals(SpendLimit.TODAY_TOKENS, SpendCheck.blocked(l, SpendLimits(dailyTokens = 3_000), d))
        assertNull(SpendCheck.blocked(l, SpendLimits(dailyTokens = 3_001), d))
        assertEquals(SpendLimit.TODAY_MONEY, SpendCheck.blocked(l, SpendLimits(dailyCents = 50), d))
        // Unpriced tokens count for token limits, not for money.
        assertNull(SpendCheck.blocked(l, SpendLimits(dailyCents = 51), d))
        assertEquals(SpendLimit.CYCLE_TOKENS, SpendCheck.blocked(l, SpendLimits(cycleTokens = 12_000), d))
        assertEquals(SpendLimit.CYCLE_MONEY, SpendCheck.blocked(l, SpendLimits(cycleCents = 450), d))
        // A cycle that began after the old usage does not count it.
        assertNull(SpendCheck.blocked(l, SpendLimits(cycleCents = 450, cycleStartDay = 20), d))
        assertEquals(SpendLimit.TODAY_TOKENS, SpendCheck.blocked(l, SpendLimits(dailyTokens = 1, cycleCents = 1), d))
        // Tomorrow the daily limit allows work again.
        assertNull(SpendCheck.blocked(l, SpendLimits(dailyTokens = 3_000), d.plusDays(1)))
        assertEquals(3_600L, SpendCheck.tokens(Usage(1_000, 100, 2_000, 500)))
    }

    @Test
    fun pricesAndLimitsRoundTripWithTheSettings() {
        val s = BrainSettings(
            prices = listOf(PriceEntry("gpt-5", 1.25, 10.0), PriceEntry("claude-opus-5-5", 3.0, 15.0, 0.3, null)),
            limits = SpendLimits(dailyTokens = 2_000_000, dailyCents = 500, cycleTokens = null, cycleCents = 10_000, cycleStartDay = 31),
        )
        assertEquals(s, BrainSettings.decode(s.encode()))
        val old = BrainSettings.decode("""{"version":1,"provider":"Claude"}""")
        assertEquals(emptyList(), old.prices)
        assertEquals(SpendLimits(), old.limits)
        val garbage = BrainSettings.decode("""{"prices":[{"modelId":"x","input":"a","output":1},{"modelId":"","input":1,"output":1}],"limits":{"dailyTokens":-5,"cycleStartDay":40}}""")
        assertEquals(emptyList(), garbage.prices)
        assertEquals(SpendLimits(), garbage.limits)
    }

    @Test
    fun thePriceEditorAndLimitsScreenMapping() {
        assertEquals(PriceEntry("gpt-5", 1.25, 10.0, null, 0.5), LimitsMapping.entry(" gpt-5 ", "1,25", "10", "", "0.5"))
        assertNull(LimitsMapping.entry("", "1", "1", "", ""))
        assertNull(LimitsMapping.entry("m", "", "1", "", ""))
        assertNull(LimitsMapping.entry("m", "1", "1", "x", ""))
        assertNull(LimitsMapping.entry("m", "1", "1000000", "", ""), "above the largest price")
        assertEquals(SpendLimits(cycleStartDay = 31), LimitsMapping.limits(LimitValues(cycleStartDay = 45)))

        val d = LocalDate.parse("2026-11-23")
        val s = BrainSettings(
            provider = BrainProvider.OpenAi,
            models = mapOf(BrainProvider.OpenAi to "gpt-5"),
            limits = SpendLimits(dailyCents = 100, cycleStartDay = 25),
        )
        val state = LimitsMapping.state(s, UsageLedger().add(d, 1_000, null), d, listOf("gpt-5", "gpt-5"))
        assertEquals("gpt-5", state.unpricedModel, "a money limit with an unpriced model warns")
        assertEquals(1_000L, state.today.unpricedTokens)
        assertEquals(LocalDate.parse("2026-10-25") to LocalDate.parse("2026-11-24"), state.cycleStart to state.cycleEnd)
        assertEquals(listOf("gpt-5"), state.modelIds)
        assertNull(LimitsMapping.state(s.copy(prices = listOf(PriceEntry("gpt-5", 1.0, 1.0))), UsageLedger(), d, emptyList()).unpricedModel)
        assertNull(LimitsMapping.state(s.copy(limits = SpendLimits(dailyTokens = 5)), UsageLedger(), d, emptyList()).unpricedModel, "no money limit, no warning")
        val opus = LimitsMapping.state(BrainSettings(), UsageLedger(), d, emptyList()).prices.first { it.modelId == "claude-opus-5-5" }
        assertEquals(listOf("4", "20", "0.2", "5"), listOf(opus.input, opus.output, opus.cacheRead, opus.cacheWrite))
    }
}
