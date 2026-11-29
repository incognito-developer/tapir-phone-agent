package app.tapir.agent.pilot

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The user's language (the phone's) in the rules: named, fixed for a run, and the old rule when not known. */
class LanguageTest {
    private val korean = "Korean (South Korea)"
    private val english = "English (United States)"

    private fun section(language: String) = "# Language\n" +
        "The user's language is $language: the language this phone is set to. Write intent, questions, hand-over messages, " +
        "replies and summaries in it, also when the request or the text on screen is in another language. If the user asks " +
        "you to use another language, use that one from then on. Text you put into apps (search words, messages, names, " +
        "anything typed or pasted) is not translated: it stays exactly as the task needs it. Other fields may be in English."

    private fun compactLine(language: String) = "- Write intent, questions, messages, replies and summaries in the user's language, " +
        "$language, unless the user asked for another. Never translate text you put into apps."

    /** The rules as they were before the language was named (m36): the fallback. */
    private val oldSection = "# Language\nWrite intent, questions, hand-over messages, replies and summaries in the language of " +
        "the user's request. Other fields may be in English."
    private val oldCompactLine = "- Write intent, questions, messages, replies and summaries in the user's language."

    private fun combos() = CoordinateConvention.entries.flatMap { c ->
        listOf(false, true).flatMap { compact -> listOf(true, false).map { home -> Triple(c, compact, home) } }
    }

    @Test
    fun theFullRulesNameTheLanguage() {
        for (language in listOf(korean, english)) {
            val rules = SystemPrompt.rules(CoordinateConvention.PIXELS, language = language)
            assertTrue(rules.endsWith("\n\n" + section(language)), rules.takeLast(700))
            assertFalse(oldSection in rules)
            assertFalse("{LANGUAGE" in rules)
        }
    }

    @Test
    fun theTextProtocolRulesNameTheLanguage() {
        for (language in listOf(korean, english)) {
            val rules = SystemPrompt.rules(CoordinateConvention.BOX_1000, compact = true, language = language)
            assertTrue(rules.endsWith("\n" + compactLine(language)), rules.takeLast(300))
            assertFalse(oldCompactLine + "\n" in rules + "\n")
            assertFalse("{LANGUAGE" in rules)
        }
    }

    @Test
    fun theOnDeviceModelGetsTheLanguageWithItsToolText() = runTest {
        val gen = CapturingGenerator()
        val brain = TextProtocolBrain(gen)
        brain.call(PromptBuilder(brain.profile, PilotConfig("own"), language = korean).step(TaskState("hello", emptyList()), emptyList(), emptyList()))
        val system = gen.requests.single().system
        assertTrue(system.startsWith(SystemPrompt.rules(CoordinateConvention.BOX_1000, compact = true, language = korean)))
        assertTrue(compactLine(korean) in system)
        assertTrue("# Reply format" in system)
    }

    @Test
    fun withoutALanguageTheRulesAreTheOldOnes() {
        for ((c, compact, home) in combos()) {
            val rules = SystemPrompt.rules(c, compact, home, language = null)
            assertEquals(SystemPrompt.rules(c, compact, home), rules)
            assertTrue(rules.endsWith(if (compact) "\n" + oldCompactLine else "\n\n" + oldSection), "$c $compact $home")
            assertFalse("{LANGUAGE" in rules)
        }
    }

    @Test
    fun onlyTheLanguageRuleChanges() {
        for ((c, compact, home) in combos()) {
            val old = SystemPrompt.rules(c, compact, home)
            for (language in listOf(korean, english)) {
                val expected = if (compact) old.replace(oldCompactLine, compactLine(language)) else old.replace(oldSection, section(language))
                assertEquals(expected, SystemPrompt.rules(c, compact, home, language), "$c $compact $home $language")
            }
        }
    }

    @Test
    fun theLanguageIsReadWhenARunStartsAndKeptForIt() = runTest {
        val h = Harness(this)
        h.language = english
        h.brain.then { _ ->
            // The phone's language changes while the model chooses: not in this run.
            h.language = korean
            actions(openApp("Maps"))
        }.thenActions(askCall("Which one?"))
        h.ui.answer = { "the first" }
        h.brain.then { _ -> BrainResult.Failed(BrainFailure.NETWORK, null) } // pauses the run
        h.brain.thenActions(finishCall())
        h.pilot.send("지도 열어줘")
        h.settle()
        assertTrue(h.pilot.state.value is PilotState.Paused)
        h.pilot.continueTask()
        h.settle()
        val steps = h.brain.steps
        assertEquals(4, steps.size)
        assertTrue(steps.take(3).all { it.system == SystemPrompt.rules(CoordinateConvention.PIXELS, language = english) }, "fixed for the run it started in")
        assertEquals(SystemPrompt.rules(CoordinateConvention.PIXELS, language = korean), steps[3].system, "the continue's run reads it again")
        assertEquals(listOf("language: $english", "language: $korean"), h.traces.filter { it.startsWith("language: ") })
    }

    @Test
    fun aRestoredTaskUsesTheLanguageAtItsContinue() = runTest {
        val before = Harness(this)
        before.language = korean
        before.brain.thenActions(openApp("Maps")).then { _ -> BrainResult.Failed(BrainFailure.NETWORK, null) }
        before.pilot.send("open maps")
        before.settle()
        val saved = before.store.saved!!

        val after = Harness(this, store = FakeStore().apply { this.saved = TaskSnapshot.decode(saved.encode()) })
        after.language = english
        after.brain.thenActions(finishCall())
        after.pilot.restore()
        after.settle()
        after.pilot.continueTask()
        after.settle()
        assertEquals(SystemPrompt.rules(CoordinateConvention.PIXELS, language = english), after.brain.steps.single().system)
        assertEquals(listOf("language: $english"), after.traces.filter { it.startsWith("language: ") })
    }

    @Test
    fun anUnknownOrBlankLanguageFallsBackAndIsTracedSo() = runTest {
        for (language in listOf(null, "", "  ")) {
            val h = Harness(this)
            h.language = language
            h.brain.thenActions(replyCall("hi"))
            h.pilot.send("hello")
            h.settle()
            assertEquals(SystemPrompt.rules(CoordinateConvention.PIXELS), h.brain.steps.single().system)
            assertEquals(listOf("language: not known (the request's)"), h.traces.filter { it.startsWith("language: ") })
            h.pilotScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun aRunTracesTheLanguageOnceBeforeItsSteps() = runTest {
        val h = Harness(this)
        h.language = korean
        h.brain.thenActions(openApp("Maps")).thenActions(finishCall())
        h.pilot.send("open maps")
        h.settle()
        assertEquals("language: $korean", h.traces.first())
        assertEquals(1, h.traces.count { it.startsWith("language: ") })
    }

    private class CapturingGenerator : TextGenerator {
        val requests = mutableListOf<TextRequest>()
        override suspend fun generate(request: TextRequest): TextResult {
            requests += request
            return TextResult.Answer("""{"action": "reply", "text": "hi"}""")
        }
    }
}
