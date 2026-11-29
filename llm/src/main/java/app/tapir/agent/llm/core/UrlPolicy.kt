package app.tapir.agent.llm.core

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException

/**
 * An HTTPS URL that passed [parse]: ASCII only, no user info, a public-looking host name or a
 * public IP literal, default port. The value is user data (a signed CDN link may carry a token in
 * its query): [toString] and [redacted] never include the path or query; only [toUrlString] does,
 * and only the transport calls it.
 */
class SafeUrl private constructor(
    /** Lower-case host without trailing dot; IPv6 literals without brackets. */
    val host: String,
    private val rawPath: String,
    private val rawQuery: String?,
    /** The host is an IP literal (checked public at parse time). */
    val isIpLiteral: Boolean,
) {
    fun toUrlString(): String {
        val h = if (host.contains(':')) "[$host]" else host
        return "https://$h$rawPath" + (rawQuery?.let { "?$it" } ?: "")
    }

    /** Last path segment, percent-decoded, for display/name hints only (sanitize before use). */
    val lastPathSegment: String?
        get() = rawPath.substringAfterLast('/').takeIf { it.isNotEmpty() }?.let { percentDecodeOrNull(it) }

    /** "https://host/…" — safe to show; never the path or query. */
    fun redacted(): String = "https://$host/…"

    override fun toString(): String = redacted()
    override fun equals(other: Any?): Boolean = other is SafeUrl && other.toUrlString() == toUrlString()
    override fun hashCode(): Int = toUrlString().hashCode()

    /** Resolves a redirect Location against this URL and validates the result like [parse]. */
    fun resolveRedirect(location: String): LlmResult<SafeUrl> {
        if (location.isEmpty() || location.length > MAX_URL_CHARS || !location.all { it in '!'..'~' }) return err(FailureKind.INVALID_ADDRESS)
        val target = try {
            URI(toUrlString()).resolve(URI(location))
        } catch (_: URISyntaxException) {
            return err(FailureKind.INVALID_ADDRESS)
        } catch (_: IllegalArgumentException) {
            return err(FailureKind.INVALID_ADDRESS)
        }
        return parse(target.toASCIIString())
    }

    companion object {
        const val MAX_URL_CHARS = 4096
        private val LABEL = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
        private val DOTTED_QUAD = Regex("^(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})$")
        private val BLOCKED_SUFFIXES = listOf(
            ".localhost", ".local", ".localdomain", ".internal", ".intranet", ".lan", ".home", ".corp",
            ".home.arpa", ".arpa", ".onion", ".test", ".invalid", ".example",
        )

        fun parse(input: String): LlmResult<SafeUrl> {
            val s = input.trim()
            if (s.isEmpty() || s.length > MAX_URL_CHARS) return err(FailureKind.INVALID_ADDRESS)
            // Printable ASCII only: no spaces, controls, bidi tricks or homograph host names.
            if (!s.all { it in '!'..'~' }) return err(FailureKind.INVALID_ADDRESS)
            if (s.contains('\\')) return err(FailureKind.INVALID_ADDRESS)
            val schemeEnd = s.indexOf(':')
            if (schemeEnd <= 0) return err(FailureKind.INVALID_ADDRESS)
            val scheme = s.substring(0, schemeEnd).lowercase()
            if (scheme != "https") return err(if (scheme == "http") FailureKind.INSECURE_URL else FailureKind.INVALID_ADDRESS)
            val uri = try {
                URI(s)
            } catch (_: URISyntaxException) {
                return err(FailureKind.INVALID_ADDRESS)
            }
            if (uri.isOpaque || uri.rawUserInfo != null) return err(FailureKind.INVALID_ADDRESS)
            val rawAuthority = uri.rawAuthority ?: return err(FailureKind.INVALID_ADDRESS)
            if (rawAuthority.contains('@')) return err(FailureKind.INVALID_ADDRESS)
            val port = uri.port
            if (port != -1 && port != 443) return err(FailureKind.INVALID_ADDRESS)
            var host = uri.host ?: return err(FailureKind.INVALID_ADDRESS)
            host = host.lowercase().removeSuffix(".")
            val path = uri.rawPath.let { if (it.isNullOrEmpty()) "/" else it }
            val query = uri.rawQuery
            // IPv6 literal
            if (host.startsWith("[")) {
                val inner = host.removePrefix("[").removeSuffix("]")
                if (inner.contains('%')) return err(FailureKind.PRIVATE_ADDRESS) // zone ids are link-local
                // Literal characters only, so the lookup below can never become a DNS query.
                if (inner.isEmpty() || !inner.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' }) return err(FailureKind.INVALID_ADDRESS)
                val addr = try {
                    InetAddress.getByName("[$inner]")
                } catch (_: Exception) {
                    return err(FailureKind.INVALID_ADDRESS)
                }
                if (!AddressPolicy.isPublic(addr)) return err(FailureKind.PRIVATE_ADDRESS)
                return ok(SafeUrl(inner, path, query, isIpLiteral = true))
            }
            if (host.isEmpty() || host.length > 253) return err(FailureKind.INVALID_ADDRESS)
            // IPv4: only strict dotted-quad decimal; numeric shorthand (127.1, 0x7f.., 2130706433) is refused.
            if (host.all { it.isDigit() || it == '.' || it == 'x' } || host.last().isDigit()) {
                val m = DOTTED_QUAD.matchEntire(host) ?: return err(FailureKind.INVALID_ADDRESS)
                val parts = m.groupValues.drop(1).map { it.toInt() }
                if (parts.any { it > 255 }) return err(FailureKind.INVALID_ADDRESS)
                val addr = InetAddress.getByAddress(parts.map { it.toByte() }.toByteArray())
                if (!AddressPolicy.isPublic(addr)) return err(FailureKind.PRIVATE_ADDRESS)
                return ok(SafeUrl(host, path, query, isIpLiteral = true))
            }
            if (host == "localhost") return err(FailureKind.PRIVATE_ADDRESS)
            val labels = host.split('.')
            if (labels.size < 2 || labels.any { !LABEL.matches(it) }) return err(FailureKind.INVALID_ADDRESS)
            if (BLOCKED_SUFFIXES.any { host.endsWith(it) }) return err(FailureKind.PRIVATE_ADDRESS)
            return ok(SafeUrl(host, path, query, isIpLiteral = false))
        }

        private fun percentDecodeOrNull(s: String): String? {
            val bytes = java.io.ByteArrayOutputStream()
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '%') {
                    if (i + 2 >= s.length) return null
                    val v = s.substring(i + 1, i + 3).toIntOrNull(16) ?: return null
                    bytes.write(v)
                    i += 3
                } else {
                    bytes.write(c.code)
                    i++
                }
            }
            return String(bytes.toByteArray(), Charsets.UTF_8)
        }
    }
}

