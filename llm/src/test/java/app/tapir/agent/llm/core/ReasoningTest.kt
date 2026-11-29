package app.tapir.agent.llm.core

import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Reasoning: the .litertlm metadata reader, the chat-template inspector (on real templates) and
 * the inline thought splitter.
 *
 * Fixtures (all fetched 2026-11-22, unmodified):
 *  - litertlm/gemma-4-E2B-it.litertlm-head, gemma-4-E4B-it.litertlm-head: the first 28,576 bytes
 *    (container header + LlmMetadata section) of gemma-4-E2B-it.litertlm @6e5c4f1e and
 *    gemma-4-E4B-it.litertlm @28299f30 from litert-community (Apache-2.0).
 *  - templates/gemma4.jinja: litert-community/gemma-4-E2B-it-litert-lm chat_template.jinja
 *    @2e12bfd8 (Apache-2.0); byte-identical to the template inside the .litertlm file.
 *  - templates/qwen3.jinja (+ qwen3_tokenizer_config.json): Qwen/Qwen3-0.6B @c1899de2 (Apache-2.0)
 *  - templates/gptoss.jinja: openai/gpt-oss-20b @6cee5e81 (Apache-2.0)
 *  - templates/seedoss.jinja: ByteDance-Seed/Seed-OSS-36B-Instruct @497f1dca (Apache-2.0)
 *  - templates/r1distill.jinja: deepseek-ai/DeepSeek-R1-Distill-Qwen-1.5B @ad9f0ae0 (MIT)
 *  - templates/qwq.jinja: Qwen/QwQ-32B @976055f8 (Apache-2.0)
 *  - templates/qwen25.jinja: Qwen/Qwen2.5-0.5B-Instruct @7ae55760 (Apache-2.0)
 *  - templates/dsv31.jinja: deepseek-ai/DeepSeek-V3.1 @c0781d03 (MIT)
 */
class ReasoningTest {
    private fun inspect(name: String, channels: List<TemplateInspector.DeclaredChannel> = emptyList()) =
        TemplateInspector.inspect(resourceText("templates/$name.jinja"), CapabilitySource.REPO_TEMPLATE, channels)

    // ------------------------------------------------------------------- container reader

    @Test
    fun readsTheRealGemmaContainers() {
        for (n in listOf("E2B", "E4B")) {
            val r = LiteRtLmContainer.read(resourceBytes("litertlm/gemma-4-$n-it.litertlm-head"))
            val m = assertIs<LiteRtLmContainer.Result.Ok>(r, n).metadata
            assertEquals("1.5.0", m.version)
            assertEquals(listOf(LiteRtLmContainer.Channel("thought", "<|channel>thought\n", "<channel|>", null)), m.channels)
            assertNull(m.supportsThinking) // not set: ModelInfo.supportsThinking() says false
            assertFalse(m.legacyPromptTemplates)
            assertEquals(resourceText("templates/gemma4.jinja"), m.chatTemplate, n)
        }
    }

    @Test
    fun builtInPinMatchesWhatTheFileSays() {
        val m = (LiteRtLmContainer.read(resourceBytes("litertlm/gemma-4-E2B-it.litertlm-head")) as LiteRtLmContainer.Result.Ok).metadata
        val cap = TemplateInspector.inspect(m.chatTemplate, CapabilitySource.FILE_TEMPLATE, m.channels.map { TemplateInspector.DeclaredChannel(it.name, it.reasoning) }).capability
        assertEquals(BuiltInModels.E2B.reasoning.copy(source = CapabilitySource.FILE_TEMPLATE), cap)
    }

    @Test
    fun containerReaderSurvivesHostileBytes() {
        val real = resourceBytes("litertlm/gemma-4-E2B-it.litertlm-head")
        assertEquals(LiteRtLmContainer.Result.NotContainer, LiteRtLmContainer.read(ByteArray(0)))
        assertEquals(LiteRtLmContainer.Result.NotContainer, LiteRtLmContainer.read("GGUF....".toByteArray() + ByteArray(64)))
        // Truncated anywhere: never an exception, never a wrong answer.
        for (len in listOf(8, 31, 32, 100, 1871, 1872, 16384, 20000, real.size - 1)) {
            val r = LiteRtLmContainer.read(real.copyOf(len))
            assertFalse(r is LiteRtLmContainer.Result.Ok, "len $len")
        }
        // Header end beyond the cap or the file.
        val big = real.copyOf().also { putU64(it, 24, Long.MAX_VALUE) }
        assertIs<LiteRtLmContainer.Result.Malformed>(LiteRtLmContainer.read(big))
        // Random corruption inside the FlatBuffer and the protobuf: no exception escapes.
        val rnd = java.util.Random(7)
        repeat(400) {
            val c = real.copyOf()
            repeat(4) { c[32 + rnd.nextInt(real.size - 32)] = rnd.nextInt(256).toByte() }
            LiteRtLmContainer.read(c)
        }
    }

