package app.tapir.agent.brain

import app.tapir.agent.cloud.CloudClient
import app.tapir.agent.cloud.CloudRequest
import app.tapir.agent.cloud.CloudResult
import app.tapir.agent.cloud.ProviderConfig
import app.tapir.agent.pilot.AppAccess
import app.tapir.agent.pilot.AppLevel
import app.tapir.agent.pilot.AppPolicy
import app.tapir.agent.pilot.AppRef
import app.tapir.agent.pilot.Brain
import app.tapir.agent.pilot.BrainFailure
import app.tapir.agent.pilot.BrainRequest
import app.tapir.agent.pilot.BrainResult
import app.tapir.agent.pilot.Capture
import app.tapir.agent.pilot.ConfirmRequest
import app.tapir.agent.pilot.Device
import app.tapir.agent.pilot.DeviceResult
import app.tapir.agent.pilot.HandBack
import app.tapir.agent.pilot.HandOverRequest
import app.tapir.agent.pilot.HistoryEntry
import app.tapir.agent.pilot.LaunchableApp
import app.tapir.agent.pilot.PauseReason
import app.tapir.agent.pilot.Pilot
import app.tapir.agent.pilot.PilotConfig
import app.tapir.agent.pilot.ScreenSize
import app.tapir.agent.pilot.Screenshot
import app.tapir.agent.pilot.StopReason
import app.tapir.agent.pilot.TaskCard
import app.tapir.agent.pilot.TaskSnapshot
import app.tapir.agent.pilot.TaskStore
import app.tapir.agent.pilot.TaskUi
import app.tapir.agent.pilot.TokenUsage
import app.tapir.agent.pilot.ToolCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The exact Messages API bodies the app sends to Claude: the real pilot (PromptBuilder) makes the
 * requests, [CloudMapping.request] maps them and the real `ClaudeRequestBuilder` (internal to
 * `:cloud`, reached by reflection) serialises them. Checked against the Messages API reference:
 * no sampling parameters, max_tokens within the model's limit, no strict tools, schemas that would
 * still pass strict mode (every object
 * closed and fully required, no numeric/length constraints), non-empty content with no empty text
 * block, one cache breakpoint before any image, and base64 images of an accepted type.
 */
class ClaudeFirstRequestTest {
    private val model = "claude-opus-5-5"
    private val client: CloudClient = (CloudClient.create(ProviderConfig.Claude("sk-test-not-a-real-key", model)) as CloudResult.Ok).value

    // What SelectedBrain does without a model listing: the client's own description.
    private val info = client.describe(model)

    @Test
    fun theFirstStepsAndTheSummaryAreValidMessagesRequests() = runTest {
        val brain = CapturingBrain(CloudMapping.profileFor(info))
        val store = MemoryStore(listOf(HistoryEntry(HistoryEntry.Kind.USER, "Hi"), HistoryEntry(HistoryEntry.Kind.AGENT, "Hello!")))
        val job = Job()
        val pilot = Pilot(
            brain, StubDevice(), StubUi(), AllowAll, store,
            // "step" marks step calls, as TapirApp does; a tiny log budget forces a summary call.
            PilotConfig(ownPackageName = "app.tapir.agent", reasoning = "step", logBudgetChars = 1, keepRecentLogLines = 1),
            CoroutineScope(StandardTestDispatcher(testScheduler) + job),
        )
        pilot.restore()
        advanceUntilIdle()
        pilot.send("Find a cafe near me in Maps")
        advanceUntilIdle()
        job.cancel()

        val steps = brain.requests.filter { it.tools.isNotEmpty() }
        val summaries = brain.requests.filter { it.tools.isEmpty() }
        assertEquals(3, steps.size, "requests: ${brain.requests.size}")
        assertEquals(1, summaries.size)

        val first = body(steps[0], step = true)
        // The restored conversation goes in as text of the one user turn, not as extra turns.
        val messages = first.getValue("messages").jsonArray
        assertEquals(1, messages.size)
        assertEquals("user", messages[0].jsonObject.str("role"))
        assertTrue(first.toString().contains("Earlier conversation"))
        checkStep(first)

        val withImages = body(steps[1], step = true)
        checkStep(withImages)
        val images = blocks(withImages).filter { it.str("type") == "image" }
        assertEquals(1, images.size)
        val source = images[0].getValue("source").jsonObject
        assertEquals("base64", source.str("type"))
        assertEquals("image/png", source.str("media_type"))
        assertTrue(Base64.getDecoder().decode(source.str("data")).contentEquals(PNG))

        checkStep(body(steps[2], step = true))

        val summary = body(summaries[0], step = false)
        checkCommon(summary)
        assertFalse("tools" in summary || "tool_choice" in summary || "output_config" in summary, summary.toString())
        assertEquals(1_024, summary.getValue("max_tokens").jsonPrimitive.int)
    }

