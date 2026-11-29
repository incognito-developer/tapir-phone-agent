package app.tapir.agent.llm.core

import java.io.ByteArrayInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Hub listing parser and the redirect / address rules of SafeHttp.
 *
 * Fixture: hub/gemma-4-E2B-it-litert-lm.json is the public model-info answer of
 * https://huggingface.co/api/models/litert-community/gemma-4-E2B-it-litert-lm/revision/2e12bfd869b2962984f97a1f2a26807316d534cc?blobs=true
 * (fetched 2026-11-22; Apache-2.0 repository).
 */
class HubAndHttpTest {
    private val repo = HubRepoId("litert-community", "gemma-4-E2B-it-litert-lm")

    @Test
    fun parsesTheRealListing() {
        val l = (Hub.parseListing(repo, resourceText("hub/gemma-4-E2B-it-litert-lm.json")) as LlmResult.Ok).value
        assertEquals("2e12bfd869b2962984f97a1f2a26807316d534cc", l.commit)
        assertFalse(l.gated)
        assertTrue(l.hasChatTemplateFile)
        assertFalse(l.hasTokenizerConfig)
        // Only .litertlm files are offered; .task, .pb, images, notebooks are not.
        assertTrue(l.files.all { it.path.endsWith(".litertlm") })
        assertEquals(9, l.files.size)
        val main = l.files.first { it.path == "gemma-4-E2B-it.litertlm" }
        assertEquals(2_588_147_712L, main.sizeBytes)
        assertEquals(BuiltInModels.E2B.sha256, main.sha256)
        assertEquals(FileHint.GENERAL, main.hint)
        assertEquals(FileHint.WEB, l.files.first { it.path == "gemma-4-E2B-it-web.litertlm" }.hint)
        assertEquals(FileHint.DEVICE_SPECIFIC, l.files.first { it.path.contains("Tensor_G5") }.hint)
        assertEquals(FileHint.DEVICE_SPECIFIC, l.files.first { it.path.contains("NPU") }.hint)
        assertEquals(FileHint.DEVICE_SPECIFIC, l.files.first { it.path.contains("Qualcomm") }.hint)
        assertEquals(FileHint.DEVICE_SPECIFIC, l.files.first { it.path.contains("intel_LNL") }.hint)
        // General files first.
        assertEquals(FileHint.GENERAL, l.files.first().hint)
        assertEquals(10, l.ignoredFiles)
    }

    @Test
    fun listingRejectsOrSanitisesHostileJson() {
        fun parse(s: String) = Hub.parseListing(repo, s)
        assertTrue(parse("not json") is LlmResult.Err)
        assertTrue(parse("{}") is LlmResult.Err) // no commit
        assertTrue(parse("""{"sha":"zz"}""") is LlmResult.Err)
        assertEquals(FailureKind.ACCESS_DENIED, (parse("""{"sha":"${"a".repeat(40)}","disabled":true}""") as LlmResult.Err).failure.kind)
        assertTrue((parse("""{"sha":"${"a".repeat(40)}","gated":"manual","siblings":[]}""") as LlmResult.Ok).value.gated)
        assertTrue((parse("""{"sha":"${"a".repeat(40)}","gated":"auto","siblings":[]}""") as LlmResult.Ok).value.gated)
        val hostile = """{"sha":"${"b".repeat(40)}","siblings":[
            {"rfilename":"../../etc/x.litertlm","size":5},
            {"rfilename":"/abs.litertlm","size":5},
            {"rfilename":"ok.litertlm","size":-1,"lfs":{"sha256":"NOTHEX","size":99999999999999999}},
            {"rfilename":"ok.litertlm","size":7},
            {"rfilename":"a\u202Egpj.litertlm","size":5},
            {"rfilename":"dir/b.litertlm","size":10,"lfs":{"sha256":"${"C".repeat(64)}","size":10}},
            {"rfilename":5},
            "junk"
        ]}"""
        val l = (parse(hostile) as LlmResult.Ok).value
        assertEquals(listOf("dir/b.litertlm", "ok.litertlm"), l.files.map { it.path }.sorted())
        val ok = l.files.first { it.path == "ok.litertlm" }
        assertNull(ok.sizeBytes) // absurd sizes are dropped, not trusted
        assertNull(ok.sha256)
        assertEquals("c".repeat(64), l.files.first { it.path == "dir/b.litertlm" }.sha256)
        // Deeply nested / huge input is refused by the JSON reader.
        assertTrue(parse("[".repeat(10_000)) is LlmResult.Err)
    }