    @Test
    fun syntheticContainerWithOnlyLegacyTemplates() {
        val proto = ByteArrayOutputStream().apply {
            write(0x1a); write(2); write(0x0a); write(0) // field 3 (prompt_templates) = { user {} }
            write(0x58); write(1) // field 11 supports_thinking = true
        }.toByteArray()
        val m = (LiteRtLmContainer.read(container(proto)) as LiteRtLmContainer.Result.Ok).metadata
        assertNull(m.chatTemplate)
        assertTrue(m.legacyPromptTemplates)
        assertEquals(true, m.supportsThinking)
        // No template: no controls, whatever the flag says.
        assertEquals(ReasoningSupport.NONE, TemplateInspector.inspect(m.chatTemplate, CapabilitySource.FILE_TEMPLATE).capability.support)
    }

    /** A minimal valid container: header, a FlatBuffer with one LlmMetadataProto section, [proto]. */
    private fun container(proto: ByteArray): ByteArray {
        val fb = ByteArray(84)
        fun p32(o: Int, v: Int) { for (i in 0 until 4) fb[o + i] = (v ushr (8 * i)).toByte() }
        fun p16(o: Int, v: Int) { fb[o] = v.toByte(); fb[o + 1] = (v ushr 8).toByte() }
        fun p64(o: Int, v: Long) { for (i in 0 until 8) fb[o + i] = (v ushr (8 * i)).toByte() }
        val begin = 128L
        p32(0, 12)                                      // root -> table at 12
        p16(4, 8); p16(6, 8); p16(8, 0); p16(10, 4)     // root vtable: field 1 at +4
        p32(12, 8); p32(16, 12)                         // root table; section_metadata -> 28
        p16(20, 6); p16(22, 8); p16(24, 4)              // SectionMetadata vtable: field 0 at +4
        p32(28, 8); p32(32, 4)                          // SectionMetadata table; objects -> 36
        p32(36, 1); p32(40, 20)                         // vector [1] -> SectionObject at 60
        p16(44, 12); p16(46, 24); p16(48, 0); p16(50, 4); p16(52, 12); p16(54, 20)
        p32(60, 16)                                     // SectionObject table (vtable at 44)
        p64(64, begin); p64(72, begin + proto.size)
        fb[80] = 5                                      // LlmMetadataProto
        val out = ByteArray(begin.toInt() + proto.size)
        "LITERTLM".toByteArray().copyInto(out)
        out[8] = 1; out[12] = 5
        putU64(out, 24, 32L + fb.size)
        fb.copyInto(out, 32)
        proto.copyInto(out, begin.toInt())
        return out
    }

    private fun putU64(b: ByteArray, o: Int, v: Long) { for (i in 0 until 8) b[o + i] = (v ushr (8 * i)).toByte() }

    // --------------------------------------------------------------------- template inspector

    @Test
    fun gemma4BooleanSwitchControlToken() {
        val c = inspect("gemma4").capability
        assertEquals(ReasoningSupport.SWITCHABLE, c.support)
        assertEquals("enable_thinking", c.switchVariable)
        assertEquals(false, c.switchDefault) // inserted only when defined and true
        assertNull(c.level)
        // From the repository template alone the tags are inline; the file's channel wins later.
        assertEquals(ThoughtFormat.Inline("<|channel>thought", "<channel|>", StartsInside.NEVER), c.thoughts)
        val withChannel = inspect("gemma4", listOf(TemplateInspector.DeclaredChannel("thought", null))).capability
        assertEquals(ThoughtFormat.EngineChannel("thought"), withChannel.thoughts)
    }

    @Test
    fun qwen3SwitchDefaultsOn() {
        val c = inspect("qwen3").capability
        assertEquals(ReasoningSupport.SWITCHABLE, c.support)
        assertEquals("enable_thinking", c.switchVariable)
        assertEquals(true, c.switchDefault) // only `is false` turns it off
        assertEquals(ThoughtFormat.Inline("<think>", "</think>", StartsInside.NEVER), c.thoughts)
        assertEquals(mapOf<String, Any>("enable_thinking" to false), c.templateVariables(ReasoningChoice.OFF))
    }

    @Test
    fun deepSeekV31SwitchStartsInsideWhenOn() {
        val c = inspect("dsv31").capability
        assertEquals(ReasoningSupport.SWITCHABLE, c.support)
        assertEquals("thinking", c.switchVariable)
        assertEquals(false, c.switchDefault) // `set thinking = false` under its not-defined guard
        assertEquals(ThoughtFormat.Inline("<think>", "</think>", StartsInside.WHEN_ENABLED), c.thoughts)
    }

