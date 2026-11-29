package app.tapir.agent.cloud

import app.tapir.agent.cloud.FakeServer.Companion.events
import app.tapir.agent.cloud.FakeServer.Companion.sse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ClaudeStreamTest {

    private fun ok(result: CloudResult<CloudReply>): CloudReply {
        assertIs<CloudResult.Ok<CloudReply>>(result, "expected Ok, got $result")
        return result.value
    }

    private val start = "message_start" to
        """{"type":"message_start","message":{"id":"msg_1","model":"claude-opus-5-5","usage":{"input_tokens":120,"cache_creation_input_tokens":900,"cache_read_input_tokens":3000,"output_tokens":1}}}"""

    @Test
    fun thinkingTextAndStreamedToolCall() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                sse(
                    events(
                        start,
                        "ping" to """{"type":"ping"}""",
                        "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}""",
                        "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"The settings icon "}}""",
                        "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"is top right."}}""",
                        "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"abc"}}""",
                        "content_block_stop" to """{"type":"content_block_stop","index":0}""",
                        "content_block_start" to """{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
                        "content_block_delta" to """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Tapping it."}}""",
                        "content_block_stop" to """{"type":"content_block_stop","index":1}""",
                        "content_block_start" to """{"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"toolu_1","name":"tap","input":{}}}""",
                        "content_block_delta" to """{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":""}}""",
                        "content_block_delta" to """{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\"x\": 10"}}""",
                        "content_block_delta" to """{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":", \"y\": 20}"}}""",
                        "content_block_stop" to """{"type":"content_block_stop","index":2}""",
                        "content_block_start" to """{"type":"content_block_start","index":3,"content_block":{"type":"future_block"}}""",
                        "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"tool_use","stop_sequence":null},"usage":{"output_tokens":77}}""",
                        "message_stop" to """{"type":"message_stop"}""",
                    ),
                ),
            )
            val events = mutableListOf<CloudEvent>()
            val reply = ok(server.claude().generate(Fixtures.request()) { events += it })
            assertEquals("The settings icon is top right.", reply.thought)
            assertEquals("Tapping it.", reply.answer)
            assertEquals(StopReason.ToolUse, reply.stopReason)
            assertEquals("claude-opus-5-5", reply.model)
            val call = reply.toolCalls.single()
            assertEquals("toolu_1", call.id)
            assertEquals("tap", call.name)
            assertEquals(JsonPrimitive(10), call.arguments["x"])
            assertEquals(JsonPrimitive(20), call.arguments["y"])
            assertEquals(Usage(inputTokens = 120, outputTokens = 77, cacheReadTokens = 3000, cacheWriteTokens = 900), reply.usage)
            assertEquals(
                listOf(
                    CloudEvent.ThoughtDelta("The settings icon "),
                    CloudEvent.ThoughtDelta("is top right."),
                    CloudEvent.AnswerDelta("Tapping it."),
                    CloudEvent.ToolCallStarted("toolu_1", "tap"),
                ),
                events.filter { it !is CloudEvent.UsageSoFar },
            )
            // The input at the start, the output at the end: a cut stream still has the first.
            assertEquals(
                listOf(Usage(120, 1, 3000, 900), Usage(120, 77, 3000, 900)),
                events.filterIsInstance<CloudEvent.UsageSoFar>().map { it.usage },
            )
            assertTrue(events.first() is CloudEvent.UsageSoFar)
        }
    }

    @Test
    fun refusalWithStopDetails() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                sse(
                    events(
                        start,
                        "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"refusal","stop_details":{"type":"refusal","category":"cyber","explanation":"Declined."}},"usage":{"output_tokens":0}}""",
                        "message_stop" to """{"type":"message_stop"}""",
                    ),
                ),
            )
            val reply = ok(server.claude().generate(Fixtures.simple()))
            assertEquals(StopReason.Refusal("cyber", "Declined."), reply.stopReason)
            assertTrue(reply.toolCalls.isEmpty())
        }
    }

    @Test
    fun maxTokensDropsTruncatedToolCall() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                sse(
                    events(
                        start,
                        "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"t","name":"tap","input":{}}}""",
                        "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"x\": 1"}}""",
                        "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"max_tokens"},"usage":{"output_tokens":5}}""",
                        "message_stop" to """{"type":"message_stop"}""",
                    ),
                ),
            )
            val reply = ok(server.claude().generate(Fixtures.simple()))
            assertEquals(StopReason.MaxTokens, reply.stopReason)
            assertTrue(reply.toolCalls.isEmpty())
        }
    }

    @Test
    fun fallbackBlockDiscardsDeclinedToolCalls() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                sse(
                    events(
                        start,
                        "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"t0","name":"tap","input":{}}}""",
                        "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"x\""}}""",
                        "content_block_start" to """{"type":"content_block_start","index":1,"content_block":{"type":"fallback","from":{"model":"claude-opus-5-5"},"to":{"model":"claude-opus-5"}}}""",
                        "content_block_start" to """{"type":"content_block_start","index":2,"content_block":{"type":"text","text":"Done."}}""",
                        "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":5}}""",
                        "message_stop" to """{"type":"message_stop"}""",
                    ),
                ),
            )
            val reply = ok(server.claude(fallback = true).generate(Fixtures.simple()))
            assertEquals("Done.", reply.answer)
            assertTrue(reply.toolCalls.isEmpty())
        }
    }

    @Test
    fun errorEventBeforeOutputIsRetriedAfterOutputIsNot() = runBlocking<Unit> {
        val overloaded = "error" to """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}"""
        val done = sse(
            events(
                start,
                "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"ok"}}""",
                "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
                "message_stop" to """{"type":"message_stop"}""",
            ),
        )
        FakeServer().use { server ->
            server.enqueue(sse(events(start, overloaded)), done)
            assertEquals("ok", ok(server.claude().generate(Fixtures.simple())).answer)
            assertEquals(2, server.requests.size)
        }
        FakeServer().use { server ->
            val partial = sse(
                events(
                    start,
                    "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"partial"}}""",
                    overloaded,
                ),
            )
            server.enqueue(partial, done)
            val result = server.claude().generate(Fixtures.simple())
            val error = assertIs<CloudResult.Err>(result).error
            assertEquals(CloudError.ServerError(null, true, "Overloaded"), error)
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun malformedStreamIsATypedError() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(sse("event: message_start\ndata: {not json\n\n"))
            val error = assertIs<CloudResult.Err>(server.claude().generate(Fixtures.simple())).error
            assertIs<CloudError.MalformedResponse>(error)
        }
        FakeServer().use { server ->
            server.enqueue(FakeServer.json(200, """{"id":"msg"}"""))
            val error = assertIs<CloudResult.Err>(server.claude().generate(Fixtures.simple())).error
            assertIs<CloudError.MalformedResponse>(error)
        }
    }

    @Test
    fun aToolCallWithBrokenArgumentsIsPassedOnWithTheProblem() = runBlocking<Unit> {
        for (broken in listOf("{\"x\": 5", "[1, 2]", "\"tap\"")) {
            FakeServer().use { server ->
                server.enqueue(
                    sse(
                        events(
                            start,
                            "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"t1","name":"tap","input":{}}}""",
                            "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":${kotlinx.serialization.json.JsonPrimitive(broken)}}}""",
                            "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":5}}""",
                            "message_stop" to """{"type":"message_stop"}""",
                        ),
                    ),
                )
                val call = ok(server.claude().generate(Fixtures.simple())).toolCalls.single()
                assertEquals("tap", call.name)
                assertTrue(call.arguments.isEmpty())
                assertEquals(app.tapir.agent.cloud.internal.Failures.BAD_TOOL_ARGUMENTS, call.argumentsProblem, broken)
            }
        }
    }

    @Test
    fun truncatedStreamIsRetriedThenReportedAsConnectionLost() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(sse(events(start)))
            val error = assertIs<CloudResult.Err>(server.claude().generate(Fixtures.simple())).error
            assertEquals(NetworkProblem.ConnectionLost, assertIs<CloudError.Network>(error).problem)
            assertEquals(3, server.requests.size)
        }
    }
}