    @Test
    fun hubStatusCodes() {
        assertNull(Hub.statusFailure(200, null))
        assertEquals(FailureKind.GATED, Hub.statusFailure(401, "GatedRepo"))
        assertEquals(FailureKind.GATED, Hub.statusFailure(403, "GatedRepo"))
        assertEquals(FailureKind.NOT_FOUND, Hub.statusFailure(401, null)) // missing or private
        assertEquals(FailureKind.NOT_FOUND, Hub.statusFailure(404, "EntryNotFound"))
        assertEquals(FailureKind.NOT_FOUND, Hub.statusFailure(404, "RevisionNotFound"))
        assertEquals(FailureKind.ACCESS_DENIED, Hub.statusFailure(403, null))
        assertEquals(FailureKind.SERVER_ERROR, Hub.statusFailure(503, null))
        assertEquals(FailureKind.SERVER_ERROR, Hub.statusFailure(429, null))
    }

    @Test
    fun tokenizerConfigTemplate() {
        val t = Hub.chatTemplateFromTokenizerConfig(resourceText("templates/qwen3_tokenizer_config.json"))
        assertEquals(resourceText("templates/qwen3.jinja"), t)
        assertEquals("B", Hub.chatTemplateFromTokenizerConfig("""{"chat_template":[{"name":"tool_use","template":"A"},{"name":"default","template":"B"}]}"""))
        assertNull(Hub.chatTemplateFromTokenizerConfig("""{"chat_template":5}"""))
        assertNull(Hub.chatTemplateFromTokenizerConfig("""{}"""))
        assertNull(Hub.chatTemplateFromTokenizerConfig("garbage"))
    }

    @Test
    fun hubClientReportsGatedAndMissingRepositories() {
        fun client(code: Int, xerr: String?) = HubClient(SafeHttp(FakeTransport { _, _ -> FakeResponse(code, listOfNotNull(xerr?.let { "X-Error-Code" to it }).toMap()) }, FakeResolver()))
        val a = HubAddress(HubRepoId("o", "n"))
        assertEquals(FailureKind.GATED, (client(401, "GatedRepo").listing(a) as LlmResult.Err).failure.kind)
        assertEquals(FailureKind.NOT_FOUND, (client(401, null).listing(a) as LlmResult.Err).failure.kind)
        assertEquals(FailureKind.NOT_FOUND, (client(404, "RepoNotFound").listing(a) as LlmResult.Err).failure.kind)
        // A listing that says gated is refused too (no tokens this round).
        val gated = HubClient(SafeHttp(FakeTransport { _, _ ->
            FakeResponse(200, emptyMap(), ByteArrayInputStream("""{"sha":"${"a".repeat(40)}","gated":"manual","siblings":[]}""".toByteArray()))
        }, FakeResolver()))
        assertEquals(FailureKind.GATED, (gated.listing(a) as LlmResult.Err).failure.kind)
    }

    @Test
    fun repoTemplateFetchUsesThePinnedCommit() {
        val commit = "2e12bfd869b2962984f97a1f2a26807316d534cc"
        val t = FakeTransport { u, _ ->
            if (u.endsWith("/resolve/$commit/chat_template.jinja")) FakeResponse(200, emptyMap(), ByteArrayInputStream("{{ x }}".toByteArray()))
            else FakeResponse(404)
        }
        val l = (Hub.parseListing(repo, resourceText("hub/gemma-4-E2B-it-litert-lm.json")) as LlmResult.Ok).value
        assertEquals("{{ x }}", (HubClient(SafeHttp(t, FakeResolver())).repoTemplate(l) as LlmResult.Ok).value)
        assertEquals(1, t.requests.size)
    }

    // ------------------------------------------------------------------------- SafeHttp