    @Test
    fun seedOssBudgetValuesComeFromTheTemplate() {
        val c = inspect("seedoss").capability
        assertEquals(ReasoningSupport.NONE, c.support) // no on/off switch
        val level = c.level!!
        assertEquals("thinking_budget", level.variable)
        assertEquals(LevelKind.INTEGER, level.kind)
        assertEquals(listOf("-1", "0", "512", "1024", "2048", "4096", "8192", "16384"), level.values)
        assertEquals("-1", level.default)
        assertTrue(c.levelOffered)
        assertEquals(ThoughtFormat.Inline("<seed:think>", "</seed:think>", StartsInside.NEVER), c.thoughts)
        assertEquals(mapOf<String, Any>("thinking_budget" to 512L), c.templateVariables(ReasoningChoice(level = "512")))
        assertNull(c.templateVariables(ReasoningChoice(level = "300"))) // not a value the template names
        assertNull(c.templateVariables(ReasoningChoice.ON)) // no switch to set
    }

    @Test
    fun gptOssEffortIsFreeTextSoNotOffered() {
        val i = inspect("gptoss")
        val f = i.variables.first { it.name == "reasoning_effort" }
        assertTrue(f.external)
        assertEquals("medium", f.default)
        // Its values are not listed in the template and its thoughts use harmony channels this
        // module does not know: conservatively, no reasoning options.
        assertEquals(ReasoningCapability.NONE.copy(source = CapabilitySource.REPO_TEMPLATE), i.capability)
        assertFalse(i.capability.levelOffered)
    }

    @Test
    fun alwaysOnInlineFamilies() {
        for (n in listOf("r1distill", "qwq")) {
            val c = inspect(n).capability
            assertEquals(ReasoningSupport.ALWAYS_ON, c.support, n)
            assertNull(c.switchVariable, n)
            assertEquals(ThoughtFormat.Inline("<think>", "</think>", StartsInside.ALWAYS), c.thoughts, n)
            assertNull(c.templateVariables(ReasoningChoice.OFF), n) // nothing to switch off
            assertEquals(emptyMap(), c.templateVariables(ReasoningChoice.DEFAULT))
        }
    }

    @Test
    fun noReasoningTemplate() {
        val c = inspect("qwen25").capability
        assertEquals(ReasoningSupport.NONE, c.support)
        assertEquals(ThoughtFormat.None, c.thoughts)
        assertNull(c.level)
    }

    @Test
    fun inspectorIsConservative() {
        fun cap(t: String) = TemplateInspector.inspect(t, CapabilitySource.REPO_TEMPLATE).capability
        // A switch name with no reasoning markers anywhere: nothing offered.
        assertEquals(ReasoningSupport.NONE, cap("{% if enable_thinking is defined and enable_thinking %}x{% endif %}").support)
        // Assigned outside its default guard: an internal variable, not a control.
        assertEquals(ReasoningSupport.NONE, cap("{% set enable_thinking = true %}{% if enable_thinking is defined and enable_thinking %}<think>{% endif %}</think>").support)
        // Never defined-checked: not treated as caller-supplied.
        assertEquals(ReasoningSupport.NONE, cap("{% if enable_thinking %}<think></think>{% endif %}").support)
        // Unknown variable names are not guessed at.
        assertEquals(ReasoningSupport.NONE, cap("{% if deep_mode is defined and deep_mode %}<think>{% endif %}</think>").support)
        // A string effort with two values is offered; values are exactly the literals.
        val effort = cap("{% if reasoning_effort is not defined %}{% set reasoning_effort = 'low' %}{% endif %}{% if reasoning_effort == 'high' %}<think>{% endif %}</think>")
        assertEquals(ReasoningLevelOption("reasoning_effort", LevelKind.CHOICE, listOf("high", "low"), "low"), effort.level)
        // Mixed types: unclear, not offered.
        val mixed = cap("{% if thinking_budget is defined and thinking_budget == 'max' or thinking_budget > 5 %}<think>{% endif %}</think>")
        assertFalse(mixed.levelOffered)
        // Text inside comments does not count.
        assertEquals(ReasoningSupport.NONE, cap("{# {% if enable_thinking is defined and enable_thinking %}<think></think>{% endif %} #}hello").support)
        // Garbage, unterminated tags, huge input: no options, no exception.
        assertEquals(ReasoningSupport.NONE, cap("{% if enable_thinking is defined").support)
        assertEquals(ReasoningSupport.NONE, cap("{{ '<think>").support)
        assertEquals(ReasoningSupport.NONE, cap("<think>" + "{{x}}".repeat(200_000)).support)
        assertEquals(CapabilitySource.NONE, TemplateInspector.inspect(null, CapabilitySource.FILE_TEMPLATE).capability.source)
    }

