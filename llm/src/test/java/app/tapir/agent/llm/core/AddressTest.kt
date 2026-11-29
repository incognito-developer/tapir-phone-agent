package app.tapir.agent.llm.core

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** URL and repository-address validation, including hostile input. */
class AddressTest {
    private fun kind(r: LlmResult<*>) = (r as? LlmResult.Err)?.failure?.kind

    @Test
    fun acceptsPlainHttpsUrls() {
        val u = url("https://Example.COM./models/a%20b.litertlm?sig=secret")
        assertEquals("example.com", u.host)
        assertEquals("a b.litertlm", u.lastPathSegment)
        assertEquals("https://example.com/…", u.toString())
        assertFalse(u.toString().contains("secret"))
        assertEquals("https://example.com/models/a%20b.litertlm?sig=secret", u.toUrlString())
    }

    @Test
    fun refusesHostileUrls() {
        val cases = mapOf(
            "http://example.com/m.litertlm" to FailureKind.INSECURE_URL,
            "ftp://example.com/m" to FailureKind.INVALID_ADDRESS,
            "file:///etc/passwd" to FailureKind.INVALID_ADDRESS,
            "javascript:alert(1)" to FailureKind.INVALID_ADDRESS,
            "https://user:pw@example.com/m" to FailureKind.INVALID_ADDRESS,
            "https://example.com@evil.com/m" to FailureKind.INVALID_ADDRESS,
            "https://example.com:8443/m" to FailureKind.INVALID_ADDRESS,
            "https://localhost/m" to FailureKind.PRIVATE_ADDRESS,
            "https://printer.local/m" to FailureKind.PRIVATE_ADDRESS,
            "https://router.lan/m" to FailureKind.PRIVATE_ADDRESS,
            "https://metadata.google.internal/m" to FailureKind.PRIVATE_ADDRESS,
            "https://127.0.0.1/m" to FailureKind.PRIVATE_ADDRESS,
            "https://10.1.2.3/m" to FailureKind.PRIVATE_ADDRESS,
            "https://169.254.169.254/latest" to FailureKind.PRIVATE_ADDRESS,
            "https://192.168.0.1/m" to FailureKind.PRIVATE_ADDRESS,
            "https://100.64.0.1/m" to FailureKind.PRIVATE_ADDRESS,
            "https://0.0.0.0/m" to FailureKind.PRIVATE_ADDRESS,
            "https://[::1]/m" to FailureKind.PRIVATE_ADDRESS,
            "https://[::ffff:127.0.0.1]/m" to FailureKind.PRIVATE_ADDRESS,
            "https://[fe80::1%25wlan0]/m" to FailureKind.PRIVATE_ADDRESS,
            "https://[fd00::1]/m" to FailureKind.PRIVATE_ADDRESS,
            "https://2130706433/m" to FailureKind.INVALID_ADDRESS,
            "https://127.1/m" to FailureKind.INVALID_ADDRESS,
            "https://0x7f.0.0.1/m" to FailureKind.INVALID_ADDRESS,
            "https://exa mple.com/m" to FailureKind.INVALID_ADDRESS,
            "https://exаmple.com/m" to FailureKind.INVALID_ADDRESS, // Cyrillic a
            "https://example.com/‮exe.litertlm" to FailureKind.INVALID_ADDRESS,
            "https://example.com\\@evil.com/" to FailureKind.INVALID_ADDRESS,
            "https://singlelabel/m" to FailureKind.INVALID_ADDRESS,
            "https://-bad-.com/m" to FailureKind.INVALID_ADDRESS,
            "" to FailureKind.INVALID_ADDRESS,
            "https://example.com/" + "a".repeat(5000) to FailureKind.INVALID_ADDRESS,
        )
        for ((input, expected) in cases) assertEquals(expected, kind(SafeUrl.parse(input)), input)
    }

    @Test
    fun addressPolicy() {
        fun pub(s: String) = AddressPolicy.isPublic(InetAddress.getByName(s))
        assertTrue(pub("8.8.8.8"))
        assertTrue(pub("2606:4700::1111"))
        for (p in listOf("127.0.0.1", "10.0.0.1", "172.16.0.1", "172.31.255.255", "192.168.1.1", "169.254.1.1", "100.100.1.1",
            "0.1.2.3", "224.0.0.1", "255.255.255.255", "198.18.0.1", "192.0.2.1", "203.0.113.9",
            "::1", "::", "fe80::1", "fc00::1", "ff02::1", "2001:db8::1", "2001:0:1::1", "64:ff9b::a00:1", "2002:a00:1::1", "::ffff:10.0.0.1")) {
            assertFalse(pub(p), p)
        }
        assertTrue(pub("64:ff9b::808:808")) // NAT64 of 8.8.8.8
        assertTrue(pub("172.32.0.1"))
    }

