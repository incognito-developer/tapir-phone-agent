package app.tapir.agent.brain

import app.tapir.agent.cloud.CloudClient
import app.tapir.agent.cloud.CloudError
import app.tapir.agent.cloud.CloudEvent
import app.tapir.agent.cloud.CloudRequest
import app.tapir.agent.cloud.CloudResult
import app.tapir.agent.cloud.ConnectionStatus
import app.tapir.agent.cloud.ModelCatalog
import app.tapir.agent.cloud.ProviderConfig
import app.tapir.agent.cloud.CloudReply
import app.tapir.agent.cloud.ImageLimits
import app.tapir.agent.cloud.ImageMediaType
import app.tapir.agent.cloud.ModelInfo
import app.tapir.agent.cloud.NetworkProblem
import app.tapir.agent.cloud.ReasoningOption
import app.tapir.agent.cloud.Usage
import app.tapir.agent.pilot.BrainFailure
import app.tapir.agent.pilot.BrainRequest
import app.tapir.agent.pilot.BrainResult
import app.tapir.agent.pilot.CoordinateConvention
import app.tapir.agent.pilot.Part
import app.tapir.agent.pilot.Role
import app.tapir.agent.pilot.Screenshot
import app.tapir.agent.pilot.StopReason
import app.tapir.agent.pilot.TokenUsage
import app.tapir.agent.pilot.ToolSpec
import app.tapir.agent.pilot.Turn
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import app.tapir.agent.cloud.CoordinateConvention as CloudCoordinates
import app.tapir.agent.cloud.Part as CloudPart
import app.tapir.agent.cloud.Role as CloudRole
import app.tapir.agent.cloud.StopReason as CloudStop
import app.tapir.agent.cloud.ToolCall as CloudCall

class CloudMappingTest {
    private fun info(
        coordinates: CloudCoordinates = CloudCoordinates.ImagePixels,
        maxOutput: Long? = 64_000,
        reasoning: List<ReasoningOption> = listOf(ReasoningOption("low", "Low"), ReasoningOption("high", "High")),
    ) = ModelInfo(
        id = "claude-opus-5-5",
        displayName = "Claude Opus 5.5",
        contextWindowTokens = 200_000,
        maxOutputTokens = maxOutput,
        supportsImages = true,
        reasoningOptions = reasoning,
        defaultReasoningId = "high",
        coordinateConvention = coordinates,
        imageLimits = ImageLimits(1568, 1568, 5_000_000),
    )

    private val shot = Screenshot(byteArrayOf(1, 2, 3), "image/jpeg", 720, 1560)

    private fun request(reasoning: String?, maxOutput: Int = 4_096) = BrainRequest(
        system = "sys",
        tools = listOf(ToolSpec("tap", "Tap", JsonObject(mapOf("type" to JsonPrimitive("object"))))),
        turns = listOf(
            Turn(Role.USER, listOf(Part.Text("stable", endsStablePrefix = true), Part.Image(shot), Part.Text("now"))),
            Turn(Role.ASSISTANT, listOf(Part.Text("ok"))),
        ),
        reasoning = reasoning,
        maxOutputTokens = maxOutput,
    )

    @Test
    fun profileFollowsTheModelsCoordinates() {
        val pixels = CloudMapping.profileFor(info(CloudCoordinates.ImagePixels))
        assertEquals(CoordinateConvention.PIXELS, pixels.coordinates)
        assertEquals(2, pixels.screenshots)
        assertEquals(CoordinateConvention.NORMALISED_1000, CloudMapping.profileFor(info(CloudCoordinates.Normalized1000)).coordinates)
    }

    @Test
    fun requestKeepsPartsPrefixAndImageType() {
        val r = CloudMapping.request(request("step"), "high", info(), raiseOutputForReasoning = true)
        assertEquals("sys", r.system)
        assertTrue(r.promptCaching)
        assertEquals(listOf(CloudRole.User, CloudRole.Assistant), r.turns.map { it.role })
        val parts = r.turns.first().parts
        assertEquals(CloudPart.Text("stable", true), parts[0])
        val image = parts[1] as CloudPart.Image
        assertEquals(ImageMediaType.Jpeg, image.mediaType)
        assertEquals(720, image.width)
        assertEquals(1560, image.height)
        assertEquals(CloudPart.Text("now", false), parts[2])
        assertEquals(listOf("tap"), r.tools.map { it.name })
        assertFalse(r.tools.single().strict)
    }

