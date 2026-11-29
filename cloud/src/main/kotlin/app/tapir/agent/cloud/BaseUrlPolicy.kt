package app.tapir.agent.cloud

import app.tapir.agent.cloud.internal.Endpoint

/** Verdict of [BaseUrlPolicy.evaluate] for a user-entered base URL. */
sealed interface BaseUrlVerdict {
    /** `https://` - accepted, encrypted. */
    data object Secure : BaseUrlVerdict

    /**
     * Accepted, but requests (prompts, screenshots and the API key, if any) would be sent in
     * clear text on the local network. Show a warning.
     */
    data object Cleartext : BaseUrlVerdict

    /**
     * Not accepted; [reason] is user-presentable English. [problem] names the rule that failed so
     * an app can show its own (localised) wording.
     */
    data class Rejected(val reason: String, val problem: BaseUrlProblem = BaseUrlProblem.MALFORMED) : BaseUrlVerdict
}

/** Which rule a rejected base URL broke (see [BaseUrlVerdict.Rejected]). */
enum class BaseUrlProblem {
    EMPTY,
    INVALID_CHARACTERS,
    MALFORMED,
    MISSING_SCHEME,
    USER_INFO,
    QUERY_OR_FRAGMENT,
    NO_HOST,
    INVALID_HOST,
    INVALID_PORT,

    /** Not `https://` (and clear text is not allowed here, or the scheme is something else). */
    HTTPS_ONLY,

    /** `http://` to a host that is not localhost or a literal private / loopback address. */
    CLEARTEXT_NOT_PRIVATE,
}

/**
 * The URL rules for [ProviderConfig.OpenAiCompatible] base URLs, exposed so the settings screen
 * can validate as the user types and warn about clear text.
 *
 * Always: `https://`, a valid host, no user info, query or fragment, port 1..65535.
 * With `allowCleartextLan` (default off): `http://` is also accepted, but only for `localhost` and
 * literal loopback / private / link-local addresses (127/8, 10/8, 172.16/12, 192.168/16,
 * 169.254/16, ::1, fc00::/7, fe80::/10, and IPv4-mapped forms of the IPv4 ranges). Any other
 * host name stays HTTPS-only; no DNS lookup is made. IPv6 zone IDs (`%eth0`) are not supported.
 */
object BaseUrlPolicy {
    fun evaluate(baseUrl: String, allowCleartextLan: Boolean): BaseUrlVerdict {
        val checked = Endpoint.check(baseUrl, allowCleartextLan)
        val endpoint = checked.endpoint ?: return BaseUrlVerdict.Rejected(
            checked.problem ?: "Invalid URL",
            checked.kind ?: BaseUrlProblem.MALFORMED,
        )
        return if (endpoint.cleartext) BaseUrlVerdict.Cleartext else BaseUrlVerdict.Secure
    }
}