    @Test
    fun followsHttpsRedirectsAndRevalidatesEachHop() {
        val t = FakeTransport { u, _ ->
            when {
                u.startsWith("https://huggingface.co/") -> FakeResponse(302, mapOf("Location" to "https://cdn.example.net/blob?X-Amz-Signature=s"))
                u.startsWith("https://cdn.example.net/") -> FakeResponse(200)
                else -> FakeResponse(500)
            }
        }
        val ex = (SafeHttp(t, FakeResolver()).get(url("https://huggingface.co/o/n/resolve/x/f.litertlm")) as LlmResult.Ok).value
        assertEquals("cdn.example.net", ex.finalUrl.host)
        assertEquals(2, t.requests.size)
        // Every request asks for identity encoding and names a generic client.
        assertTrue(t.requests.all { it.second["Accept-Encoding"] == "identity" && it.second["User-Agent"] == "Tapir-llm/1" })
    }

    @Test
    fun refusesRedirectsToPlainHttpPrivateAddressesAndLoops() {
        fun redirectTo(loc: String) = FakeTransport { _, _ -> FakeResponse(302, mapOf("Location" to loc)) }
        fun kind(t: HttpTransport, r: HostResolver = FakeResolver()) = (SafeHttp(t, r).get(url("https://huggingface.co/x")) as LlmResult.Err).failure.kind
        assertEquals(FailureKind.INSECURE_URL, kind(redirectTo("http://cdn.example.net/x")))
        assertEquals(FailureKind.PRIVATE_ADDRESS, kind(redirectTo("https://10.0.0.5/x")))
        assertEquals(FailureKind.PRIVATE_ADDRESS, kind(redirectTo("https://[::1]/x")))
        assertEquals(FailureKind.PRIVATE_ADDRESS, kind(redirectTo("https://nas.local/x")))
        assertEquals(FailureKind.INVALID_ADDRESS, kind(redirectTo("file:///sdcard/x")))
        assertEquals(FailureKind.TOO_MANY_REDIRECTS, kind(redirectTo("https://huggingface.co/x")))
        assertEquals(FailureKind.SERVER_ERROR, kind(FakeTransport { _, _ -> FakeResponse(302) })) // no Location
        // A public-looking name that resolves to a private address (DNS rebinding) is refused
        // before any connection is made.
        val t = FakeTransport { _, _ -> FakeResponse(200) }
        assertEquals(FailureKind.PRIVATE_ADDRESS, kind(t, FakeResolver(mapOf("huggingface.co" to "192.168.1.20"))))
        assertEquals(0, t.requests.size)
        val t2 = redirectTo("https://evil.example.net/x")
        assertEquals(FailureKind.PRIVATE_ADDRESS, kind(t2, FakeResolver(mapOf("evil.example.net" to "127.0.0.1"))))
        assertEquals(1, t2.requests.size)
    }

    @Test
    fun smallReadsAreCapped() {
        val t = FakeTransport { _, _ -> FakeResponse(200, emptyMap(), ByteArrayInputStream(ByteArray(2000))) }
        assertEquals(FailureKind.TOO_LARGE, (SafeHttp(t, FakeResolver()).getSmall(url("https://example.com/x"), 1000) as LlmResult.Err).failure.kind)
        val declared = FakeTransport { _, _ -> FakeResponse(200, mapOf("Content-Length" to "999999999")) }
        assertEquals(FailureKind.TOO_LARGE, (SafeHttp(declared, FakeResolver()).getSmall(url("https://example.com/x"), 1000) as LlmResult.Err).failure.kind)
    }

    // ----------------------------------------------------------------------------- JSON

    @Test
    fun jsonRoundTripAndStrictness() {
        val v = Json.parse("""{"a":[1,2.5,"x\u00e9\n",true,null,{"b":-3}],"c":"\ud83d\ude00"}""")
        assertEquals(v, Json.parse(Json.write(v)))
        for (bad in listOf("{", "[1,]", "{\"a\":1,}", "01", "1 2", "\"\u0001\"", "\"\\x\"", "nul", "{\"a\" 1}")) {
            assertTrue(runCatching { Json.parse(bad) }.isFailure, bad)
        }
        assertTrue(runCatching { Json.parse("[".repeat(100) + "]".repeat(100)) }.isFailure)
        assertTrue(runCatching { Json.parse("\"" + "a".repeat(100) + "\"", maxChars = 50) }.isFailure)
    }
}