    @Test
    fun reasoningOnlyOnStepCallsAndOnlyIfOffered() {
        assertEquals("high", CloudMapping.request(request("step"), "high", info(), true).reasoning)
        // The summary call (no marker) goes without.
        assertNull(CloudMapping.request(request(null), "high", info(), true).reasoning)
        // A saved level the model does not offer is not sent.
        assertNull(CloudMapping.request(request("step"), "ultra", info(), true).reasoning)
        assertNull(CloudMapping.request(request("step"), null, info(), true).reasoning)
    }

    @Test
    fun outputTokensRaisedForReasoningAndCappedByTheModel() {
        assertEquals(CloudBrain.REASONING_OUTPUT_TOKENS, CloudMapping.request(request("step"), "high", info(), true).maxOutputTokens)
        assertEquals(4_096, CloudMapping.request(request(null), "high", info(), true).maxOutputTokens)
        assertEquals(4_096, CloudMapping.request(request("step"), null, info(), false).maxOutputTokens)
        assertEquals(8_000, CloudMapping.outputTokens(4_096, step = true, raise = true, modelMax = 8_000))
        assertEquals(2_000, CloudMapping.outputTokens(4_096, step = false, raise = true, modelMax = 2_000))
        assertEquals(4_096, CloudMapping.outputTokens(4_096, step = false, raise = false, modelMax = null))
    }

    @Test
    fun mediaTypes() {
        assertEquals(ImageMediaType.Png, CloudMapping.mediaType("image/png"))
        assertEquals(ImageMediaType.Jpeg, CloudMapping.mediaType("IMAGE/JPEG"))
        assertFailsWith<IllegalArgumentException> { CloudMapping.mediaType("image/gif") }
    }

    private fun reply(stop: CloudStop, calls: List<CloudCall> = listOf(CloudCall("1", "tap", JsonObject(emptyMap())))) =
        CloudReply("thinking", "answer", calls, Usage(10, 20, 30, 40), stop, "claude-opus-5-5")

    @Test
    fun replyMapsThoughtAnswerCallsAndUsage() {
        val r = CloudMapping.reply(reply(CloudStop.ToolUse))
        assertEquals("thinking", r.thought)
        assertEquals("answer", r.answer)
        assertEquals(listOf("tap"), r.toolCalls.map { it.name })
        assertEquals(TokenUsage(10, 20, 30, 40), r.usage)
        assertEquals(StopReason.TOOL_USE, r.stopReason)
        assertEquals(StopReason.END_TURN, CloudMapping.reply(reply(CloudStop.EndTurn, emptyList())).stopReason)
        // Some servers end the turn with calls in it: they are tool calls.
        assertEquals(StopReason.TOOL_USE, CloudMapping.reply(reply(CloudStop.EndTurn)).stopReason)
        assertEquals(StopReason.OTHER, CloudMapping.reply(reply(CloudStop.Other("pause"))).stopReason)
        assertEquals(TokenUsage.ZERO, CloudMapping.reply(reply(CloudStop.EndTurn).copy(usage = null)).usage)
    }

    @Test
    fun refusalReachesTheUserAndRunsNothing() {
        val r = CloudMapping.reply(reply(CloudStop.Refusal("cyber", "I can't help with that.")))
        assertEquals(StopReason.REFUSAL, r.stopReason)
        assertEquals("I can't help with that.", r.answer)
        assertTrue(r.toolCalls.isEmpty())
        // Without an explanation the model's own text stands.
        assertEquals("answer", CloudMapping.reply(reply(CloudStop.Refusal(null, " "))).answer)
    }

    @Test
    fun cutOffReplyRunsNoCalls() {
        val r = CloudMapping.reply(reply(CloudStop.MaxTokens))
        assertEquals(StopReason.MAX_TOKENS, r.stopReason)
        assertTrue(r.toolCalls.isEmpty())
    }

