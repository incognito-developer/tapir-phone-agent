package app.tapir.agent.cloud.internal

/**
 * Classifies URL hosts for the cleartext-LAN policy without any DNS lookup: only `localhost` and
 * literal private / loopback / link-local IP addresses qualify. Parsing is strict (dotted-quad
 * IPv4 with no leading zeros, shorthand, hex or integer forms; bracketed IPv6 without zone IDs),
 * so an ambiguous spelling never counts as private.
 */
internal object LanAddress {

    /** True if [host] (as `URI.getHost()` returns it, IPv6 in brackets) may be used over plain HTTP. */
    fun isPrivate(host: String): Boolean {
        if (host == "localhost") return true
        if (host.startsWith("[") && host.endsWith("]")) {
            val bytes = parseIpv6(host.substring(1, host.length - 1)) ?: return false
            return isPrivateV6(bytes)
        }
        val v4 = parseIpv4(host) ?: return false
        return isPrivateV4(v4[0], v4[1])
    }

    private fun isPrivateV4(a: Int, b: Int): Boolean =
        a == 10 || a == 127 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)

    private fun isPrivateV6(x: ByteArray): Boolean {
        val u = IntArray(16) { x[it].toInt() and 0xff }
        val loopback = (0 until 15).all { u[it] == 0 } && u[15] == 1
        val uniqueLocal = (u[0] and 0xfe) == 0xfc // fc00::/7
        val linkLocal = u[0] == 0xfe && (u[1] and 0xc0) == 0x80 // fe80::/10
        val mapped = (0 until 10).all { u[it] == 0 } && u[10] == 0xff && u[11] == 0xff // ::ffff:0:0/96
        return loopback || uniqueLocal || linkLocal || (mapped && isPrivateV4(u[12], u[13]))
    }

    /** Strict dotted-quad IPv4, or null. */
    fun parseIpv4(s: String): IntArray? {
        val parts = s.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for ((i, p) in parts.withIndex()) {
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
            if (p.length > 1 && p[0] == '0') return null
            out[i] = p.toInt().takeIf { it <= 255 } ?: return null
        }
        return out
    }

    /** IPv6 text (no brackets, no zone ID) to 16 bytes, or null. Accepts `::` and an IPv4 tail. */
    fun parseIpv6(s: String): ByteArray? {
        if (s.isEmpty() || '%' in s) return null
        var text = s
        val lastColon = s.lastIndexOf(':')
        if (lastColon < 0) return null
        val tail = s.substring(lastColon + 1)
        if ('.' in tail) {
            val v4 = parseIpv4(tail) ?: return null
            text = s.substring(0, lastColon + 1) +
                Integer.toHexString((v4[0] shl 8) or v4[1]) + ":" + Integer.toHexString((v4[2] shl 8) or v4[3])
        }
        val halves = text.split("::")
        if (halves.size > 2) return null
        fun groups(part: String): List<Int>? {
            if (part.isEmpty()) return emptyList()
            return part.split(':').map { g ->
                if (g.isEmpty() || g.length > 4 || !g.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                g.toInt(16)
            }
        }
        val left = groups(halves[0]) ?: return null
        val all: List<Int> = if (halves.size == 2) {
            val right = groups(halves[1]) ?: return null
            if (left.size + right.size > 7) return null
            left + List(8 - left.size - right.size) { 0 } + right
        } else {
            left.takeIf { it.size == 8 } ?: return null
        }
        return ByteArray(16) { i -> (all[i / 2] shr (if (i % 2 == 0) 8 else 0)).toByte() }
    }
}