    @Test
    fun variablesForAChoice() {
        val c = BuiltInModels.E2B.reasoning
        assertEquals(mapOf<String, Any>("enable_thinking" to true), c.templateVariables(ReasoningChoice.ON))
        assertEquals(emptyMap(), c.templateVariables(ReasoningChoice.DEFAULT))
        assertNull(c.templateVariables(ReasoningChoice(level = "high")))
        assertEquals(false, c.reasoningOn(ReasoningChoice.DEFAULT))
        assertEquals(true, c.reasoningOn(ReasoningChoice.ON))
        assertNull(ReasoningCapability.NONE.templateVariables(ReasoningChoice.ON))
    }

    @Test
    fun capabilityRoundTripsThroughTheCatalog() {
        for (n in listOf("gemma4", "qwen3", "dsv31", "seedoss", "r1distill", "qwen25")) {
            val c = inspect(n).capability
            assertEquals(c, CatalogCodec.capabilityOf(Json.parse(Json.write(CatalogCodec.capability(c))).asObject()!!), n)
        }
    }

    // -------------------------------------------------------------------------- splitter

    private fun split(s: ThoughtSplitter, vararg chunks: String): Pair<String, String> {
        val t = StringBuilder()
        val a = StringBuilder()
        for (c in chunks) for (p in s.feed(c)) if (p is ThoughtSplitter.Piece.Thought) t.append(p.text) else a.append(p.text)
        for (p in s.finish()) if (p is ThoughtSplitter.Piece.Thought) t.append(p.text) else a.append(p.text)
        return t.toString() to a.toString()
    }

    private val think = listOf(ThoughtMarkers("<think>", "</think>"))

    @Test
    fun wellFormed() {
        val s = ThoughtSplitter(think)
        assertEquals("plan" to "answer", split(s, "<think>plan</think>answer"))
        assertFalse(s.inThought)
        assertEquals(1, s.closedThoughts)
    }

    @Test
    fun tagsSplitAcrossChunks() {
        val text = "  <think>step 1\nstep 2</think>\n\nThe answer is <b>42</b>."
        // Every possible two-way and character-by-character split gives the same result.
        val expected = "step 1\nstep 2" to "\n\nThe answer is <b>42</b>."
        for (i in 0..text.length) assertEquals(expected, split(ThoughtSplitter(think), text.substring(0, i), text.substring(i)), "split at $i")
        assertEquals(expected, split(ThoughtSplitter(think), *text.map { it.toString() }.toTypedArray()))
    }

    @Test
    fun nestedLookingTagsDoNotNest() {
        // Only the first close ends the thought; a second open inside is thought text.
        assertEquals("a <think> b" to " c</think> d", split(ThoughtSplitter(think), "<think>a <think> b</think> c</think> d"))
        // Tags later in the answer are answer text (leading-only).
        assertEquals("" to "Use <think> tags like <think>x</think>.", split(ThoughtSplitter(think), "Use <think> tags like <think>x</think>."))
    }

    @Test
    fun unterminatedAtCancelOrTokenLimit() {
        val s = ThoughtSplitter(think)
        assertEquals("still think" to "", split(s, "<think>still thin", "k"))
        assertTrue(s.inThought)
        // A partial close tag at the very end is flushed as thought text.
        val s2 = ThoughtSplitter(think)
        assertEquals("abc</thi" to "", split(s2, "<think>abc</thi"))
        assertTrue(s2.inThought)
    }

    @Test
    fun startsInsideWhenThePromptOpenedTheThought() {
        val s = ThoughtSplitter(think, startInside = true)
        assertEquals("reasoning" to "answer", split(s, "reaso", "ning</th", "ink>answer"))
        val open = ThoughtSplitter(think, startInside = true)
        assertEquals("cut off here" to "", split(open, "cut off here"))
        assertTrue(open.inThought)
    }

    @Test
    fun noThoughtAtAll() {
        assertEquals("" to "Hello <", split(ThoughtSplitter(think), "Hello <"))
        assertEquals("" to "<th", split(ThoughtSplitter(think), "<th")) // a partial tag that never completes
        assertEquals("" to "   ", split(ThoughtSplitter(think), "   "))
    }

    @Test
    fun gemmaChannelTagsAsText() {
        val g = listOf(ThoughtMarkers("<|channel>thought", "<channel|>"))
        assertEquals("\nlet me see" to "Paris.", split(ThoughtSplitter(g), "<|chan", "nel>thought\nlet me see<chan", "nel|>Paris."))
    }
}

