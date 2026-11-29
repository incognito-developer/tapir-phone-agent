package app.tapir.agent.cloud

import app.tapir.agent.cloud.FakeServer.Companion.TEST_KEY
import app.tapir.agent.cloud.FakeServer.Companion.json
import app.tapir.agent.cloud.internal.Redactor
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RedactionTest {

    private fun assertNoKey(text: String) {
        assertFalse(text.contains(TEST_KEY), "full key leaked: $text")
        assertFalse(text.contains(TEST_KEY.substring(3, 20)), "key fragment leaked: $text")
    }

    @Test
    fun claudeErrorBodyEchoingTheKeyIsRedacted() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(json(401, """{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key: $TEST_KEY"}}"""))
            val error = assertIs<CloudResult.Err>(server.claude().generate(Fixtures.simple())).error
            assertIs<CloudError.InvalidKey>(error)
            assertNoKey(error.message)
            assertNoKey(error.toString())
            assertTrue(error.message.contains(Redactor.MASK))
        }
    }

    @Test
    fun aBadRequestEchoingTheKeyIsRedactedAndKeepsItsStatus() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(json(400, """{"type":"error","error":{"type":"invalid_request_error","message":"messages.0: bad header x-api-key=$TEST_KEY"}}"""))
            val error = assertIs<CloudError.BadRequest>(assertIs<CloudResult.Err>(server.claude().generate(Fixtures.simple())).error)
            assertNoKey(error.message)
            assertTrue(error.message.contains(Redactor.MASK))
            assertEquals(400, error.httpStatus)
        }
    }

    @Test
    fun openAiPartialKeyEchoAndStreamErrorsAreRedacted() = runBlocking<Unit> {
        val partial = TEST_KEY.take(8) + "*****" + TEST_KEY.takeLast(4)
        FakeServer().use { server ->
            server.enqueue(json(401, """{"error":{"message":"Incorrect API key provided: $partial. You can find your API key at ...","code":"invalid_api_key"}}"""))
            val error = assertIs<CloudResult.Err>(server.openAi().generate(Fixtures.simple())).error
            assertNoKey(error.message)
            assertFalse(error.message.contains(partial), error.message)
        }
        FakeServer().use { server ->
            server.enqueue(FakeServer.sse("data: {\"error\":{\"message\":\"bad key ${TEST_KEY.substring(4)}\",\"type\":\"invalid_request_error\"}}\n\n"))
            val error = assertIs<CloudResult.Err>(server.openAi().generate(Fixtures.simple())).error
            assertNoKey(error.message)
        }
    }

    @Test
    fun configsAndRequestsNeverPrintTheKey() {
        assertNoKey(ProviderConfig.Claude(TEST_KEY).toString())
        assertNoKey(ProviderConfig.OpenAi(TEST_KEY, "gpt").toString())
        assertNoKey(ProviderConfig.OpenAiCompatible("https://x.example/v1", apiKey = TEST_KEY, modelId = "m").toString())
        assertTrue(ProviderConfig.OpenAiCompatible("https://x.example/v1", modelId = "m").toString().contains("<none>"))
        assertNoKey(app.tapir.agent.cloud.internal.HttpRequest("GET", "https://x.test/", listOf("x-api-key" to TEST_KEY)).toString())
    }

    @Test
    fun bothClaudeHeaderFormsAreRedacted() {
        // Fake keys of the newer org-scoped shape and of a shape no pattern knows.
        for (key in listOf("sk-ant-usr01-FAKEfakeFAKE0123456789", "FAKEopaque0123456789abcdefKEY")) {
            val r = Redactor(key)
            val texts = listOf(
                "authorization: Bearer $key",
                "Authorization: bearer $key rejected",
                "x-api-key: $key",
                "invalid x-api-key ${key.take(12)}****${key.takeLast(4)}",
                "header x-api-key=${key.substring(3)}",
            )
            for (text in texts) {
                val out = r.redact(text)
                assertFalse(out.contains(key), out)
                assertFalse(out.contains(key.substring(3, 20)), out)
                assertTrue(out.contains(Redactor.MASK), out)
            }
        }
        assertNoKey(app.tapir.agent.cloud.internal.HttpRequest("GET", "https://x.test/", listOf("authorization" to "Bearer $TEST_KEY")).toString())
    }

    @Test
    fun keyGoesOnlyIntoTheAuthHeader() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(json(500, """{"error":{"message":"x"}}"""))
            server.openAi().generate(Fixtures.request())
            for (req in server.requests) {
                assertNoKey(req.path)
                assertNoKey(req.body)
                assertNoKey(req.headers.filterKeys { it != "authorization" }.toString())
            }
        }
        FakeServer().use { server ->
            // Claude: Bearer refused, then x-api-key; the key is only ever in that one header.
            server.enqueue(json(401, """{"type":"error","error":{"type":"authentication_error","message":"no"}}"""), json(500, """{"error":{"message":"x"}}"""))
            server.claude().generate(Fixtures.request())
            assertTrue(server.requests.size >= 2)
            for (req in server.requests) {
                assertNoKey(req.path)
                assertNoKey(req.body)
                assertNoKey(req.headers.filterKeys { it != "authorization" && it != "x-api-key" }.toString())
                assertEquals(1, listOfNotNull(req.headers["authorization"], req.headers["x-api-key"]).size)
            }
        }
    }
}