    private fun body(r: BrainRequest, step: Boolean): JsonObject {
        assertEquals(step, r.reasoning != null)
        val cloud = CloudMapping.request(r, info.defaultReasoningId, info, raiseOutputForReasoning = true)
        return build(cloud)
    }

    private fun checkStep(b: JsonObject) {
        checkCommon(b)
        assertEquals(CloudBrain.REASONING_OUTPUT_TOKENS, b.getValue("max_tokens").jsonPrimitive.int)
        assertEquals("auto", b.getValue("tool_choice").jsonObject.str("type"))
        assertEquals(info.defaultReasoningId, b.getValue("output_config").jsonObject.str("effort"))
        assertTrue(b.getValue("output_config").jsonObject.str("effort") in listOf("low", "medium", "high", "xhigh", "max"))
        val tools = b.getValue("tools").jsonArray.map { it.jsonObject }
        assertEquals(tools.size, tools.map { it.str("name") }.toSet().size)
        // 17 tools since the text edits; press_enter and select_all take only the common screen fields (like back).
        assertEquals(17, tools.size)
        fun props(name: String) = tools.single { it.str("name") == name }.getValue("input_schema").jsonObject.getValue("properties").jsonObject.keys
        assertEquals(props("back"), props("press_enter"))
        assertEquals(props("back"), props("select_all"))
        assertTrue("intent" in props("press_enter") && "risky" in props("press_enter"))
        for (t in tools) {
            assertTrue(Regex("^[a-zA-Z0-9_-]{1,64}$").matches(t.str("name")), t.str("name"))
            assertTrue(t.str("description").isNotBlank())
            // Strict tool use is off: Claude refused the 12 strict tools ("compiled grammar is too large").
            assertNull(t["strict"], "${t.str("name")} must not be strict")
            val schema = t.getValue("input_schema").jsonObject
            assertEquals("object", schema.str("type"))
            checkStrictSchema(t.str("name"), schema)
        }
        // The one cache breakpoint ends the stable prefix, before the screenshots.
        val content = blocks(b)
        val marked = content.indexOfFirst { "cache_control" in it }
        assertTrue(marked >= 0)
        assertTrue(content.take(marked).none { it.str("type") == "image" })
    }

    private fun checkCommon(b: JsonObject) {
        assertEquals(model, b.str("model"))
        assertTrue(b.getValue("stream").jsonPrimitive.boolean)
        for (removed in listOf("temperature", "top_p", "top_k", "fallbacks", "budget_tokens")) assertNull(b[removed], removed)
        val maxTokens = b.getValue("max_tokens").jsonPrimitive.int
        assertTrue(maxTokens in 1..128_000, "max_tokens $maxTokens")
        // Opus 5.5: adaptive thinking only, summaries on request.
        val thinking = b.getValue("thinking").jsonObject
        assertEquals("adaptive", thinking.str("type"))
        assertEquals("summarized", thinking.str("display"))
        assertTrue(b.getValue("system").jsonArray.all { it.jsonObject.str("type") == "text" && it.jsonObject.str("text").isNotEmpty() })
        val messages = b.getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals("user", messages.first().str("role"))
        assertEquals("user", messages.last().str("role"))
        for (m in messages) {
            val content = m.getValue("content").jsonArray.map { it.jsonObject }
            assertTrue(content.isNotEmpty(), "empty content")
            for (c in content) {
                assertTrue(c.str("type") in listOf("text", "image"))
                if (c.str("type") == "text") assertTrue(c.str("text").isNotEmpty(), "empty text block")
            }
        }
        // At most four breakpoints are allowed; Tapir places exactly one.
        assertEquals(1, Regex("\"cache_control\"").findAll(b.toString()).count(), b.toString().take(400))
    }

    /** Strict tool use: every object closed and fully required; no unsupported keywords. */
    private fun checkStrictSchema(path: String, schema: JsonObject) {
        for (k in listOf("minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum", "multipleOf", "minLength", "maxLength", "minItems", "maxItems", "uniqueItems")) {
            assertNull(schema[k], "$path uses $k")
        }
        when (schema["type"]?.jsonPrimitive?.content) {
            "object" -> {
                assertEquals(JsonPrimitive(false), schema["additionalProperties"], "$path must set additionalProperties: false")
                val props = schema.getValue("properties").jsonObject
                assertEquals(props.keys, schema.getValue("required").jsonArray.map { it.jsonPrimitive.content }.toSet(), path)
                for ((name, p) in props) checkStrictSchema("$path.$name", p.jsonObject)
            }
            "array" -> checkStrictSchema("$path[]", schema.getValue("items").jsonObject)
            "string", "number", "integer", "boolean" -> Unit
            else -> throw AssertionError("$path has type ${schema["type"]}")
        }
    }