    @Test
    fun everyErrorBecomesAFailure() {
        val cases = mapOf(
            CloudError.InvalidKey("k") to BrainFailure.AUTH,
            CloudError.PermissionDenied("p") to BrainFailure.AUTH,
            CloudError.ModelNotFound("m") to BrainFailure.MODEL_UNAVAILABLE,
            CloudError.RateLimited(1_000, "r") to BrainFailure.RATE_LIMITED,
            CloudError.QuotaExceeded("q") to BrainFailure.QUOTA,
            CloudError.ServerError(529, true, "s") to BrainFailure.OVERLOADED,
            CloudError.Network(NetworkProblem.Timeout, "n") to BrainFailure.NETWORK,
            CloudError.BadRequest("b") to BrainFailure.BAD_REQUEST,
            CloudError.MalformedResponse("x") to BrainFailure.BAD_REQUEST,
            CloudError.ContextTooLong("c") to BrainFailure.CONTEXT_TOO_LONG,
            CloudError.Cancelled to BrainFailure.CANCELLED,
        )
        cases.forEach { (e, f) -> assertEquals(f, CloudMapping.failure(e), e.toString()) }
    }

    @Test
    fun detailNamesTheErrorAndIsShort() {
        assertEquals("ServerError http=529 overloaded=true: busy", CloudMapping.detail(CloudError.ServerError(529, true, "busy")))
        assertEquals("RateLimited retryAfter=2000ms: slow down", CloudMapping.detail(CloudError.RateLimited(2_000, "slow down")))
        assertEquals("Network Timeout: t", CloudMapping.detail(CloudError.Network(NetworkProblem.Timeout, "t")))
        assertTrue(CloudMapping.detail(CloudError.BadRequest("x".repeat(1_000))).length < 340)
    }

    @Test
    fun sizeLimitsComeFromTheModelsImageLimits() {
        val l = CloudMapping.sizeLimits(ImageLimits(1568, 1568, 4_000_000))!!
        assertEquals(1568, l.maxLongEdge)
        assertEquals(1568L * 750, l.maxPixels)
        assertEquals(3_000_000L, l.maxBytes)
        assertNull(CloudMapping.sizeLimits(null))
    }

    private class FakeClient(var result: CloudResult<CloudReply>) : CloudClient {
        var last: CloudRequest? = null
        override val config: ProviderConfig = ProviderConfig.Claude("test-key-not-real", "claude-opus-5-5")
        override suspend fun generate(request: CloudRequest, onEvent: (CloudEvent) -> Unit): CloudResult<CloudReply> {
            last = request
            return result
        }
        override suspend fun listModels(): CloudResult<ModelCatalog> = error("not used")
        override fun describe(modelId: String): ModelInfo = error("not used")
        override suspend fun testConnection(): ConnectionStatus = error("not used")
    }

    @Test
    fun brainSendsTheUsersReasoningAndReportsUsage() = runTest {
        val client = FakeClient(CloudResult.Ok(reply(CloudStop.ToolUse)))
        val seen = mutableListOf<Pair<String, Usage>>()
        val brain = CloudBrain(client, info(), "low", raiseOutputForReasoning = true) { m, u -> seen += m to u }
        val r = brain.call(request("step")) as BrainResult.Reply
        assertEquals(StopReason.TOOL_USE, r.stopReason)
        assertEquals("low", client.last!!.reasoning)
        assertEquals(listOf("claude-opus-5-5" to Usage(10, 20, 30, 40)), seen)
        assertFalse(brain.toString().contains("test-key"))
    }

    /** Says what it used so far, then hangs until the caller cancels. */
    private class CutClient(private val soFar: List<CloudEvent>) : CloudClient {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        override val config: ProviderConfig = ProviderConfig.Claude("test-key-not-real", "claude-opus-5-5")
        override suspend fun generate(request: CloudRequest, onEvent: (CloudEvent) -> Unit): CloudResult<CloudReply> {
            soFar.forEach(onEvent)
            started.complete(Unit)
            kotlinx.coroutines.awaitCancellation()
        }
        override suspend fun listModels(): CloudResult<ModelCatalog> = error("not used")
        override fun describe(modelId: String): ModelInfo = error("not used")
        override suspend fun testConnection(): ConnectionStatus = error("not used")
    }

    @Test
    fun aCallCutOffCountsWhatTheStreamSaidItUsedUpToTheCut() = runTest {
        val client = CutClient(
            listOf(
                CloudEvent.UsageSoFar(Usage(5, 1, 0, 0)),
                CloudEvent.Retrying(2, 0, CloudError.Network(NetworkProblem.ConnectionLost, "x")),
                CloudEvent.UsageSoFar(Usage(120, 1, 3000, 900)),
                CloudEvent.AnswerDelta("Tapping"),
            ),
        )
        val seen = mutableListOf<Pair<String, Usage>>()
        val brain = CloudBrain(client, info(), null, true) { m, u -> seen += m to u }
        val job = launch { brain.call(request("step")) }
        client.started.await()
        job.cancel()
        job.join()
        // The attempt that was cut, once; the one before the retry is not counted.
        assertEquals(listOf("claude-opus-5-5" to Usage(120, 1, 3000, 900)), seen)
    }

