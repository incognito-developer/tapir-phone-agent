package app.tapir.agent.cloud

/**
 * A rough cost of one request in US dollars.
 *
 * This is an ESTIMATE from a built-in price table dated [pricesAsOf]; Anthropic's prices change
 * and the table can go stale. It covers standard-speed, first-party API list prices with
 * 5-minute cache writes; it ignores batch, fast mode, regional and partner pricing, discounts and
 * taxes. Show it as "about $x", never as a bill.
 */
data class CostEstimate(val usd: Double, val pricesAsOf: String)

/** Estimated Claude costs from token [Usage]. No prices exist for OpenAI-compatible servers. */
object ClaudePricing {
    /** Date of the built-in table (Anthropic's published list prices, cached 2026-11). */
    const val PRICES_AS_OF: String = "2026-11"

    /** USD per million tokens. */
    private class Price(val input: Double, val output: Double, val cacheRead: Double, val cacheWrite: Double)

    private fun std(input: Double, output: Double, cacheRead: Double = input * 0.1) =
        Price(input, output, cacheRead, input * 1.25)

    /** A dated snapshot suffix such as `-20251001`. */
    private val DATED = Regex("^-20\\d{6}$")

    /** Exact ids (a dated snapshot of one matches too). Unknown models get no estimate. */
    private val TABLE: List<Pair<String, Price>> = listOf(
        "claude-fable-5-2" to std(8.0, 40.0, 0.20),
        "claude-mythos-5-2" to std(8.0, 40.0, 0.20),
        "claude-fable-5-1" to std(10.0, 50.0, 0.25),
        "claude-mythos-5-1" to std(10.0, 50.0, 0.25),
        "claude-fable-5" to std(10.0, 50.0, 1.00),
        "claude-mythos-5" to std(10.0, 50.0, 1.00),
        "claude-opus-5-5" to std(4.0, 20.0, 0.20),
        "claude-opus-5" to std(5.0, 25.0),
        "claude-opus-4-8" to std(5.0, 25.0),
        "claude-opus-4-7" to std(5.0, 25.0),
        "claude-opus-4-6" to std(5.0, 25.0),
        "claude-sonnet-5-5" to std(2.0, 10.0, 0.10),
        "claude-sonnet-5" to std(2.0, 10.0),
        "claude-sonnet-4-6" to std(3.0, 15.0),
        "claude-haiku-4-5" to std(1.0, 5.0),
    )

    /** Claude Haiku 5.5 has two rate cards, chosen by prompt length. */
    private const val HAIKU_5_5 = "claude-haiku-5-5"
    private val HAIKU_SHORT = std(0.10, 0.50)
    private val HAIKU_LONG = std(0.50, 2.50)
    private const val HAIKU_THRESHOLD = 100_000L

    /** One built-in rate card in USD per million tokens, as shown (and overridable) in settings. */
    data class ListPrice(val modelId: String, val input: Double, val output: Double, val cacheRead: Double, val cacheWrite: Double)

    /** The built-in table for display; Claude Haiku 5.5 shows its card for prompts up to 100k tokens. */
    val LIST_PRICES: List<ListPrice> by lazy {
        (TABLE + (HAIKU_5_5 to HAIKU_SHORT)).map { (id, p) -> ListPrice(id, p.input, p.output, p.cacheRead, p.cacheWrite) }
    }

    /** True if [modelId] is [baseId] itself or a dated snapshot of it (`claude-haiku-4-5-20251001`). */
    fun matches(baseId: String, modelId: String): Boolean =
        modelId == baseId || (modelId.startsWith(baseId) && DATED.matches(modelId.removePrefix(baseId)))

    /** The built-in entry [modelId] falls under (itself or a dated snapshot), or null. */
    fun listPriceFor(modelId: String): ListPrice? = LIST_PRICES.firstOrNull { matches(it.modelId, modelId) }

    /** The estimated cost of [usage] on [modelId], or null if the model is not in the table. */
    fun estimate(modelId: String, usage: Usage): CostEstimate? {
        val price = when {
            matches(HAIKU_5_5, modelId) -> if (usage.promptTokens > HAIKU_THRESHOLD) HAIKU_LONG else HAIKU_SHORT
            else -> TABLE.firstOrNull { (id, _) -> matches(id, modelId) }?.second
        } ?: return null
        val usd = (
            usage.inputTokens * price.input +
                usage.outputTokens * price.output +
                usage.cacheReadTokens * price.cacheRead +
                usage.cacheWriteTokens * price.cacheWrite
            ) / 1_000_000.0
        return CostEstimate(usd, PRICES_AS_OF)
    }
}
