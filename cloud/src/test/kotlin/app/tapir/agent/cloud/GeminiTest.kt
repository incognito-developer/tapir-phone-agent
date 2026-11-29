package app.tapir.agent.cloud

import app.tapir.agent.cloud.FakeServer.Companion.json
import app.tapir.agent.cloud.FakeServer.Companion.sse
import app.tapir.agent.cloud.Fixtures.canonical
import app.tapir.agent.cloud.gemini.GeminiModels
import app.tapir.agent.cloud.internal.Failures
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GeminiTest {

    private fun chunks(vararg data: String) = data.joinToString("") { "data: $it\n\n" }

    private val doneStream = sse(
        chunks("""{"candidates":[{"content":{"role":"model","parts":[{"text":"OK"}]},"finishReason":"STOP","index":0}]}"""),
    )

    private fun <T> ok(result: CloudResult<T>): T {
        assertIs<CloudResult.Ok<T>>(result, "expected Ok, got $result")
        return result.value
    }

    private fun err(result: CloudResult<*>): CloudError = assertIs<CloudResult.Err>(result, "expected Err, got $result").error

    /** A listed model that thinks, so the three levels are offered. */
    private fun thinking(id: String = "gemini-test") = GeminiModels.describe(id, thinking = true)

    @Test
    fun goldenBodyKeyInTheHeaderOnly() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(doneStream)
            ok(server.gemini(known = thinking()).generate(Fixtures.request(reasoning = "medium")))
            val req = server.requests.single()
            assertEquals("POST", req.method)
            assertEquals("/v1beta/models/gemini-test:streamGenerateContent?alt=sse", req.path)
            assertEquals(FakeServer.TEST_KEY, req.headers["x-goog-api-key"])
            assertNull(req.headers["authorization"])
            assertFalse(req.path.contains("key="), "the key never goes into the URL")
            assertFalse(req.path.contains(FakeServer.TEST_KEY))
            assertFalse(req.body.contains(FakeServer.TEST_KEY))
            val golden = """
            {
              "contents": [{"role": "user", "parts": [
                {"text": "Goal: open settings."},
                {"text": "Step 3. Previous screen, then current screen:"},
                {"inlineData": {"mimeType": "image/png", "data": "AQID"}},
                {"inlineData": {"mimeType": "image/jpeg", "data": "BAUG"}}
              ]}],
              "systemInstruction": {"parts": [{"text": "You operate a phone."}]},
              "tools": [{"functionDeclarations": [{
                "name": "tap",
                "description": "Tap the screen at a point.",
                "parametersJsonSchema": {"type":"object","properties":{"x":{"type":"integer"},"y":{"type":"integer"}},"required":["x","y"],"additionalProperties":false}
              }]}],
              "generationConfig": {"maxOutputTokens": 4096, "thinkingConfig": {"thinkingLevel": "medium"}},
              "store": false
            }
            """
            assertEquals(canonical(golden), req.body)
            for (never in listOf("temperature", "topP", "topK", "includeThoughts", "toolConfig", "thoughtSignature", "cache")) {
                assertFalse(req.body.contains(never), never)
            }
        }
    }

    @Test
    fun thinkingLevelOnlyWhenChosenOfferedAndNotForGemini2() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(doneStream)
            ok(server.gemini(known = thinking()).generate(Fixtures.request()))
            assertEquals("""{"maxOutputTokens":4096}""", Json.parseToJsonElement(server.requests.single().body).jsonObject["generationConfig"].toString())

            // Gemini 2.x takes no thinkingLevel, even when its listing says it thinks.
            val old = server.gemini(model = "gemini-2.5-flash", known = thinking("gemini-2.5-flash"))
            assertTrue(old.describe("gemini-2.5-flash").reasoningOptions.isEmpty())
            assertIs<CloudError.BadRequest>(err(old.generate(Fixtures.request(reasoning = "low"))))
            // Unlisted: whether it thinks is unknown, so nothing is offered or accepted.
            val unlisted = server.gemini()
            assertTrue(unlisted.describe("gemini-test").reasoningOptions.isEmpty())
            assertIs<CloudError.BadRequest>(err(unlisted.generate(Fixtures.request(reasoning = "high"))))
            assertIs<CloudError.BadRequest>(err(server.gemini(known = thinking()).generate(Fixtures.request(reasoning = "minimal"))))
            assertEquals(1, server.requests.size, "refused locally")
        }
    }

    @Test
    fun assistantTurnsGoAsModelAndEmptyTextIsSkipped() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(doneStream)
            val r = Fixtures.simple().copy(
                turns = listOf(
                    Turn(Role.User, listOf(Part.Text("a"), Part.Text(""))),
                    Turn(Role.Assistant, listOf(Part.Text("b"))),
                    Turn(Role.User, listOf(Part.Text("c"))),
                ),
            )
            ok(server.gemini().generate(r))
            val body = Json.parseToJsonElement(server.requests.single().body).jsonObject
            assertEquals(
                canonical("""[{"role":"user","parts":[{"text":"a"}]},{"role":"model","parts":[{"text":"b"}]},{"role":"user","parts":[{"text":"c"}]}]"""),
                body["contents"].toString(),
            )
            assertNull(body["systemInstruction"], "an empty system prompt is not sent")
            assertEquals(JsonPrimitive(false), body["store"])
            assertNull(body["tools"])
        }
    }

    @Test
    fun textInPiecesThoughtsHiddenSignatureOnEmptyPartAndLastUsage() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                sse(
                    chunks(
                        """{"candidates":[{"content":{"role":"model","parts":[{"text":"secret plan","thought":true}]}}],"usageMetadata":{"promptTokenCount":1000,"totalTokenCount":1000},"modelVersion":"gemini-test-001"}""",
                        """{"candidates":[{"content":{"role":"model","parts":[{"text":"Hel"}]}}],"usageMetadata":{"promptTokenCount":1000,"candidatesTokenCount":1}}""",
                        """{"candidates":[{"content":{"role":"model","parts":[{"text":"lo"}]}}]}""",
                        // A signature on an otherwise empty text part, then the finish on its own.
                        """{"candidates":[{"content":{"role":"model","parts":[{"text":"","thoughtSignature":"c2lnbmF0dXJl"}]}}]}""",
                        """{"candidates":[{"content":{"role":"model","parts":[]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":1000,"cachedContentTokenCount":600,"candidatesTokenCount":20,"thoughtsTokenCount":30,"totalTokenCount":1050}}""",
                    ),
                ),
            )
            val events = mutableListOf<CloudEvent>()
            val reply = ok(server.gemini().generate(Fixtures.simple()) { events += it })
            assertEquals("Hello", reply.answer)
            assertEquals("", reply.thought, "thought parts are never shown")
            assertEquals(listOf<CloudEvent>(CloudEvent.AnswerDelta("Hel"), CloudEvent.AnswerDelta("lo")), events.filter { it !is CloudEvent.UsageSoFar })
            // Every chunk that says it, along the way.
            assertEquals(
                listOf(Usage(1000, 0, 0, 0), Usage(1000, 1, 0, 0), Usage(400, 50, 600, 0)),
                events.filterIsInstance<CloudEvent.UsageSoFar>().map { it.usage },
            )
            assertEquals(StopReason.EndTurn, reply.stopReason)
            // Input excludes the cached part; output is candidates + thoughts.
            assertEquals(Usage(400, 50, 600, 0), reply.usage)
            assertNull(reply.model, "priced by the requested id, not the version label")
            assertTrue(reply.toolCalls.isEmpty())
        }
    }

    @Test
    fun parallelFunctionCallsWithAndWithoutIdsAndBadArgs() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                sse(
                    chunks(
                        """{"candidates":[{"content":{"role":"model","parts":[
                           {"functionCall":{"id":"fc1","name":"tap","args":{"x":500,"y":20}},"thoughtSignature":"AAAA"},
                           {"functionCall":{"name":"tap","args":{"x":1,"y":2}}}]}}]}""".replace("\n", ""),
                        """{"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"id":"fc3","name":"tap","args":[1,2]}},{"functionCall":{"name":"back"}}]},"finishReason":"STOP"}]}""",
                    ),
                ),
            )
            val events = mutableListOf<CloudEvent>()
            val reply = ok(server.gemini().generate(Fixtures.request()) { events += it })
            assertEquals(StopReason.ToolUse, reply.stopReason)
            assertEquals(listOf("fc1", "call_1", "fc3", "call_3"), reply.toolCalls.map { it.id })
            assertEquals(JsonPrimitive(500), reply.toolCalls[0].arguments["x"])
            assertEquals(JsonPrimitive(2), reply.toolCalls[1].arguments["y"])
            assertEquals(Failures.BAD_TOOL_ARGUMENTS, reply.toolCalls[2].argumentsProblem)
            assertTrue(reply.toolCalls[3].arguments.isEmpty() && reply.toolCalls[3].argumentsProblem == null, "no args is an empty object")
            assertEquals(CloudEvent.ToolCallStarted("fc1", "tap"), events.first())
            assertEquals(4, events.count { it is CloudEvent.ToolCallStarted })
        }
    }

    @Test
    fun everyFinishReasonFamily() = runBlocking<Unit> {
        val cases = listOf(
            "STOP" to StopReason.EndTurn,
            "MAX_TOKENS" to StopReason.MaxTokens,
            "CONTINUATION" to StopReason.MaxTokens,
            "SAFETY" to StopReason.Refusal("SAFETY", "Blocked."),
            "RECITATION" to StopReason.Refusal("RECITATION", "Blocked."),
            "BLOCKLIST" to StopReason.Refusal("BLOCKLIST", "Blocked."),
            "PROHIBITED_CONTENT" to StopReason.Refusal("PROHIBITED_CONTENT", "Blocked."),
            "SPII" to StopReason.Refusal("SPII", "Blocked."),
            "LANGUAGE" to StopReason.Refusal("LANGUAGE", "Blocked."),
            "MALFORMED_FUNCTION_CALL" to StopReason.Other("MALFORMED_FUNCTION_CALL"),
            "UNEXPECTED_TOOL_CALL" to StopReason.Other("UNEXPECTED_TOOL_CALL"),
            "TOO_MANY_TOOL_CALLS" to StopReason.Other("TOO_MANY_TOOL_CALLS"),
            "MISSING_THOUGHT_SIGNATURE" to StopReason.Other("MISSING_THOUGHT_SIGNATURE"),
            "MALFORMED_RESPONSE" to StopReason.Other("MALFORMED_RESPONSE"),
            "OTHER" to StopReason.Other("OTHER"),
            "SOMETHING_NEW" to StopReason.Other("SOMETHING_NEW"),
        )
        for ((reason, expected) in cases) {
            FakeServer().use { server ->
                server.enqueue(sse(chunks("""{"candidates":[{"content":{"parts":[{"text":"x"}]},"finishReason":"$reason","finishMessage":"Blocked."}]}""")))
                assertEquals(expected, ok(server.gemini().generate(Fixtures.simple())).stopReason, reason)
            }
        }
        // A cut-off or declined reply drops calls whose arguments are broken.
        FakeServer().use { server ->
            server.enqueue(sse(chunks("""{"candidates":[{"content":{"parts":[{"functionCall":{"name":"tap","args":"{\"x\":"}}]},"finishReason":"MAX_TOKENS"}]}""")))
            assertTrue(ok(server.gemini().generate(Fixtures.simple())).toolCalls.isEmpty())
        }
    }

    @Test
    fun blockedPromptIsARefusal() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(sse(chunks("""{"promptFeedback":{"blockReason":"PROHIBITED_CONTENT"},"usageMetadata":{"promptTokenCount":12,"totalTokenCount":12}}""")))
            val reply = ok(server.gemini().generate(Fixtures.simple()))
            assertEquals(StopReason.Refusal("PROHIBITED_CONTENT", null), reply.stopReason)
            assertEquals(Usage(12, 0, 0, 0), reply.usage)
            assertEquals("", reply.answer)
        }
    }

    @Test
    fun streamEndingBeforeAFinishIsAConnectionError() = runBlocking<Unit> {
        FakeServer().use { server ->
            // Nothing delivered yet: retried.
            server.enqueue(sse(chunks("""{"usageMetadata":{"promptTokenCount":3}}""")), doneStream)
            assertEquals("OK", ok(server.gemini().generate(Fixtures.simple())).answer)
            assertEquals(2, server.requests.size)
        }
        FakeServer().use { server ->
            // Text already shown: not retried.
            server.enqueue(sse(chunks("""{"candidates":[{"content":{"parts":[{"text":"half"}]}}]}""")))
            val e = err(server.gemini().generate(Fixtures.simple()))
            assertEquals(NetworkProblem.ConnectionLost, assertIs<CloudError.Network>(e).problem)
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun plainJsonInsteadOfSse() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                json(
                    200,
                    """[{"candidates":[{"content":{"parts":[{"text":"Hi "}]}}]},{"candidates":[{"content":{"parts":[{"text":"there"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":2}}]""",
                ),
                json(200, """{"candidates":[{"content":{"parts":[{"text":"one"}]},"finishReason":"MAX_TOKENS"}]}"""),
            )
            val client = server.gemini()
            val a = ok(client.generate(Fixtures.simple()))
            assertEquals("Hi there", a.answer)
            assertEquals(Usage(5, 2, 0, 0), a.usage)
            assertEquals(StopReason.MaxTokens, ok(client.generate(Fixtures.simple())).stopReason)
        }
    }

    @Test
    fun classicErrorShapeIsMappedAndOnlyTransientOnesRetried() = runBlocking<Unit> {
        fun classic(code: Int, status: String, message: String) =
            json(code, """{"error":{"code":$code,"message":"$message","status":"$status"}}""")
        val cases: List<Triple<FakeServer.() -> Unit, (CloudError) -> Boolean, Int>> = listOf(
            Triple({ enqueue(classic(400, "INVALID_ARGUMENT", "Invalid JSON payload received.")) }, { it is CloudError.BadRequest && it.httpStatus == 400 }, 1),
            Triple({ enqueue(classic(400, "INVALID_ARGUMENT", "API key not valid. Please pass a valid API key.")) }, { it is CloudError.InvalidKey && it.httpStatus == 400 }, 1),
            Triple({ enqueue(classic(401, "UNAUTHENTICATED", "Request had invalid authentication credentials.")) }, { it is CloudError.InvalidKey }, 1),
            Triple({ enqueue(classic(403, "PERMISSION_DENIED", "Your project has been denied access.")) }, { it is CloudError.PermissionDenied }, 1),
            Triple({ enqueue(classic(404, "NOT_FOUND", "models/nope is not found for API version v1beta")) }, { it is CloudError.ModelNotFound }, 1),
            Triple({ enqueue(classic(402, "FAILED_PRECONDITION", "Prepay credits depleted.")) }, { it is CloudError.QuotaExceeded }, 1),
            Triple({ enqueue(classic(429, "RESOURCE_EXHAUSTED", "Resource has been exhausted.")) }, { it is CloudError.RateLimited }, 3),
            Triple({ enqueue(classic(503, "UNAVAILABLE", "The model is overloaded.")) }, { it is CloudError.ServerError && it.overloaded }, 3),
            Triple({ enqueue(classic(500, "INTERNAL", "Internal error.")) }, { it is CloudError.ServerError }, 3),
            Triple({ enqueue(classic(408, "DEADLINE_EXCEEDED", "Timeout.")) }, { it is CloudError.ServerError }, 3),
            Triple(
                { enqueue(classic(400, "INVALID_ARGUMENT", "The input token count (2000000) exceeds the maximum number of tokens allowed (1048576).")) },
                { it is CloudError.ContextTooLong }, 1,
            ),
        )
        for ((setup, check, attempts) in cases) {
            FakeServer().use { server ->
                server.setup()
                val e = err(server.gemini().generate(Fixtures.simple()))
                assertTrue(check(e), "unexpected $e")
                assertEquals(attempts, server.requests.size, e.toString())
            }
        }
    }

    @Test
    fun newErrorShapeArraysAndErrorsInsideTheStream() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                json(429, """{"error":{"code":"quota_exceeded","message":"You have exceeded your daily quota."}}"""),
                json(401, """{"error":{"code":"authentication","message":"Bad key."}}"""),
                json(400, """[{"error":{"code":400,"message":"Bad field.","status":"INVALID_ARGUMENT"}}]"""),
            )
            val client = server.gemini()
            assertIs<CloudError.QuotaExceeded>(err(client.generate(Fixtures.simple())))
            assertIs<CloudError.InvalidKey>(err(client.generate(Fixtures.simple())))
            assertEquals("Bad field.", assertIs<CloudError.BadRequest>(err(client.generate(Fixtures.simple()))).message)
            assertEquals(3, server.requests.size, "none of them retried")
        }
        FakeServer().use { server ->
            // A streaming call answered with a 200 JSON array holding an error, then an error event in SSE.
            server.enqueue(
                json(200, """[{"error":{"code":503,"message":"Overloaded.","status":"UNAVAILABLE"}}]"""),
                sse(chunks("""{"error":{"code":"rate_limit_exceeded","message":"Slow down."}}""")),
                doneStream,
            )
            assertEquals("OK", ok(server.gemini().generate(Fixtures.simple())).answer)
            assertEquals(3, server.requests.size, "both transient, both retried")
        }
        FakeServer().use { server ->
            server.enqueue(sse(chunks("""{"error":{"code":"permission_denied","message":"No."}}""")))
            assertIs<CloudError.PermissionDenied>(err(server.gemini().generate(Fixtures.simple())))
        }
    }

    @Test
    fun anEchoedKeyNeverReachesTheError() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(json(400, """{"error":{"code":400,"message":"API key not valid: ${FakeServer.TEST_KEY}","status":"INVALID_ARGUMENT"}}"""))
            val e = err(server.gemini().generate(Fixtures.simple()))
            assertIs<CloudError.InvalidKey>(e)
            assertFalse(e.message.contains(FakeServer.TEST_KEY), e.message)
            assertFalse(e.toString().contains(FakeServer.TEST_KEY))
            assertFalse(ProviderConfig.Gemini(FakeServer.TEST_KEY, "m").toString().contains(FakeServer.TEST_KEY))
        }
    }

    @Test
    fun missingKeyFailsWithoutARequest() = runBlocking<Unit> {
        FakeServer().use { server ->
            val client = server.gemini(key = "  ")
            assertIs<CloudError.InvalidKey>(err(client.generate(Fixtures.simple())))
            assertIs<CloudError.InvalidKey>(err(client.listModels()))
            assertIs<ConnectionStatus.KeyRejected>(client.testConnection())
            assertEquals(0, server.requests.size)
        }
    }

    @Test
    fun modelListIsFilteredToGenerateContentAndPaged() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                json(
                    200,
                    """{"models":[
                      {"name":"models/gemini-3.8-flash","displayName":"Gemini 3.8 Flash","inputTokenLimit":1048576,"outputTokenLimit":65536,
                       "supportedGenerationMethods":["generateContent","countTokens","createCachedContent"],"thinking":true},
                      {"name":"models/gemini-embedding-001","supportedGenerationMethods":["embedContent"]},
                      {"name":"models/gemini-2.5-flash","displayName":"Gemini 2.5 Flash","supportedGenerationMethods":["generateContent"],"thinking":true}
                    ],"nextPageToken":"page/2=="}""",
                ),
                json(
                    200,
                    """{"models":[
                      {"name":"models/gemma-4-27b-it","supportedGenerationMethods":["GenerateContent"]},
                      {"name":"models/imagen-5","supportedGenerationMethods":["predict"]},
                      {"displayName":"no name","supportedGenerationMethods":["generateContent"]}
                    ]}""",
                ),
            )
            val client = server.gemini(model = "gemini-3.8-flash")
            val catalog = ok(client.listModels())
            assertEquals(listOf("/v1beta/models", "/v1beta/models?pageToken=page%2F2%3D%3D"), server.requests.map { it.path })
            assertTrue(server.requests.all { it.headers["x-goog-api-key"] == FakeServer.TEST_KEY && !it.path.contains("key=") })
            assertTrue(catalog.listingAvailable)
            assertEquals(listOf("gemini-3.8-flash", "gemini-2.5-flash", "gemma-4-27b-it"), catalog.models.map { it.id })
            assertEquals("gemini-3.8-flash", catalog.preselectedId)
            val flash = catalog.models[0]
            assertEquals("Gemini 3.8 Flash", flash.displayName)
            assertEquals(1_048_576L, flash.contextWindowTokens)
            assertEquals(65_536L, flash.maxOutputTokens)
            assertEquals(listOf("low", "medium", "high"), flash.reasoningOptions.map { it.id })
            assertNull(flash.defaultReasoningId)
            assertEquals(CoordinateConvention.Normalized1000, flash.coordinateConvention)
            assertTrue(catalog.models[1].reasoningOptions.isEmpty(), "Gemini 2.x: no thinkingLevel")
            assertTrue(catalog.models[2].reasoningOptions.isEmpty(), "no thinking flag")
            assertEquals("gemma-4-27b-it", catalog.models[2].displayName)
            // What the listing offered is what generate accepts.
            server.enqueue(doneStream)
            ok(client.generate(Fixtures.simple().copy(reasoning = "high")))
            assertTrue(server.requests.last().body.contains(""""thinkingLevel":"high""""))
        }
    }

    @Test
    fun modelListErrorsAreErrors() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(json(400, """{"error":{"code":400,"message":"API key not valid. Please pass a valid API key.","status":"INVALID_ARGUMENT"}}"""))
            assertIs<CloudError.InvalidKey>(err(server.gemini().listModels()))
        }
    }

    @Test
    fun connectionTestIsOneTinyGeneration() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                doneStream,
                json(404, """{"error":{"code":404,"message":"models/gemini-test is not found","status":"NOT_FOUND"}}"""),
                json(403, """{"error":{"code":403,"message":"Verification required.","status":"PERMISSION_DENIED"}}"""),
            )
            val client = server.gemini()
            assertEquals(ConnectionStatus.Works, client.testConnection())
            val probe = Json.parseToJsonElement(server.requests[0].body).jsonObject
            assertEquals("""{"maxOutputTokens":32}""", probe["generationConfig"].toString())
            assertEquals(JsonPrimitive(false), probe["store"], "the probe is not logged either")
            assertTrue(server.requests[0].path.endsWith(":streamGenerateContent?alt=sse"))
            assertIs<ConnectionStatus.ModelUnknown>(client.testConnection())
            assertIs<ConnectionStatus.KeyRejected>(client.testConnection())
        }
    }

    @Test
    fun createBuildsTheGeminiClientAtTheFixedHost() {
        val listed = thinking("gemini-3.8-flash")
        val client = ok(CloudClient.create(ProviderConfig.Gemini(FakeServer.TEST_KEY, "gemini-3.8-flash"), listed = listed))
        assertEquals(ProviderConfig.Gemini(FakeServer.TEST_KEY, "gemini-3.8-flash"), client.config)
        assertEquals(listOf("low", "medium", "high"), client.describe("gemini-3.8-flash").reasoningOptions.map { it.id })
        assertEquals("https://generativelanguage.googleapis.com/v1beta", ProviderConfig.Gemini.BASE_URL)
        assertEquals(BaseUrlVerdict.Secure, BaseUrlPolicy.evaluate(ProviderConfig.Gemini.BASE_URL, allowCleartextLan = false))
    }
}