    @Test
    fun redirectsAreRevalidated() {
        val base = url("https://huggingface.co/a/b/resolve/main/f.litertlm")
        assertEquals("https://huggingface.co/api/resolve-cache/x", (base.resolveRedirect("/api/resolve-cache/x") as LlmResult.Ok).value.toUrlString())
        assertEquals("cdn.example.net", (base.resolveRedirect("https://cdn.example.net/f?X-Sig=1") as LlmResult.Ok).value.host)
        assertEquals(FailureKind.INSECURE_URL, kind(base.resolveRedirect("http://cdn.example.net/f")))
        assertEquals(FailureKind.PRIVATE_ADDRESS, kind(base.resolveRedirect("https://192.168.1.10/f")))
        assertEquals(FailureKind.PRIVATE_ADDRESS, kind(base.resolveRedirect("https://localhost/f")))
        assertEquals(FailureKind.INVALID_ADDRESS, kind(base.resolveRedirect("file:///data/data/x")))
        assertEquals(FailureKind.INVALID_ADDRESS, kind(base.resolveRedirect("")))
    }

    @Test
    fun hubAddresses() {
        fun addr(s: String) = (Hub.parseAddress(s) as LlmResult.Ok).value
        assertEquals(HubAddress(HubRepoId("litert-community", "gemma-4-E2B-it-litert-lm")), addr("litert-community/gemma-4-E2B-it-litert-lm"))
        assertEquals(HubAddress(HubRepoId("o", "n")), addr("https://huggingface.co/o/n"))
        assertEquals(HubAddress(HubRepoId("o", "n"), "main"), addr("https://hf.co/o/n/tree/main"))
        assertEquals(HubAddress(HubRepoId("o", "n"), "main", "sub/m.litertlm"), addr("https://huggingface.co/o/n/blob/main/sub/m.litertlm"))
        assertEquals(HubAddress(HubRepoId("o", "n"), "abc123", "m.litertlm"), addr("https://www.huggingface.co/o/n/resolve/abc123/m.litertlm?download=true"))
        assertEquals(HubAddress(HubRepoId("o", "n"), "main", "a b.litertlm"), addr("https://huggingface.co/o/n/resolve/main/a%20b.litertlm"))
    }

    @Test
    fun hubAddressesRefuseHostileInput() {
        val bad = listOf(
            "", "o", "o/n?x=1", "o/n#frag", "o:n/x", "../etc/passwd", "o/..", "o/n/blob/main/../../x",
            "o/n/resolve/main/%2e%2e/x", "o/n/resolve/main/a%2Fb", "o/n/resolve/main/a%00b", "o/n/resolve/..%2f/x",
            "datasets/o/n", "spaces/o/n", "https://evil.com/o/n", "http://huggingface.co/o/n", "https://huggingface.co.evil.com/o/n",
            "o/n/raw/main/x", "-o/n", "o/n-", "o--x/n", "o/n\\x", "o/n/resolve/m%ZZ/x",
            "o/n/resolve/main/‮gpj.litertlm", "o/" + "n".repeat(200), "o/n/resolve/main/" + "a/".repeat(20) + "x",
        )
        for (s in bad) assertTrue(Hub.parseAddress(s) is LlmResult.Err, s)
    }

    @Test
    fun hubUrlsArePinnedAndEncoded() {
        val repo = HubRepoId("o", "n")
        assertEquals(
            "https://huggingface.co/o/n/resolve/0123456789abcdef0123456789abcdef01234567/sub/a%20b.litertlm",
            Hub.fileUrl(repo, "0123456789abcdef0123456789abcdef01234567", "sub/a b.litertlm").toUrlString(),
        )
        assertEquals("https://huggingface.co/api/models/o/n/revision/v1.0?blobs=true", Hub.infoUrl(HubAddress(repo, "v1.0")).toUrlString())
        assertNull(Hub.safeRepoPath("a/../b"))
        assertNull(Hub.safeRepoPath("/abs"))
        assertNull(Hub.safeRepoPath("a//b"))
        assertNull(Hub.safeRepoPath(" a"))
    }
}
