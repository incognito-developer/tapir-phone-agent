package app.tapir.agent.cloud

import app.tapir.agent.cloud.FakeServer.Companion.json
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelsTest {

    private fun <T> ok(result: CloudResult<T>): T {
        assertIs<CloudResult.Ok<T>>(result, "expected Ok, got $result")
        return result.value
    }

    private val effortCaps = """"effort":{"supported":true,"low":{"supported":true},"medium":{"supported":true},"high":{"supported":true},"xhigh":{"supported":false},"max":{"supported":true}}"""

    @Test
    fun claudeListingWithCapabilitiesAndPagination() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                json(
                    200,
                    """{"data":[{"type":"model","id":"claude-sonnet-5-5","display_name":"Claude Sonnet 5.5","max_input_tokens":1000000,"max_tokens":128000,
                       "capabilities":{"image_input":{"supported":true},"thinking":{"supported":true,"types":{"adaptive":{"supported":true}}},$effortCaps}}],
                       "has_more":true,"first_id":"claude-sonnet-5-5","last_id":"claude-sonnet-5-5"}""",
                ),
                json(
                    200,
                    """{"data":[{"type":"model","id":"claude-opus-5-5","display_name":"Claude Opus 5.5","max_input_tokens":1000000,"max_tokens":128000},
                       {"type":"model","id":"claude-haiku-4-5-20251001","display_name":"Claude Haiku 4.5"}],"has_more":false,"last_id":"claude-haiku-4-5-20251001"}""",
                ),
            )
            val catalog = ok(server.claude().listModels())
            assertEquals(listOf("/v1/models?limit=1000", "/v1/models?limit=1000&after_id=claude-sonnet-5-5"), server.requests.map { it.path })
            assertTrue(catalog.listingAvailable)
            assertEquals("claude-opus-5-5", catalog.preselectedId)
            val sonnet = catalog.models[0]
            assertEquals("Claude Sonnet 5.5", sonnet.displayName)
            assertEquals(1_000_000L, sonnet.contextWindowTokens)
            assertEquals(128_000L, sonnet.maxOutputTokens)
            assertEquals(true, sonnet.supportsImages)
            assertEquals(listOf("low", "medium", "high", "max"), sonnet.reasoningOptions.map { it.id })
            assertEquals(CoordinateConvention.ImagePixels, sonnet.coordinateConvention)
            assertEquals(2576, sonnet.imageLimits!!.maxLongEdgePx)
            val opus = catalog.models[1]
            assertEquals(listOf("low", "medium", "high", "xhigh", "max"), opus.reasoningOptions.map { it.id })
            assertEquals("medium", opus.defaultReasoningId)
            val haiku = catalog.models[2]
            assertTrue(haiku.reasoningOptions.isEmpty(), "Haiku 4.5 takes no effort and no 'off' is invented")
            assertEquals(1568, haiku.imageLimits!!.maxLongEdgePx)
            assertEquals("2026-10-21", server.requests[0].headers["anthropic-version"])
        }
    }

    @Test
    fun claudeListingDrivesRequestShape() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                json(200, """{"data":[{"id":"claude-sonnet-5-5","capabilities":{"thinking":{"types":{"adaptive":{"supported":true}}},$effortCaps}}],"has_more":false}"""),
            )
            val client = server.claude(model = "claude-sonnet-5-5")
            ok(client.listModels())
            // xhigh is not offered by this (fake) listing, so it is rejected locally.
            val err = assertIs<CloudResult.Err>(client.generate(Fixtures.simple().copy(reasoning = "xhigh"))).error
            assertIs<CloudError.BadRequest>(err)
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun openAiListingPresentAndMissing() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                json(200, """{"object":"list","data":[{"id":"gpt-test","object":"model","owned_by":"x"},{"id":"models/gemini-x","context_length":32768,"name":"Gemini X"}]}"""),
            )
            val catalog = ok(server.openAi().listModels())
            assertEquals("/v1/models", server.requests.single().path)
            assertTrue(catalog.listingAvailable)
            assertEquals("gpt-test", catalog.preselectedId)
            assertEquals(32768L, catalog.models[1].contextWindowTokens)
            assertEquals("Gemini X", catalog.models[1].displayName)
            assertEquals(CoordinateConvention.Normalized1000, catalog.models[0].coordinateConvention)
            assertNull(catalog.models[0].imageLimits)
            assertEquals(listOf("low", "medium", "high"), catalog.models[0].reasoningOptions.map { it.id })
        }
        for (missing in listOf(json(404, """{"error":"not found"}"""), json(405, ""), FakeServer.sse("data: x\n\n"))) {
            FakeServer().use { server ->
                server.enqueue(missing)
                val catalog = ok(server.openAi().listModels())
                assertFalse(catalog.listingAvailable)
                assertTrue(catalog.models.isEmpty())
            }
        }
        FakeServer().use { server ->
            server.enqueue(json(401, """{"error":{"message":"bad key"}}"""))
            assertIs<CloudError.InvalidKey>(assertIs<CloudResult.Err>(server.openAi().listModels()).error)
        }
    }

    @Test
    fun claudeConnectionTest() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                json(200, """{"id":"claude-opus-5-5","display_name":"Claude Opus 5.5"}"""),
                json(401, """{"type":"error","error":{"type":"authentication_error","message":"invalid bearer"}}"""),
                json(401, """{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key"}}"""),
                json(404, """{"type":"error","error":{"type":"not_found_error","message":"model: nope"}}"""),
            )
            val client = server.claude()
            assertEquals(ConnectionStatus.Works, client.testConnection())
            assertEquals(ConnectionStatus.KeyRejected("invalid x-api-key"), client.testConnection())
            assertEquals(ConnectionStatus.ModelUnknown("model: nope"), client.testConnection())
            assertEquals("/v1/models/claude-opus-5-5", server.requests[0].path)
            assertIs<ConnectionStatus.KeyRejected>(server.claude(key = "").testConnection())
        }
    }

    @Test
    fun openAiConnectionTestProbesWhenTheListingLacksTheModel() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                json(404, """{"error":"no such endpoint"}"""),
                FakeServer.sse("data: {\"choices\":[{\"delta\":{\"content\":\"OK\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"),
            )
            assertEquals(ConnectionStatus.Works, server.openAi().testConnection())
            assertEquals(listOf("/v1/models", "/v1/chat/completions"), server.requests.map { it.path })
        }
        FakeServer().use { server ->
            server.enqueue(
                json(200, """{"data":[{"id":"other"}]}"""),
                json(404, """{"error":{"message":"The model `gpt-test` does not exist","code":"model_not_found"}}"""),
            )
            assertIs<ConnectionStatus.ModelUnknown>(server.openAi().testConnection())
        }
    }

    @Test
    fun describeWithoutNetwork() {
        val claude = CloudClient.create(ProviderConfig.Claude("k")).valueOrNull()!!
        assertEquals(listOf("low", "medium", "high", "max"), claude.describe("claude-opus-4-6").reasoningOptions.map { it.id })
        assertEquals("high", claude.describe("claude-fable-5-2").defaultReasoningId)
        val oa = CloudClient.create(ProviderConfig.OpenAiCompatible("https://llm.example/v1", modelId = "local")).valueOrNull()!!
        assertEquals(CoordinateConvention.Normalized1000, oa.describe("local").coordinateConvention)
    }

    @Test
    fun theBrainsClientAcceptsExactlyTheEffortsTheListingOffered() = runBlocking<Unit> {
        // The built-in table has no "xhigh" for Opus 4.6; a listing that offers it wins.
        val listed = ModelInfo(
            id = "claude-opus-4-6", displayName = "Opus 4.6", contextWindowTokens = null, maxOutputTokens = null,
            supportsImages = true, reasoningOptions = listOf(ReasoningOption("high", "High"), ReasoningOption("xhigh", "Extra high")),
            defaultReasoningId = "high", coordinateConvention = CoordinateConvention.ImagePixels, imageLimits = null,
        )
        val xhigh = Fixtures.simple().copy(reasoning = "xhigh")
        FakeServer().use { server ->
            server.enqueue(json(400, """{"type":"error","error":{"type":"invalid_request_error","message":"stop here"}}"""))
            val error = assertIs<CloudError.BadRequest>(assertIs<CloudResult.Err>(server.claude(model = "claude-opus-4-6", known = listed).generate(xhigh)).error)
            assertEquals(400, error.httpStatus, "sent, and answered by the server")
            assertTrue("\"effort\":\"xhigh\"" in server.requests.single().body)
        }
        FakeServer().use { server ->
            // An effort the listing did not offer is refused before anything is sent ("max" is in the table).
            val max = Fixtures.simple().copy(reasoning = "max")
            val error = assertIs<CloudError.BadRequest>(assertIs<CloudResult.Err>(server.claude(model = "claude-opus-4-6", known = listed).generate(max)).error)
            assertNull(error.httpStatus)
            assertTrue(server.requests.isEmpty())
            // Without the listing, the table decides.
            assertNull(assertIs<CloudError.BadRequest>(assertIs<CloudResult.Err>(server.claude(model = "claude-opus-4-6").generate(xhigh)).error).httpStatus)
            assertTrue(server.requests.isEmpty())
        }
    }
}
