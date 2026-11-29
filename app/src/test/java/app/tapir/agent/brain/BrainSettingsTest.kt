package app.tapir.agent.brain

import app.tapir.agent.ui.settings.BrainProvider
import app.tapir.agent.ui.settings.LoginMethod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrainSettingsTest {
    @Test
    fun defaultsAreClaudeOpus() {
        val d = BrainSettings()
        assertEquals(BrainProvider.Claude, d.provider)
        assertEquals("claude-opus-5-5", d.model())
        // Typing it yourself until the user picks the login app (Labs, not yet tried on a phone).
        assertEquals(LoginMethod.Manual, d.loginMethod)
        assertTrue(d.localReasoning)
    }

    @Test
    fun roundTrip() {
        val s = BrainSettings()
            .copy(provider = BrainProvider.OpenAiCompatible, compatibleBaseUrl = "http://192.168.0.10:8080/v1", loginMethod = LoginMethod.LoginApp, localReasoning = false)
            .withModel(BrainProvider.OpenAiCompatible, " qwen3-vl ")
            .withReasoning(BrainProvider.Claude, "high")
        val back = BrainSettings.decode(s.encode())
        assertEquals(s, back)
        assertEquals("qwen3-vl", back.model(BrainProvider.OpenAiCompatible))
        assertEquals("high", back.reasoningFor(BrainProvider.Claude))
    }

    @Test
    fun taskBudgetDefaultsToOneMillionAndRoundTrips() {
        assertEquals(1_000_000L, BrainSettings().taskBudgetTokens)
        for (b in listOf(1L, 20_000L, 750_000L, 1_000_000_000L, null)) {
            assertEquals(b, BrainSettings.decode(BrainSettings().copy(taskBudgetTokens = b).encode()).taskBudgetTokens)
        }
        assertTrue(""""taskBudgetTokens":null""" in BrainSettings().copy(taskBudgetTokens = null).encode())
    }

    @Test
    fun oldTaskBudgetChoiceIsMigrated() {
        assertEquals(500_000L, BrainSettings.decode("""{"taskBudget":"K500"}""").taskBudgetTokens)
        assertEquals(1_000_000L, BrainSettings.decode("""{"taskBudget":"M1"}""").taskBudgetTokens)
        assertEquals(3_000_000L, BrainSettings.decode("""{"taskBudget":"M3"}""").taskBudgetTokens)
        assertNull(BrainSettings.decode("""{"taskBudget":"NONE"}""").taskBudgetTokens)
        assertEquals(1_000_000L, BrainSettings.decode("""{"taskBudget":"lots"}""").taskBudgetTokens)
        assertEquals(1_000_000L, BrainSettings.decode("""{"taskBudget":7}""").taskBudgetTokens)
        // The new key wins over a left-over old one.
        assertEquals(42L, BrainSettings.decode("""{"taskBudget":"M3","taskBudgetTokens":42}""").taskBudgetTokens)
    }

    @Test
    fun garbageTaskBudgetGivesTheDefault() {
        for (bad in listOf(""""x"""", "-5", "1.5", "2000000000", "[1]", "{}")) {
            assertEquals(1_000_000L, BrainSettings.decode("""{"taskBudgetTokens":$bad}""").taskBudgetTokens, bad)
        }
        assertNull(BrainSettings.decode("""{"taskBudgetTokens":0}""").taskBudgetTokens)
    }

    @Test
    fun brokenOrPartialTextGivesDefaults() {
        assertEquals(BrainSettings(), BrainSettings.decode(null))
        assertEquals(BrainSettings(), BrainSettings.decode("not json"))
        assertEquals(BrainSettings(), BrainSettings.decode("[1,2]"))
        val partial = BrainSettings.decode("""{"provider":"Local","loginMethod":"Nope"}""")
        assertEquals(BrainProvider.Local, partial.provider)
        assertEquals(LoginMethod.Manual, partial.loginMethod)
        assertEquals("claude-opus-5-5", partial.model(BrainProvider.Claude))
    }

    @Test
    fun aStoredLoginChoiceStaysAsStored_andNoChoiceIsManual() {
        assertEquals(LoginMethod.LoginApp, BrainSettings.decode("""{"version":1,"loginMethod":"LoginApp"}""").loginMethod)
        assertEquals(LoginMethod.Manual, BrainSettings.decode("""{"version":1,"loginMethod":"Manual"}""").loginMethod)
        assertEquals(LoginMethod.Manual, BrainSettings.decode("""{"version":1,"provider":"Claude"}""").loginMethod)
        assertEquals(LoginMethod.Manual, BrainSettings.decode(null).loginMethod)
    }

    @Test
    fun clearingAModelOrLevel() {
        val s = BrainSettings().withModel(BrainProvider.Claude, "").withReasoning(BrainProvider.Claude, "low").withReasoning(BrainProvider.Claude, null)
        assertNull(s.model(BrainProvider.Claude))
        assertNull(s.reasoningFor(BrainProvider.Claude))
    }

    @Test
    fun geminiRoundTripsAndAnOldFileWithoutItStillLoads() {
        val s = BrainSettings().copy(provider = BrainProvider.Gemini)
            .withModel(BrainProvider.Gemini, "gemini-3.8-flash")
            .withReasoning(BrainProvider.Gemini, "medium")
        val back = BrainSettings.decode(s.encode())
        assertEquals(s, back)
        assertEquals("gemini-3.8-flash", back.model())
        assertEquals("medium", back.reasoningFor())
        assertTrue(""""provider":"Gemini"""" in s.encode())

        // A file written before Gemini existed (the exact shape version 1 writes).
        val old = """{"version":1,"provider":"OpenAi","models":{"Claude":"claude-opus-5-5","OpenAi":"gpt-5"},"reasoning":{"Claude":"high"},
            "compatibleBaseUrl":"https://example.com/v1","loginMethod":"Manual","localReasoning":false,"taskBudgetTokens":500000,
            "prices":[{"modelId":"gpt-5","input":1.25,"output":10.0}],"limits":{"dailyTokens":null,"dailyCents":300,"cycleTokens":null,"cycleCents":null,"cycleStartDay":5}}"""
        val loaded = BrainSettings.decode(old)
        assertEquals(BrainProvider.OpenAi, loaded.provider)
        assertEquals(mapOf(BrainProvider.Claude to "claude-opus-5-5", BrainProvider.OpenAi to "gpt-5"), loaded.models)
        assertNull(loaded.model(BrainProvider.Gemini))
        assertEquals("high", loaded.reasoningFor(BrainProvider.Claude))
        assertEquals("https://example.com/v1", loaded.compatibleBaseUrl)
        assertEquals(LoginMethod.Manual, loaded.loginMethod)
        assertFalse(loaded.localReasoning)
        assertEquals(500_000L, loaded.taskBudgetTokens)
        assertEquals(listOf(PriceEntry("gpt-5", 1.25, 10.0)), loaded.prices)
        assertEquals(SpendLimits(dailyCents = 300, cycleStartDay = 5), loaded.limits)
    }

    @Test
    fun encodedSettingsHoldNoKey() {
        assertFalse(BrainSettings().encode().contains("key", ignoreCase = true))
    }

    @Test
    fun keySlots() {
        assertEquals(KeySlot.CLAUDE, BrainProvider.Claude.keySlot())
        assertEquals(KeySlot.OPENAI, BrainProvider.OpenAi.keySlot())
        assertEquals(KeySlot.GEMINI, BrainProvider.Gemini.keySlot())
        assertEquals(KeySlot.COMPATIBLE, BrainProvider.OpenAiCompatible.keySlot())
        assertNull(BrainProvider.Local.keySlot())
    }
}

class KeyVaultTest {
    @Test
    fun onlyTheLastFourCharactersOfALongEnoughKey() {
        assertEquals("WXYZ", KeyVault.tailOf("sk-test-ABCDWXYZ"))
        assertEquals("WXYZ", KeyVault.tailOf("  sk-tWXYZ  "))
        assertNull(KeyVault.tailOf("short"))
    }

    @Test
    fun memoryVaultPerSlot() {
        val v = MemoryKeyVault()
        assertTrue(v.save(KeySlot.CLAUDE, "test-key-1234"))
        assertTrue(v.saved(KeySlot.CLAUDE))
        assertFalse(v.saved(KeySlot.OPENAI))
        assertEquals("1234", v.tail(KeySlot.CLAUDE))
        assertFalse(v.toString().contains("test-key"))
        v.forget(KeySlot.CLAUDE)
        assertNull(v.load(KeySlot.CLAUDE))
    }
}
