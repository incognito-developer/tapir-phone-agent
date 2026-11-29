package app.tapir.agent.cloud.internal

import app.tapir.agent.cloud.BaseUrlProblem
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/**
 * A validated API root: `scheme://host[:port][/path]` with no user info, query or fragment.
 * `https://` always; plain `http://` only when [allowCleartextLan] is on and the host is
 * `localhost` or a literal private / loopback / link-local IP ([LanAddress]).
 */
internal class Endpoint private constructor(val scheme: String, val host: String, val root: String) {

    /** True when requests to this endpoint travel unencrypted. */
    val cleartext: Boolean get() = scheme == "http"

    /** [root] + [path] ([path] starts with `/`). */
    fun url(path: String): String = root + path

    override fun toString(): String = root

    /** Either an endpoint or why the URL is not acceptable. */
    class Checked(val endpoint: Endpoint?, val problem: String?, val kind: BaseUrlProblem? = null)

    companion object {
        private val HOST_LABEL = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$")

        fun parse(raw: String, allowCleartextLan: Boolean): Endpoint? = check(raw, allowCleartextLan).endpoint

        fun check(raw: String, allowCleartextLan: Boolean): Checked {
            fun bad(kind: BaseUrlProblem, why: String) = Checked(null, why, kind)
            val text = raw.trim().trimEnd('/')
            if (text.isEmpty()) return bad(BaseUrlProblem.EMPTY, "The URL is empty")
            if (text.any { it.isWhitespace() || it.code < 0x20 }) return bad(BaseUrlProblem.INVALID_CHARACTERS, "The URL contains spaces or control characters")
            val uri = try {
                URI(text)
            } catch (_: URISyntaxException) {
                return bad(BaseUrlProblem.MALFORMED, "The URL is malformed")
            }
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return bad(BaseUrlProblem.MISSING_SCHEME, "The URL needs https://")
            if (uri.isOpaque) return bad(BaseUrlProblem.MALFORMED, "The URL is malformed")
            if (uri.rawUserInfo != null) return bad(BaseUrlProblem.USER_INFO, "The URL must not contain a user name or password")
            if (uri.rawQuery != null || uri.rawFragment != null) return bad(BaseUrlProblem.QUERY_OR_FRAGMENT, "The URL must not contain ? or #")
            val host = uri.host?.lowercase(Locale.ROOT) ?: return bad(BaseUrlProblem.NO_HOST, "The URL has no valid host name")
            if (!validHost(host)) return bad(BaseUrlProblem.INVALID_HOST, "The host name is invalid")
            if (uri.port != -1 && uri.port !in 1..65535) return bad(BaseUrlProblem.INVALID_PORT, "The port is invalid")
            when (scheme) {
                "https" -> Unit
                "http" -> when {
                    !allowCleartextLan -> return bad(BaseUrlProblem.HTTPS_ONLY, "Only https:// is allowed")
                    !LanAddress.isPrivate(host) ->
                        return bad(BaseUrlProblem.CLEARTEXT_NOT_PRIVATE, "http:// is only allowed for localhost and private IP addresses such as 192.168.x.x")
                }
                else -> return bad(BaseUrlProblem.HTTPS_ONLY, "Only https:// is allowed")
            }
            val port = if (uri.port == -1) "" else ":${uri.port}"
            val path = uri.rawPath.orEmpty().trimEnd('/')
            return Checked(Endpoint(scheme, host, "$scheme://$host$port$path"), null)
        }

        private fun validHost(host: String): Boolean {
            if (host.startsWith("[")) return host.endsWith("]") && LanAddress.parseIpv6(host.substring(1, host.length - 1)) != null
            if (host.length > 253) return false
            return host.split('.').all { HOST_LABEL.matches(it) }
        }
    }
}