/** Which addresses a download may connect to: public unicast only. */
object AddressPolicy {
    fun isPublic(a: InetAddress): Boolean {
        if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress) return false
        return when (a) {
            is Inet4Address -> isPublicV4(a.address)
            is Inet6Address -> isPublicV6(a.address)
            else -> false
        }
    }

    private fun isPublicV4(b: ByteArray): Boolean {
        val o0 = b[0].toInt() and 0xff
        val o1 = b[1].toInt() and 0xff
        val o2 = b[2].toInt() and 0xff
        return when {
            o0 == 0 -> false // "this" network
            o0 == 10 -> false
            o0 == 127 -> false
            o0 == 100 && o1 in 64..127 -> false // carrier-grade NAT
            o0 == 169 && o1 == 254 -> false // link-local, cloud metadata
            o0 == 172 && o1 in 16..31 -> false
            o0 == 192 && o1 == 0 && o2 == 0 -> false // IETF protocol assignments
            o0 == 192 && o1 == 0 && o2 == 2 -> false // documentation
            o0 == 192 && o1 == 88 && o2 == 99 -> false // 6to4 relay anycast
            o0 == 192 && o1 == 168 -> false
            o0 == 198 && (o1 == 18 || o1 == 19) -> false // benchmarking
            o0 == 198 && o1 == 51 && o2 == 100 -> false
            o0 == 203 && o1 == 0 && o2 == 113 -> false
            o0 >= 224 -> false // multicast, reserved, broadcast
            else -> true
        }
    }

    private fun isPublicV6(b: ByteArray): Boolean {
        val w0 = ((b[0].toInt() and 0xff) shl 8) or (b[1].toInt() and 0xff)
        val w1 = ((b[2].toInt() and 0xff) shl 8) or (b[3].toInt() and 0xff)
        if (b.all { it.toInt() == 0 }) return false
        // IPv4-mapped (::ffff:a.b.c.d) and IPv4-compatible (::a.b.c.d): judge the embedded address.
        val firstTenZero = (0 until 10).all { b[it].toInt() == 0 }
        if (firstTenZero && ((b[10].toInt() and 0xff) == 0xff && (b[11].toInt() and 0xff) == 0xff)) return isPublicV4(b.copyOfRange(12, 16))
        if (firstTenZero && b[10].toInt() == 0 && b[11].toInt() == 0) return false // ::/96 deprecated compatible
        if (w0 == 0x0064 && w1 == 0xff9b) return isPublicV4(b.copyOfRange(12, 16)) // NAT64 well-known prefix
        if (w0 == 0x2002) return isPublicV4(b.copyOfRange(2, 6)) // 6to4 embeds an IPv4 address
        if (w0 == 0x2001 && w1 == 0x0000) return false // Teredo
        if (w0 == 0x2001 && w1 == 0x0db8) return false // documentation
        if ((w0 and 0xfe00) == 0xfc00) return false // unique local fc00::/7
        if ((w0 and 0xffc0) == 0xfe80) return false // link-local
        if ((w0 and 0xffc0) == 0xfec0) return false // site-local (deprecated)
        if ((w0 and 0xff00) == 0xff00) return false // multicast
        if ((w0 and 0xe000) != 0x2000) return false // only global unicast 2000::/3 is public
        return true
    }
}
