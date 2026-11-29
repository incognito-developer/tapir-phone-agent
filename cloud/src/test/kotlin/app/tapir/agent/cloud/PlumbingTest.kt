package app.tapir.agent.cloud

import app.tapir.agent.cloud.internal.Failures
import app.tapir.agent.cloud.internal.MalformedStreamException
import app.tapir.agent.cloud.internal.SseReader
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull

class PlumbingTest {

    @Test
    fun createAppliesTheUrlPolicy() {
        val lan = "http://192.168.1.5:11434/v1"
        val off = CloudClient.create(ProviderConfig.OpenAiCompatible(lan, modelId = "llama"))
        assertIs<CloudError.BadRequest>(assertIs<CloudResult.Err>(off).error)
        val on = ProviderConfig.OpenAiCompatible(lan, modelId = "llama", allowCleartextLan = true)
        assertIs<CloudResult.Ok<CloudClient>>(CloudClient.create(on))
        assertTrue(on.sendsCleartext)
        assertFalse(ProviderConfig.OpenAiCompatible("https://x.example/v1", modelId = "m").sendsCleartext)
        val public = CloudClient.create(ProviderConfig.OpenAiCompatible("http://example.com/v1", modelId = "m", allowCleartextLan = true))
        assertIs<CloudResult.Err>(public)
        // The fixed-host presets never take the flag.
        assertIs<CloudResult.Ok<CloudClient>>(CloudClient.create(ProviderConfig.OpenAi("k", "gpt")))
        assertEquals("https://api.openai.com/v1", ProviderConfig.OpenAi.BASE_URL)
    }

    @Test
    fun sseFraming() {
        val text = ": comment\r\nevent: a\r\ndata: one\r\ndata:two\r\n\r\n\n\nid: 7\ndata: {\"x\":1}\n\rdata: tail"
        val reader = SseReader(text.byteInputStream())
        val a = reader.next()!!
        assertEquals("a", a.event)
        assertEquals("one\ntwo", a.data)
        val b = reader.next()!!
        assertNull(b.event)
        assertEquals("{\"x\":1}", b.data)
        assertEquals("tail", reader.next()!!.data)
        assertNull(reader.next())
        assertFailsWith<MalformedStreamException> { SseReader("data: 123456".byteInputStream(), maxLineBytes = 4).next() }
    }

    @Test
    fun retryAfterParsing() {
        val now = ZonedDateTime.of(2026, 11, 22, 12, 0, 0, 0, ZoneOffset.UTC)
        assertEquals(2500L, Failures.retryAfterMillis({ if (it == "retry-after") "2.5" else null }))
        assertEquals(700L, Failures.retryAfterMillis({ if (it == "retry-after-ms") "700" else "9" }))
        assertEquals(30_000L, Failures.retryAfterMillis({ if (it == "retry-after") "Sun, 22 Nov 2026 12:00:30 GMT" else null }) { now })
        assertNull(Failures.retryAfterMillis({ if (it == "retry-after") "soon" else null }))
    }

    @Test
    fun claudeCostEstimate() {
        val usage = Usage(inputTokens = 1_000_000, outputTokens = 100_000, cacheReadTokens = 2_000_000, cacheWriteTokens = 400_000)
        // Opus 5.5: 4 + 20*0.1 + 0.20*2 + 5*0.4 = 8.4 USD
        assertEquals(8.4, ClaudePricing.estimate("claude-opus-5-5", usage)!!.usd, 1e-9)
        assertEquals(ClaudePricing.PRICES_AS_OF, ClaudePricing.estimate("claude-haiku-4-5-20251001", usage)!!.pricesAsOf)
        // Haiku 5.5 switches rate card above 100K prompt tokens.
        assertEquals(0.10 * 0.05 + 0.50 * 0.01, ClaudePricing.estimate("claude-haiku-5-5", Usage(50_000, 10_000, 0, 0))!!.usd, 1e-9)
        assertEquals(0.50 * 0.2 + 2.50 * 0.01, ClaudePricing.estimate("claude-haiku-5-5", Usage(200_000, 10_000, 0, 0))!!.usd, 1e-9)
        assertNull(ClaudePricing.estimate("claude-unknown-9", usage))
        assertNull(ClaudePricing.estimate("gpt-5", usage))
        // A dated Haiku 5.5 snapshot is priced like Haiku 5.5.
        assertEquals(0.50 * 0.2 + 2.50 * 0.01, ClaudePricing.estimate("claude-haiku-5-5-20261001", Usage(200_000, 10_000, 0, 0))!!.usd, 1e-9)
    }

    @Test
    fun builtInListPricesShowTheRealCachePrices() {
        val opus = ClaudePricing.listPriceFor("claude-opus-5-5")!!
        assertEquals(ClaudePricing.ListPrice("claude-opus-5-5", 4.0, 20.0, 0.20, 5.0), opus)
        assertEquals("claude-haiku-4-5", ClaudePricing.listPriceFor("claude-haiku-4-5-20251001")!!.modelId)
        // "claude-opus-5-5" is not a snapshot of "claude-opus-5".
        assertEquals(false, ClaudePricing.matches("claude-opus-5", "claude-opus-5-5"))
        assertNull(ClaudePricing.listPriceFor("gpt-5"))
        assertEquals(ClaudePricing.LIST_PRICES.size, ClaudePricing.LIST_PRICES.map { it.modelId }.toSet().size)
    }
}