    private fun blocks(b: JsonObject) = b.getValue("messages").jsonArray.flatMap { it.jsonObject.getValue("content").jsonArray.map(JsonElement::jsonObject) }

    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

    /** `ClaudeRequestBuilder.build` with the built-in traits, as the client calls it. */
    private fun build(request: CloudRequest): JsonObject {
        val models = Class.forName("app.tapir.agent.cloud.claude.ClaudeModels")
        val traitsClass = Class.forName("app.tapir.agent.cloud.claude.ClaudeTraits")
        val traits = models.getMethod("traits", String::class.java).invoke(models.getField("INSTANCE").get(null), model)
        val builder = Class.forName("app.tapir.agent.cloud.claude.ClaudeRequestBuilder")
        val build = builder.getMethod("build", String::class.java, CloudRequest::class.java, traitsClass, Boolean::class.javaPrimitiveType)
        return build.invoke(builder.getField("INSTANCE").get(null), model, request, traits, false) as JsonObject
    }

    private class CapturingBrain(override val profile: app.tapir.agent.pilot.BrainProfile) : Brain {
        val requests = mutableListOf<BrainRequest>()
        private var steps = 0
        override suspend fun call(request: BrainRequest): BrainResult {
            requests += request
            val usage = TokenUsage(input = 100, output = 10)
            if (request.tools.isEmpty()) return BrainResult.Reply("", "Opened Maps and tapped the search box.", emptyList(), usage, StopReason.END_TURN)
            val call = when (steps++) {
                0 -> ToolCall("c0", "open_app", args("app" to "Maps", "intent" to "Open Maps"))
                1 -> ToolCall("c1", "tap", args("x" to 540, "y" to 1200, "intent" to "Tap the search box"))
                else -> return BrainResult.Failed(BrainFailure.BAD_REQUEST, "done capturing")
            }
            return BrainResult.Reply("", "", listOf(call), usage, StopReason.TOOL_USE)
        }

        private fun args(vararg pairs: Pair<String, Any>) = JsonObject(
            pairs.associate { (k, v) -> k to if (v is Number) JsonPrimitive(v) else JsonPrimitive(v.toString()) },
        )
    }

    private class StubDevice : Device {
        private var foreground: String? = "com.example.launcher"
        override val userInControl = MutableStateFlow(false)
        override suspend fun screenSize() = ScreenSize(1080, 2400)
        override suspend fun capture(): Capture = Capture.Frame(Screenshot(PNG, "image/png", 1080, 2400))
        override suspend fun tap(x: Float, y: Float) = DeviceResult.Done
        override suspend fun longPress(x: Float, y: Float) = DeviceResult.Done
        override suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long) = DeviceResult.Done
        override suspend fun typeText(text: String, replace: Boolean) = DeviceResult.Done
        override suspend fun back() = DeviceResult.Done
        override suspend fun pressEnter() = DeviceResult.Done
        override suspend fun home() = DeviceResult.Done
        override suspend fun openApp(packageName: String) = DeviceResult.Done.also { foreground = packageName }
        override suspend fun launchableApps() = listOf(LaunchableApp("com.example.maps", "Maps"))
        override suspend fun foregroundApp() = foreground
    }

    private class StubUi : TaskUi {
        override fun say(text: String) = Unit
        override fun startTask(title: String) = object : TaskCard {
            override fun step(text: String) = Unit
            override fun finish(success: Boolean) = Unit
        }
        override suspend fun ask(question: String, choices: List<String>) = "yes"
        override suspend fun confirm(request: ConfirmRequest) = app.tapir.agent.pilot.ConfirmReply.APPROVED
        override suspend fun askAppAccess(app: AppRef) = AppAccess.ONCE
        override suspend fun handOver(request: HandOverRequest) = HandBack.DONE
        override fun paused(reason: PauseReason) = Unit
        override fun showUsage(usage: TokenUsage) = Unit
    }

    private object AllowAll : AppPolicy {
        override suspend fun level(packageName: String) = AppLevel.ALLOWED
        override suspend fun setLevel(packageName: String, level: AppLevel) = Unit
        override suspend fun isFinancial(packageName: String) = false
        override suspend fun isSensitive(packageName: String) = false
    }

    private class MemoryStore(private var conversation: List<HistoryEntry>) : TaskStore {
        private var saved: TaskSnapshot? = null
        override suspend fun save(snapshot: TaskSnapshot) {
            saved = snapshot
        }
        override suspend fun load() = saved
        override suspend fun clear() {
            saved = null
        }
        override suspend fun saveConversation(entries: List<HistoryEntry>) {
            conversation = entries
        }
        override suspend fun loadConversation() = conversation
    }

    private companion object {
        /** A real 1x1 PNG; the screenshot's size is reported separately. */
        val PNG: ByteArray = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==",
        )
    }
}
