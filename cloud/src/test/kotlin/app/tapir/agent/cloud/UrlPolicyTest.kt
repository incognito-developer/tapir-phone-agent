package app.tapir.agent.cloud

import app.tapir.agent.cloud.internal.Endpoint
import app.tapir.agent.cloud.internal.LanAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UrlPolicyTest {

    private fun verdict(url: String, lan: Boolean = true) = BaseUrlPolicy.evaluate(url, lan)

    @Test
    fun httpsIsAlwaysSecureAndNormalised() {
        assertEquals(BaseUrlVerdict.Secure, verdict("https://api.openai.com/v1", lan = false))
        assertEquals(BaseUrlVerdict.Secure, verdict("https://192.168.1.5/v1", lan = false))
        assertEquals("https://api.openai.com/v1", Endpoint.parse("  https://api.openai.com/v1/ ", false).toString())
        assertEquals("https://host.example:8443", Endpoint.parse("HTTPS://Host.Example:8443", false).toString())
        assertEquals("https://[::1]:8443/v1", Endpoint.parse("https://[::1]:8443/v1", false).toString())
    }

    @Test
    fun alwaysRejected() {
        for (bad in listOf(
            "ftp://x.example", "file:///etc/passwd", "javascript:alert(1)", "api.openai.com/v1", "", "https://",
            "https://user:pw@x.example", "https://user@x.example", "http://user@192.168.1.5", "http://192.168.1.5@evil.example",
            "https://x.example/v1?key=1", "https://x.example/#f", "https://bad_host.example", "https://exa mple.com",
            "https://-x.example", "https://x.example.", "https://x.example:0", "https://x.example:65536", "https://x.example:-1",
            "https://[::1", "https://[1::2::3]", "https://[fe80::1%25en0]/v1",
        )) {
            assertIs<BaseUrlVerdict.Rejected>(verdict(bad), bad)
            assertIs<BaseUrlVerdict.Rejected>(verdict(bad, lan = false), bad)
        }
    }

    @Test
    fun cleartextNeedsTheFlag() {
        assertIs<BaseUrlVerdict.Rejected>(verdict("http://192.168.1.5:11434/v1", lan = false))
        assertIs<BaseUrlVerdict.Rejected>(verdict("http://localhost:8080", lan = false))
        assertEquals(BaseUrlVerdict.Cleartext, verdict("http://192.168.1.5:11434/v1"))
        assertEquals(BaseUrlVerdict.Cleartext, verdict("http://LOCALHOST:8080/v1"))
        assertEquals("http://localhost:8080/v1", Endpoint.parse("http://LOCALHOST:8080/v1", true).toString())
    }

    @Test
    fun cleartextAllowedOnlyForLiteralPrivateAddresses() {
        val allowed = listOf(
            "10.0.0.0", "10.255.255.255", "127.0.0.1", "127.255.255.254", "172.16.0.0", "172.31.255.255",
            "192.168.0.1", "192.168.255.255", "169.254.0.1", "169.254.255.255",
            "[::1]", "[0:0:0:0:0:0:0:1]", "[fc00::1]", "[fdff:ffff::1]", "[fe80::1]", "[febf::1]",
            "[::ffff:192.168.1.5]", "[::ffff:c0a8:105]", "[::ffff:127.0.0.1]", "[::FFFF:10.1.2.3]", "localhost",
        )
        for (host in allowed) assertEquals(BaseUrlVerdict.Cleartext, verdict("http://$host:8080/v1"), host)
        val refused = listOf(
            // public or special IPv4
            "8.8.8.8", "9.255.255.255", "11.0.0.0", "172.15.255.255", "172.32.0.0", "192.167.255.255", "192.169.0.0",
            "169.253.255.255", "169.255.0.0", "100.64.0.1", "0.0.0.0", "255.255.255.255", "126.255.255.255", "128.0.0.1",
            // non-canonical IPv4 spellings
            "010.0.0.1", "192.168.1", "127.1", "0x7f.0.0.1", "2130706433", "192.168.1.5.", "192.168.1.256",
            // host names (no DNS lookups) and trailing dots
            "router.local", "my-nas", "localhost.", "localhost.localdomain", "127.0.0.1.nip.io", "example.com",
            // public or special IPv6
            "[2001:4860:4860::8888]", "[::]", "[::2]", "[fec0::1]", "[ff02::1]", "[64:ff9b::c0a8:105]",
            "[::ffff:8.8.8.8]", "[::192.168.1.5]", "[::ffff:0:192.168.1.5]",
        )
        for (host in refused) assertIs<BaseUrlVerdict.Rejected>(verdict("http://$host:8080/v1"), host)
    }

    @Test
    fun ipParsers() {
        assertEquals(listOf(192, 168, 0, 1), LanAddress.parseIpv4("192.168.0.1")!!.toList())
        for (bad in listOf("", "1.2.3", "1.2.3.4.5", "01.2.3.4", "1..2.3", "a.b.c.d", "1.2.3.-4", "1.2.3.1000", "+1.2.3.4")) {
            assertNull(LanAddress.parseIpv4(bad), bad)
        }
        assertEquals(16, LanAddress.parseIpv6("1:2:3:4:5:6:7:8")!!.size)
        assertEquals(1, LanAddress.parseIpv6("::1")!![15].toInt())
        for (bad in listOf("", ":", ":::", "1:2:3:4:5:6:7", "1:2:3:4:5:6:7:8:9", "1::2::3", "12345::", "g::1", ":1::2", "1:2:3:4:5:6:7::8", "fe80::1%en0", "::1.2.3")) {
            assertNull(LanAddress.parseIpv6(bad), bad)
        }
        assertTrue(LanAddress.isPrivate("[::ffff:7f00:1]"))
        assertFalse(LanAddress.isPrivate("[::ffff:808:808]"))
    }
}
