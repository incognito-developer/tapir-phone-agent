package app.tapir.agent.cloud

import app.tapir.agent.cloud.FakeServer.Companion.events
import app.tapir.agent.cloud.FakeServer.Companion.json
import app.tapir.agent.cloud.FakeServer.Companion.sse
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How [app.tapir.agent.cloud.claude.ClaudeClient] sends the key: Bearer first, `x-api-key` after a 401. */
class ClaudeAuthTest {

    /** A fake key in the newer `sk-ant-usr` shape; never a real one. */
    private val key = "sk-ant-usr01-FAKEfakeFAKE0123456789abcdef"

    private val bearer = "Bearer $key"

    private fun unauthorized(echo: String = "invalid x-api-key") =
        json(401, """{"type":"error","error":{"type":"authentication_error","message":"$echo"}}""")

    private val model = json(200, """{"id":"claude-opus-5-5","display_name":"Claude Opus 5.5"}""")

    private val listing = json(200, """{"data":[{"id":"claude-opus-5-5","display_name":"Claude Opus 5.5"}],"has_more":false,"last_id":"claude-opus-5-5"}""")

    private val stream = sse(
        events(
            "message_start" to """{"type":"message_start","message":{"model":"claude-opus-5-5","usage":{"input_tokens":1,"output_tokens":1}}}""",
            "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
            "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hi"}}""",
            "content_block_stop" to """{"type":"content_block_stop","index":0}""",
            "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}""",
            "message_stop" to """{"type":"message_stop"}""",
        ),
    )

    private fun assertBearer(req: Recorded) {
        assertEquals(bearer, req.headers["authorization"])
        assertNull(req.headers["x-api-key"])
    }

    private fun assertApiKeyHeader(req: Recorded) {
        assertEquals(key, req.headers["x-api-key"])
        assertNull(req.headers["authorization"])
    }

    private fun assertNoKey(text: String) {
        assertFalse(text.contains(key), "key leaked: $text")
        assertFalse(text.contains(key.substring(7, 24)), "key fragment leaked: $text")
    }

    @Test
    fun bearerAcceptedIsOneRequestWithoutXApiKey() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(model, listing, stream)
            val client = server.claude(key = key)
            assertEquals(ConnectionStatus.Works, client.testConnection())
            assertIs<CloudResult.Ok<ModelCatalog>>(client.listModels())
            assertIs<CloudResult.Ok<CloudReply>>(client.generate(Fixtures.simple()))
            assertEquals(3, server.requests.size)
            server.requests.forEach(::assertBearer)
            server.requests.forEach { assertNull(it.headers["anthropic-beta"]) }
        }
    }

    @Test
    fun bearerRefusedThenXApiKeyWorksAndIsRemembered() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(unauthorized(), model, listing, stream)
            val client = server.claude(key = key)
            assertEquals(ConnectionStatus.Works, client.testConnection())
            assertEquals(2, server.requests.size)
            assertBearer(server.requests[0])
            assertApiKeyHeader(server.requests[1])
            assertEquals(server.requests[0].path, server.requests[1].path)
            // Later calls of every kind go straight to x-api-key.
            assertIs<CloudResult.Ok<ModelCatalog>>(client.listModels())
            assertIs<CloudResult.Ok<CloudReply>>(client.generate(Fixtures.simple()))
            assertEquals(4, server.requests.size)
            assertApiKeyHeader(server.requests[2])
            assertApiKeyHeader(server.requests[3])
            // A fresh client starts with Bearer again.
            server.enqueue(model)
            assertEquals(ConnectionStatus.Works, server.claude(key = key).testConnection())
            assertBearer(server.requests[4])
        }
    }

    @Test
    fun bothRefusedIsInvalidKeyWithoutRetriesOrLeaks() = runBlocking<Unit> {
        FakeServer().use { server ->
            // The server echoes the key and both header forms; it even says "retry".
            server.enqueue(
                json(
                    401,
                    """{"type":"error","error":{"type":"authentication_error","message":"authorization: $bearer is invalid"}}""",
                    mapOf("x-should-retry" to "true"),
                ),
                json(
                    401,
                    """{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key: $key"}}""",
                    mapOf("x-should-retry" to "true"),
                ),
                model,
            )
            val error = assertIs<CloudResult.Err>(server.claude(key = key).listModels()).error
            assertIs<CloudError.InvalidKey>(error)
            assertNoKey(error.message)
            assertNoKey(error.toString())
            assertEquals(2, server.requests.size)
            assertBearer(server.requests[0])
            assertApiKeyHeader(server.requests[1])
        }
        FakeServer().use { server ->
            server.enqueue(unauthorized("bad key $key"))
            val client = server.claude(key = key)
            val status = client.testConnection()
            assertIs<ConnectionStatus.KeyRejected>(status)
            assertNoKey(status.toString())
            assertEquals(2, server.requests.size)
            // Nothing was learned: the next call tries Bearer first again.
            client.testConnection()
            assertEquals(4, server.requests.size)
            assertBearer(server.requests[2])
        }
    }

    @Test
    fun streamingGenerateFallsBackTheSameWay() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(unauthorized(), stream, stream)
            val client = server.claude(key = key)
            val events = mutableListOf<CloudEvent>()
            val reply = assertIs<CloudResult.Ok<CloudReply>>(client.generate(Fixtures.request()) { events += it }).value
            assertEquals("Hi", reply.answer)
            assertTrue(events.none { it is CloudEvent.Retrying }, "the auth retry is not a normal retry: $events")
            assertEquals(2, server.requests.size)
            assertBearer(server.requests[0])
            assertApiKeyHeader(server.requests[1])
            assertEquals(server.requests[0].body, server.requests[1].body)
            assertEquals("text/event-stream", server.requests[1].headers["accept"])
            assertIs<CloudResult.Ok<CloudReply>>(client.generate(Fixtures.simple()))
            assertEquals(3, server.requests.size)
            assertApiKeyHeader(server.requests[2])
        }
        FakeServer().use { server ->
            server.enqueue(unauthorized("nope $key"))
            val error = assertIs<CloudResult.Err>(server.claude(key = key).generate(Fixtures.simple())).error
            assertIs<CloudError.InvalidKey>(error)
            assertNoKey(error.message)
            assertEquals(2, server.requests.size)
        }
    }

    @Test
    fun authRetryDoesNotUseTheRetryBudget() = runBlocking<Unit> {
        FakeServer().use { server ->
            val overloaded = json(529, """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}""")
            // Attempt 1: Bearer 401, x-api-key 529. Attempts 2 and 3: 529 each. Budget is 3 attempts.
            server.enqueue(unauthorized(), overloaded, overloaded, overloaded, stream)
            val events = mutableListOf<CloudEvent>()
            val error = assertIs<CloudResult.Err>(server.claude(key = key).generate(Fixtures.simple()) { events += it }).error
            assertIs<CloudError.ServerError>(error)
            assertEquals(4, server.requests.size)
            assertEquals(2, events.count { it is CloudEvent.Retrying })
        }
    }

    @Test
    fun noFallbackAfterStreamedOutput() = runBlocking<Unit> {
        FakeServer().use { server ->
            // An auth error inside a 200 stream, after a delta reached the caller.
            server.enqueue(
                sse(
                    events(
                        "message_start" to """{"type":"message_start","message":{"model":"claude-opus-5-5","usage":{"input_tokens":1,"output_tokens":1}}}""",
                        "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                        "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hi"}}""",
                        "error" to """{"type":"error","error":{"type":"authentication_error","message":"key $key revoked"}}""",
                    ),
                ),
                stream,
            )
            val deltas = mutableListOf<CloudEvent>()
            val error = assertIs<CloudResult.Err>(server.claude(key = key).generate(Fixtures.simple()) { deltas += it }).error
            assertTrue(deltas.isNotEmpty())
            assertIs<CloudError.InvalidKey>(error)
            assertNoKey(error.message)
            assertEquals(1, server.requests.size)
            assertBearer(server.requests[0])
        }
    }
}
