package app.tapir.agent.cloud

import app.tapir.agent.cloud.Fixtures.canonical
import app.tapir.agent.cloud.FakeServer.Companion.json
import app.tapir.agent.cloud.FakeServer.Companion.sse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenAiTest {

    private fun chunks(vararg data: String) = data.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"

    private val doneStream = sse(
        chunks(
            """{"choices":[{"index":0,"delta":{"role":"assistant","content":"ok"},"finish_reason":null}]}""",
            """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
        ),
    )

    private fun ok(result: CloudResult<CloudReply>): CloudReply {
        assertIs<CloudResult.Ok<CloudReply>>(result, "expected Ok, got $result")
        return result.value
    }

    @Test
    fun goldenBodyAndHeaders() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(doneStream)
            ok(server.openAi().generate(Fixtures.request(reasoning = "low")))
            val req = server.requests.single()
            assertEquals("/v1/chat/completions", req.path)
            assertEquals("Bearer ${FakeServer.TEST_KEY}", req.headers["authorization"])
            assertNull(req.headers["x-api-key"])
            val golden = """
            {
              "model": "gpt-test",
              "messages": [
                {"role": "system", "content": "You operate a phone."},
                {"role": "user", "content": [
                  {"type": "text", "text": "Goal: open settings."},
                  {"type": "text", "text": "Step 3. Previous screen, then current screen:"},
                  {"type": "image_url", "image_url": {"url": "data:image/png;base64,AQID"}},
                  {"type": "image_url", "image_url": {"url": "data:image/jpeg;base64,BAUG"}}
                ]}
              ],
              "tools": [{"type": "function", "function": {
                "name": "tap",
                "description": "Tap the screen at a point.",
                "parameters": {"type":"object","properties":{"x":{"type":"integer"},"y":{"type":"integer"}},"required":["x","y"],"additionalProperties":false}
              }}],
              "stream": true,
              "stream_options": {"include_usage": true},
              "max_completion_tokens": 4096,
              "reasoning_effort": "low"
            }
            """
            assertEquals(canonical(golden), req.body)
        }
    }

    @Test
    fun keylessServerGetsNoAuthHeader() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(doneStream)
            ok(server.openAi(key = "").generate(Fixtures.simple()))
            assertNull(server.requests.single().headers["authorization"])
            assertTrue(server.requests.single().body.contains(""""content":"Hi""""))
        }
    }

    @Test
    fun toolCallFragmentsReasoningAndUsage() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                sse(
                    chunks(
                        """{"model":"gpt-test-1","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"Look for "},"finish_reason":null}]}""",
                        """{"choices":[{"index":0,"delta":{"reasoning":"the gear."}}]}""",
                        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_a","type":"function","function":{"name":"tap","arguments":""}}]}}]}""",
                        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"x\":"}}]}}]}""",
                        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"500,\"y\":20}"}}]}}]}""",
                        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"call_b","function":{"name":"tap","arguments":"{}"}}]}}]}""",
                        """{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
                        """{"choices":[],"usage":{"prompt_tokens":1000,"completion_tokens":50,"total_tokens":1050,"prompt_tokens_details":{"cached_tokens":800}}}""",
                    ),
                ),
            )
            val events = mutableListOf<CloudEvent>()
            val reply = ok(server.openAi().generate(Fixtures.request()) { events += it })
            assertEquals("Look for the gear.", reply.thought)
            assertEquals("", reply.answer)
            assertEquals(StopReason.ToolUse, reply.stopReason)
            assertEquals("gpt-test-1", reply.model)
            assertEquals(listOf("call_a", "call_b"), reply.toolCalls.map { it.id })
            assertEquals(JsonPrimitive(500), reply.toolCalls[0].arguments["x"])
            assertTrue(reply.toolCalls[1].arguments.isEmpty())
            assertEquals(Usage(200, 50, 800, 0), reply.usage)
            assertTrue(CloudEvent.ToolCallStarted("call_a", "tap") in events)
        }
    }

    @Test
    fun toleratesMissingUsageIndexAndDone() = runBlocking<Unit> {
        FakeServer().use { server ->
            // No usage, no [DONE], tool call without index, finish_reason "stop" with a tool call.
            server.enqueue(
                sse(
                    "data: " + """{"choices":[{"delta":{"tool_calls":[{"id":"x1","function":{"name":"tap","arguments":{"x":1,"y":2}}}]}}]}""" + "\n\n" +
                        "data: " + """{"choices":[{"delta":{},"finish_reason":"stop"}]}""" + "\n\n",
                ),
            )
            val reply = ok(server.openAi().generate(Fixtures.simple()))
            assertNull(reply.usage)
            assertEquals(StopReason.ToolUse, reply.stopReason)
            assertEquals(JsonPrimitive(1), reply.toolCalls.single().arguments["x"])
        }
    }

    @Test
    fun refusalAndContentFilter() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                sse(chunks("""{"choices":[{"delta":{"refusal":"I can't help with that."},"finish_reason":"stop"}]}""")),
                sse(chunks("""{"choices":[{"delta":{},"finish_reason":"content_filter"}]}""")),
            )
            val client = server.openAi()
            assertEquals(StopReason.Refusal(null, "I can't help with that."), ok(client.generate(Fixtures.simple())).stopReason)
            assertEquals(StopReason.Refusal("content_filter", null), ok(client.generate(Fixtures.simple())).stopReason)
        }
    }

    @Test
    fun nonStreamedCompletionIsAccepted() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                json(
                    200,
                    """{"choices":[{"index":0,"message":{"role":"assistant","content":"Hello"},"finish_reason":"length"}],"usage":{"prompt_tokens":5,"completion_tokens":7}}""",
                ),
            )
            val reply = ok(server.openAi().generate(Fixtures.simple()))
            assertEquals("Hello", reply.answer)
            assertEquals(StopReason.MaxTokens, reply.stopReason)
            assertEquals(Usage(5, 7, 0, 0), reply.usage)
        }
    }

    @Test
    fun maxTokensParameterFallbackIsLearned() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                json(400, """{"error":{"message":"Unrecognized request argument supplied: max_completion_tokens","type":"invalid_request_error","param":null,"code":null}}"""),
                doneStream,
            )
            val client = server.openAi()
            ok(client.generate(Fixtures.simple()))
            ok(client.generate(Fixtures.simple()))
            val bodies = server.requests.map { it.body }
            assertEquals(3, bodies.size)
            assertTrue(bodies[0].contains("\"max_completion_tokens\":64"))
            assertTrue(bodies[1].contains("\"max_tokens\":64") && !bodies[1].contains("max_completion_tokens"))
            assertTrue(bodies[2].contains("\"max_tokens\":64"), "dialect is remembered")
        }
        FakeServer().use { server ->
            server.enqueue(
                json(400, """{"error":{"message":"Unrecognized request argument supplied: max_completion_tokens"}}"""),
                json(400, """{"error":{"message":"Unsupported parameter: 'max_tokens' is not supported with this model. Use 'max_completion_tokens' instead.","param":"max_tokens","code":"unsupported_parameter"}}"""),
                json(400, """{"error":{"message":"still bad"}}"""),
            )
            // Swaps at most twice, then reports the provider's error.
            val error = assertIs<CloudResult.Err>(server.openAi().generate(Fixtures.simple())).error
            assertIs<CloudError.BadRequest>(error)
            assertEquals(3, server.requests.size)
        }
    }

    @Test
    fun streamOptionsFallback() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(json(400, """{"error":"Unknown field: stream_options"}"""), doneStream)
            ok(server.openAi().generate(Fixtures.simple()))
            assertTrue(server.requests[0].body.contains("stream_options"))
            assertFalse(server.requests[1].body.contains("stream_options"))
        }
    }

    @Test
    fun malformedChunkIsATypedError() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(sse("data: {\"choices\": [\n\n"))
            assertIs<CloudError.MalformedResponse>(assertIs<CloudResult.Err>(server.openAi().generate(Fixtures.simple())).error)
        }
    }

    @Test
    fun aToolCallWithBrokenArgumentsIsPassedOnWithTheProblem() = runBlocking<Unit> {
        for (broken in listOf("{oops", "{\\\"x\\\": 5", "[1, 2]")) {
            FakeServer().use { server ->
                server.enqueue(sse(chunks("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c","function":{"name":"tap","arguments":"$broken"}}]},"finish_reason":"tool_calls"}]}""")))
                val reply = ok(server.openAi().generate(Fixtures.simple()))
                val call = reply.toolCalls.single()
                assertEquals("tap", call.name)
                assertTrue(call.arguments.isEmpty())
                assertEquals(app.tapir.agent.cloud.internal.Failures.BAD_TOOL_ARGUMENTS, call.argumentsProblem, broken)
                assertEquals(StopReason.ToolUse, reply.stopReason)
            }
        }
    }

    @Test
    fun errorChunkMidStream() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(sse(chunks("""{"error":{"message":"Rate limit reached","type":"rate_limit_error"}}""")), doneStream)
            ok(server.openAi().generate(Fixtures.simple()))
            assertEquals(2, server.requests.size)
        }
    }

    @Test
    fun openAiPresetRequiresAKeyAndUsesOpenAiDefaults() = runBlocking<Unit> {
        FakeServer().use { server ->
            val noKey = server.openAiPreset(key = "")
            assertIs<CloudError.InvalidKey>(assertIs<CloudResult.Err>(noKey.generate(Fixtures.simple())).error)
            assertIs<CloudError.InvalidKey>(assertIs<CloudResult.Err>(noKey.listModels()).error)
            assertEquals(0, server.requests.size)
            server.enqueue(doneStream)
            val client = server.openAiPreset()
            ok(client.generate(Fixtures.simple()))
            val req = server.requests.single()
            assertEquals("/v1/chat/completions", req.path)
            assertEquals("Bearer ${FakeServer.TEST_KEY}", req.headers["authorization"])
            assertTrue(req.body.contains("\"max_completion_tokens\":64"))
            assertEquals("medium", client.describe("gpt-test").defaultReasoningId)
            assertNull(server.openAi().describe("gpt-test").defaultReasoningId)
        }
    }
}
