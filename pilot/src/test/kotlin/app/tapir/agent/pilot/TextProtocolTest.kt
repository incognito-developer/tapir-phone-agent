package app.tapir.agent.pilot

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TextProtocolTest {
    private val tools = Tools.specs(CoordinateConvention.BOX_1000)
    private val known = tools.map { it.name }.toSet()

    private fun parse(text: String) = ToolText.parse(text, known)

    @Test
    fun renderingIsDeterministicAndCompact() {
        val a = ToolText.render(tools)
        assertEquals(a, ToolText.render(Tools.specs(CoordinateConvention.BOX_1000)))
        for (t in tools) assertTrue("- ${t.name} {" in a, t.name)
        assertTrue("- tap {\"box\": [ymin, xmin, ymax, xmax]}: Tap an element on the screen." in a)
        assertTrue("\"direction\": \"up\"|\"down\"|\"left\"|\"right\"" in a)
        assertTrue("\"intent\"" !in a.substringAfter("Actions:").substringBefore("Example:"), "common fields are described once")
        assertTrue(
            "Example: {\"action\": \"tap\", \"box\": [400, 80, 470, 920], \"intent\": \"Open the search field\", " +
                "\"previous_outcome\": \"none\", \"risky\": false, \"memo\": []}" in a,
        )
        assertTrue(a.length < 2_600, "compact: ${a.length} chars")
    }

    @Test
    fun plainObject() {
        val c = parse("""{"action": "tap", "box": [1, 2, 3, 4], "intent": "x"}""").single()
        assertEquals("tap", c.name)
        assertEquals(setOf("box", "intent"), c.arguments.keys)
    }

    @Test
    fun codeFenceAndProseAround() {
        val text = "Sure! I'll go back.\n```json\n{\"action\": \"back\", \"intent\": \"Go back\"}\n```\nHope that helps {really}."
        assertEquals("back", parse(text).single().name)
    }

    @Test
    fun singleQuotesTrailingCommasBareWordsAndPythonLiterals() {
        val c = parse("{'action': 'finish', 'success': True, 'summary': 'It\\'s done', intent: done, 'memo': ['a',],}").single()
        assertEquals("finish", c.name)
        assertEquals("true", c.arguments["success"]!!.jsonPrimitive.content)
        assertEquals("It's done", c.arguments["summary"]!!.jsonPrimitive.content)
        assertEquals("done", c.arguments["intent"]!!.jsonPrimitive.content)
    }

    @Test
    fun bareArrayIsABatch() {
        val calls = parse("""[{"action":"tap","box":[1,1,2,2]}, {"action":"tap","box":[3,3,4,4]},]""")
        assertEquals(listOf("tap", "tap"), calls.map { it.name })
        assertEquals(listOf("text-1", "text-2"), calls.map { it.id })
        assertEquals(4, parse(List(4) { """{"action":"back"}""" }.joinToString(",", "[", "]")).size, "the loop rejects >3 itself")
    }

    @Test
    fun otherCommonShapes() {
        assertEquals("open_app", parse("""{"name": "open_app", "arguments": {"app": "Maps"}, "intent": "Open"}""").single().name)
        val nested = parse("""{"tool": "wait", "args": {"seconds": 2}, "intent": "w"}""").single()
        assertEquals(setOf("seconds", "intent"), nested.arguments.keys)
        assertEquals("home", parse("""{"home": {"intent": "Home"}}""").single().name)
        assertEquals(2, parse("""{"actions": [{"action": "back"}, {"action": "home"}]}""").size)
        assertEquals("tap", parse("""{"action": "TAP", "box": [1,1,2,2]}""").single().name)
    }

    @Test
    fun unparsableBecomesNoToolCall() {
        assertTrue(parse("I think I should tap the search bar.").isEmpty())
        assertTrue(parse("""{"action": "fly"}""").isEmpty())
        assertTrue(parse("""{"action": "tap", "box": [1, 2""").isEmpty())
        assertTrue(parse("""[{"action": "back"}, "and then"]""").isEmpty(), "a batch with a stray entry is not trusted")
        assertTrue(parse("{}").isEmpty())
    }

    @Test
    fun skipsBracesInProseBeforeTheAction() {
        val calls = parse("""Options: {a, b}. [1] Answer: {"action": "back", "intent": "b"}""")
        assertEquals("back", calls.single().name)
    }

    private class FakeGenerator(vararg answers: String) : TextGenerator {
        val requests = mutableListOf<TextRequest>()
        private val queue = ArrayDeque(answers.toList())
        override suspend fun generate(request: TextRequest): TextResult {
            requests += request
            return TextResult.Answer(queue.removeFirstOrNull() ?: "no more", thought = "thinking", usage = TokenUsage(input = 5))
        }
    }

    @Test
    fun brainWrapsTheGenerator() = runTest {
        val gen = FakeGenerator("""{"action": "reply", "text": "hi"}""")
        val brain = TextProtocolBrain(gen)
        val r = brain.call(PromptBuilder(brain.profile, PilotConfig("own")).step(TaskState("hello", emptyList()), emptyList(), emptyList()))
        r as BrainResult.Reply
        assertEquals(StopReason.TOOL_USE, r.stopReason)
        assertEquals("reply", r.toolCalls.single().name)
        assertEquals("thinking", r.thought)
        val req = gen.requests.single()
        assertTrue(req.thinking)
        assertTrue(req.system.startsWith(SystemPrompt.rules(CoordinateConvention.BOX_1000, compact = true)))
        assertTrue("# Reply format" in req.system)
    }

    @Test
    fun summaryCallsGetNoToolInstructions() = runTest {
        val gen = FakeGenerator("Steps 1-3: opened Maps.")
        val brain = TextProtocolBrain(gen, thinking = false)
        val r = brain.call(PromptBuilder(brain.profile, PilotConfig("own")).summary(null, listOf("1. a")))
        r as BrainResult.Reply
        assertEquals("Steps 1-3: opened Maps.", r.answer)
        assertEquals(SystemPrompt.SUMMARY_RULES, gen.requests.single().system)
        assertEquals(false, gen.requests.single().thinking)
    }

    @Test
    fun onDeviceLoopUsesBoxesCurrentScreenFirstAndRetriesUnparsableText() = runTest {
        val gen = FakeGenerator(
            """{"action": "open_app", "app": "Maps", "intent": "지도 열기", "previous_outcome": "none", "risky": false}""",
            "I would tap the search box now.",
            """```json
            {"action": "tap", "box": [100, 0, 200, 1000], "intent": "검색창", "previous_outcome": "success", "risky": false}
            ```""",
            """{"action": "finish", "success": true, "summary": "완료", "intent": "끝", "previous_outcome": "success"}""",
        )
        val h = Harness(this, brain = FakeBrain())
        val pilot = Pilot(TextProtocolBrain(gen), h.device, h.ui, h.policy, h.store, PilotConfig(Harness.OWN), h.pilotScope)
        pilot.send("지도 열고 검색창 눌러줘")
        h.settle()
        assertEquals(listOf("open com.example.maps", "tap 540,360"), h.device.actions)
        assertEquals(PilotState.Finished("완료", true), pilot.state.value)
        val retry = gen.requests[2]
        assertTrue(TaskRunner.NO_TOOL_CALL in retry.parts.filterIsInstance<Part.Text>().joinToString("\n") { it.text })
        // Current screenshot first, then the earlier one.
        val labels = gen.requests[3].parts.filterIsInstance<Part.Text>().map { it.text }.filter { "screenshot" in it && it.endsWith(":") }
        assertEquals(listOf("Current screenshot:", "Earlier screenshot, taken before step 2:"), labels)
    }
}