    @Test
    fun aCallCutOffBeforeTheProviderSaidAnythingCountsNothing() = runTest {
        val client = CutClient(listOf(CloudEvent.AnswerDelta("Tap")))
        val seen = mutableListOf<Pair<String, Usage>>()
        val brain = CloudBrain(client, info(), null, true) { m, u -> seen += m to u }
        val job = launch { brain.call(request("step")) }
        client.started.await()
        job.cancel()
        job.join()
        assertTrue(seen.isEmpty())
    }

    @Test
    fun brainTurnsErrorsIntoFailuresWithDetail() = runTest {
        val brain = CloudBrain(FakeClient(CloudResult.Err(CloudError.QuotaExceeded("no credit"))), info(), null, true)
        val r = brain.call(request("step")) as BrainResult.Failed
        assertEquals(BrainFailure.QUOTA, r.failure)
        assertTrue(r.detail!!.contains("QuotaExceeded"))
    }

    @Test
    fun detailSaysWhetherTheServerAnsweredAndWithWhichStatus() {
        assertEquals("BadRequest http=400: messages.0.content: bad", CloudMapping.detail(CloudError.BadRequest("messages.0.content: bad", 400)))
        // Found locally (request checks, an option the model does not offer): no status.
        assertEquals("BadRequest: Reasoning option 'x' is not offered for m", CloudMapping.detail(CloudError.BadRequest("Reasoning option 'x' is not offered for m")))
        assertEquals("MalformedResponse: bad SSE", CloudMapping.detail(CloudError.MalformedResponse("bad SSE")))
        assertEquals("ServerError http=529 overloaded=true: Overloaded", CloudMapping.detail(CloudError.ServerError(529, true, "Overloaded")))
        assertEquals("ServerError in-stream overloaded=false: oops", CloudMapping.detail(CloudError.ServerError(null, false, "oops")))
        assertEquals("RateLimited http=429 retryAfter=2000ms: slow", CloudMapping.detail(CloudError.RateLimited(2000, "slow", 429)))
        assertEquals("InvalidKey http=401: no", CloudMapping.detail(CloudError.InvalidKey("no", 401)))
        assertEquals("InvalidKey: No Anthropic API key is set", CloudMapping.detail(CloudError.InvalidKey("No Anthropic API key is set")))
    }

    /**
     * The real client against a local server (127.0.0.1, never a real API): a provider message
     * that echoes the key arrives in the failure's detail with the key redacted.
     */
    @Test
    fun aKeyInTheProvidersMessageIsRedactedBeforeItReachesTheFailure() = runTest {
        val key = "sk-proj-FAKEfake0123456789FAKEfake"
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { ex ->
            ex.requestBody.readBytes()
            val body = """{"error":{"message":"Invalid header Authorization: Bearer $key (key $key)","type":"invalid_request_error","code":null}}""".toByteArray()
            ex.responseHeaders.add("content-type", "application/json")
            ex.sendResponseHeaders(400, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val config = ProviderConfig.OpenAiCompatible("http://127.0.0.1:${server.address.port}/v1", apiKey = key, modelId = "m", allowCleartextLan = true)
            val client = (CloudClient.create(config) as CloudResult.Ok).value
            val brain = CloudBrain(client, client.describe("m"), null, raiseOutputForReasoning = false)
            val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { brain.call(request(null).copy(turns = listOf(Turn(Role.USER, listOf(Part.Text("hi")))))) } as BrainResult.Failed
            assertEquals(BrainFailure.BAD_REQUEST, r.failure)
            val detail = r.detail!!
            assertTrue(detail.startsWith("BadRequest http=400: "), detail)
            assertFalse(detail.contains(key), detail)
            assertFalse(detail.contains(key.substring(8, 24)), detail)
            assertTrue(detail.contains("[redacted]"), detail)
            // The pause reason the pilot builds from it carries the same, redacted text.
            assertFalse(app.tapir.agent.pilot.PauseReason.BrainFailed(r.failure, r.detail).toString().contains(key))
        } finally {
            server.stop(0)
        }
    }
}
