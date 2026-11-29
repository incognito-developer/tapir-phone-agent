package app.tapir.agent.cloud

import app.tapir.agent.cloud.FakeServer.Companion.json
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ErrorMappingTest {

    private fun anthropic(type: String, message: String) = """{"type":"error","error":{"type":"$type","message":"$message"},"request_id":"req_1"}"""

    private fun claudeError(status: Int, body: String, headers: Map<String, String> = emptyMap()): Pair<CloudError, Int> = runBlocking {
        FakeServer().use { server ->
            server.enqueue(json(status, body, headers))
            val error = assertIs<CloudResult.Err>(server.claude().generate(Fixtures.simple())).error
            error to server.requests.size
        }
    }

    private fun openAiError(status: Int, body: String, headers: Map<String, String> = emptyMap()): Pair<CloudError, Int> = runBlocking {
        FakeServer().use { server ->
            server.enqueue(json(status, body, headers))
            val error = assertIs<CloudResult.Err>(server.openAi().generate(Fixtures.simple())).error
            error to server.requests.size
        }
    }

    @Test
    fun claudeStatusMapping() {
        // 401: Bearer, then once more with x-api-key (outside the retry budget), then final.
        assertEquals(CloudError.InvalidKey("invalid x-api-key", 401) to 2, claudeError(401, anthropic("authentication_error", "invalid x-api-key")))
        assertEquals(CloudError.PermissionDenied("no", 403) to 1, claudeError(403, anthropic("permission_error", "no")))
        assertEquals(CloudError.ModelNotFound("model: claude-x", 404) to 1, claudeError(404, anthropic("not_found_error", "model: claude-x")))
        assertEquals(CloudError.BadRequest("messages: bad", 400) to 1, claudeError(400, anthropic("invalid_request_error", "messages: bad")))
        assertEquals(
            CloudError.ContextTooLong("prompt is too long: 1200000 tokens > 1000000 maximum", 400) to 1,
            claudeError(400, anthropic("invalid_request_error", "prompt is too long: 1200000 tokens > 1000000 maximum")),
        )
        assertEquals(CloudError.QuotaExceeded("billing", 402) to 1, claudeError(402, anthropic("billing_error", "billing")))
        // Transient: retried up to 3 attempts in total.
        assertEquals(CloudError.ServerError(529, true, "Overloaded") to 3, claudeError(529, anthropic("overloaded_error", "Overloaded")))
        assertEquals(CloudError.ServerError(500, false, "Internal") to 3, claudeError(500, anthropic("api_error", "Internal")))
        assertEquals(CloudError.RateLimited(2000, "slow down", 429) to 3, claudeError(429, anthropic("rate_limit_error", "slow down"), mapOf("retry-after" to "2")))
        // Provider says not to retry.
        assertEquals(CloudError.ServerError(500, false, "Internal") to 1, claudeError(500, anthropic("api_error", "Internal"), mapOf("x-should-retry" to "false")))
        // Spend cap 429: waiting does not help.
        val spendCap = """{"type":"error","error":{"type":"rate_limit_error","message":"cap","details":{"error_code":"enforced_spend_limit_reached"}}}"""
        assertEquals(CloudError.QuotaExceeded("cap", 429) to 1, claudeError(429, spendCap))
        // Non-JSON body.
        assertEquals(CloudError.ServerError(502, false, "HTTP 502") to 3, claudeError(502, "<html>bad gateway</html>"))
        // Redirects are never followed.
        val (redirect, n) = claudeError(307, "", mapOf("Location" to "https://evil.example/v1/messages"))
        assertIs<CloudError.BadRequest>(redirect)
        assertEquals(307, redirect.httpStatus)
        assertEquals(1, n)
    }

    @Test
    fun localChecksCarryNoHttpStatus() = runBlocking<Unit> {
        FakeServer().use { server ->
            // A reasoning option the model does not offer is refused before anything is sent.
            val bad = Fixtures.simple().copy(reasoning = "no-such-option")
            val error = assertIs<CloudError.BadRequest>(assertIs<CloudResult.Err>(server.claude().generate(bad)).error)
            assertEquals(null, error.httpStatus)
            assertTrue(server.requests.isEmpty())
        }
    }

    @Test
    fun aTurnOfOnlyEmptyTextIsRefusedBeforeItBecomesAnEmptyContentArray() = runBlocking<Unit> {
        FakeServer().use { server ->
            val empty = Fixtures.simple().copy(turns = listOf(Turn(Role.User, listOf(Part.Text(""), Part.Text("")))))
            val error = assertIs<CloudError.BadRequest>(assertIs<CloudResult.Err>(server.claude().generate(empty)).error)
            assertTrue(error.message.contains("not empty text"), error.message)
            assertEquals(null, error.httpStatus)
            assertTrue(server.requests.isEmpty())
        }
    }

    @Test
    fun openAiStatusMapping() {
        fun body(message: String, type: String? = null, code: String? = null) =
            """{"error":{"message":"$message","type":${type?.let { "\"$it\"" }},"param":null,"code":${code?.let { "\"$it\"" }}}}"""
        assertEquals(CloudError.InvalidKey("Incorrect API key provided.", 401) to 1, openAiError(401, body("Incorrect API key provided.", "invalid_request_error", "invalid_api_key")))
        assertEquals(CloudError.ModelNotFound("The model `x` does not exist", 404) to 1, openAiError(404, body("The model `x` does not exist", code = "model_not_found")))
        assertEquals(CloudError.QuotaExceeded("You exceeded your current quota", 429) to 1, openAiError(429, body("You exceeded your current quota", "insufficient_quota", "insufficient_quota")))
        assertEquals(CloudError.RateLimited(1500, "Rate limit", 429) to 3, openAiError(429, body("Rate limit"), mapOf("retry-after-ms" to "1500")))
        assertEquals(CloudError.ContextTooLong("This model's maximum context length is 128000 tokens.", 400) to 1, openAiError(400, body("This model's maximum context length is 128000 tokens.", code = "context_length_exceeded")))
        assertEquals(CloudError.ServerError(503, true, "busy") to 3, openAiError(503, """[{"error":{"code":503,"message":"busy","status":"UNAVAILABLE"}}]"""))
        assertEquals(CloudError.BadRequest("bad input", 422) to 1, openAiError(422, """{"detail":"bad input"}"""))
    }

    @Test
    fun connectionRefusedIsNoConnection() = runBlocking<Unit> {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val client = app.tapir.agent.cloud.claude.ClaudeClient(
            ProviderConfig.Claude(FakeServer.TEST_KEY),
            app.tapir.agent.cloud.internal.HttpEngine(Timeouts(1_000, 1_000)),
            app.tapir.agent.cloud.internal.Endpoint.parse("http://127.0.0.1:$port", true)!!,
            noWaitRetry(),
        )
        val error = assertIs<CloudError.Network>(assertIs<CloudResult.Err>(client.generate(Fixtures.simple())).error)
        assertEquals(NetworkProblem.NoConnection, error.problem)
        assertEquals(
            ConnectionStatus.HostUnreachable::class,
            client.testConnection()::class,
        )
    }

    @Test
    fun silentServerTimesOut() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(Responder { Thread.sleep(2_000) })
            val delays = mutableListOf<Long>()
            val client = server.claude(timeouts = Timeouts(1_000, 300), retry = noWaitRetry(delays))
            val error = assertIs<CloudError.Network>(assertIs<CloudResult.Err>(client.generate(Fixtures.simple())).error)
            assertEquals(NetworkProblem.Timeout, error.problem)
            assertEquals(2, delays.size)
            assertTrue(delays.all { it in 250..8_000 })
        }
    }
}
