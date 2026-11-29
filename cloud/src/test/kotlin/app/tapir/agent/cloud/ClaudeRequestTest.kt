package app.tapir.agent.cloud

import app.tapir.agent.cloud.Fixtures.canonical
import app.tapir.agent.cloud.claude.ClaudeModels
import app.tapir.agent.cloud.claude.ClaudeRequestBuilder
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ClaudeRequestTest {

    private val doneStream = FakeServer.sse(
        FakeServer.events(
            "message_start" to """{"type":"message_start","message":{"model":"claude-opus-5-5","usage":{"input_tokens":1,"output_tokens":1}}}""",
            "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}""",
            "message_stop" to """{"type":"message_stop"}""",
        ),
    )

    @Test
    fun goldenBodyAndHeaders() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(doneStream)
            val result = server.claude().generate(Fixtures.request(reasoning = "high"))
            assertIs<CloudResult.Ok<CloudReply>>(result)
            val req = server.requests.single()
            assertEquals("POST", req.method)
            assertEquals("/v1/messages", req.path)
            assertEquals("Bearer ${FakeServer.TEST_KEY}", req.headers["authorization"])
            assertEquals("2026-10-21", req.headers["anthropic-version"])
            assertEquals(null, req.headers["x-api-key"])
            assertEquals(null, req.headers["anthropic-beta"])
            val golden = """
            {
              "model": "claude-opus-5-5",
              "max_tokens": 4096,
              "stream": true,
              "tools": [{
                "name": "tap",
                "description": "Tap the screen at a point.",
                "input_schema": {"type":"object","properties":{"x":{"type":"integer"},"y":{"type":"integer"}},"required":["x","y"],"additionalProperties":false},
                "strict": true
              }],
              "tool_choice": {"type": "auto"},
              "system": [{"type": "text", "text": "You operate a phone."}],
              "thinking": {"type": "adaptive", "display": "summarized"},
              "output_config": {"effort": "high"},
              "messages": [{
                "role": "user",
                "content": [
                  {"type": "text", "text": "Goal: open settings.", "cache_control": {"type": "ephemeral"}},
                  {"type": "text", "text": "Step 3. Previous screen, then current screen:"},
                  {"type": "image", "source": {"type": "base64", "media_type": "image/png", "data": "AQID"}},
                  {"type": "image", "source": {"type": "base64", "media_type": "image/jpeg", "data": "BAUG"}}
                ]
              }]
            }
            """
            assertEquals(canonical(golden), req.body)
        }
    }

    @Test
    fun withoutMarkerTheBreakpointIsOnTheSystemBlock() {
        val request = Fixtures.request().let { r ->
            r.copy(turns = listOf(Turn(Role.User, listOf(Part.Text("Goal"), Fixtures.PNG))))
        }
        val body = ClaudeRequestBuilder.build("claude-opus-5-5", request, ClaudeModels.traits("claude-opus-5-5"), false).toString()
        assertEquals(1, Regex("cache_control").findAll(body).count())
        assertTrue(body.contains(""""system":[{"type":"text","text":"You operate a phone.","cache_control":{"type":"ephemeral"}}]"""))
        // Nothing volatile precedes the breakpoint: tools and system render before messages.
        assertTrue(body.indexOf("cache_control") < body.indexOf("\"messages\""))
    }

    @Test
    fun cachingCanBeDisabledAndNoOutputConfigByDefault() {
        val body = ClaudeRequestBuilder.build(
            "claude-opus-5-5", Fixtures.request().copy(promptCaching = false), ClaudeModels.traits("claude-opus-5-5"), false,
        ).toString()
        assertFalse(body.contains("cache_control"))
        assertFalse(body.contains("output_config"))
    }

    @Test
    fun thinkingFollowsTheModel() {
        val r = Fixtures.simple()
        val opus46 = ClaudeRequestBuilder.build("claude-opus-4-6", r, ClaudeModels.traits("claude-opus-4-6"), false).toString()
        assertTrue(opus46.contains(""""thinking":{"type":"adaptive"}"""))
        val haiku45 = ClaudeRequestBuilder.build("claude-haiku-4-5", r, ClaudeModels.traits("claude-haiku-4-5"), false).toString()
        assertFalse(haiku45.contains("thinking"))
    }

    @Test
    fun refusalFallbackIsOptIn() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(doneStream)
            server.claude(fallback = true).generate(Fixtures.simple())
            val req = server.requests.single()
            assertEquals("server-side-fallback-2026-07-01", req.headers["anthropic-beta"])
            assertTrue(req.body.contains(""""fallbacks":"default""""))
        }
    }

    @Test
    fun localValidation() = runBlocking<Unit> {
        FakeServer().use { server ->
            val client = server.claude()
            val badReasoning = client.generate(Fixtures.simple().copy(reasoning = "off"))
            assertIs<CloudError.BadRequest>((badReasoning as CloudResult.Err).error)
            val imageFirst = Fixtures.simple().copy(
                turns = listOf(Turn(Role.User, listOf(Fixtures.PNG, Part.Text("x", endsStablePrefix = true)))),
            )
            assertIs<CloudError.BadRequest>((client.generate(imageFirst) as CloudResult.Err).error)
            val noKey = server.claude(key = " ").generate(Fixtures.simple())
            assertIs<CloudError.InvalidKey>((noKey as CloudResult.Err).error)
            assertEquals(0, server.requests.size)
        }
    }
}
