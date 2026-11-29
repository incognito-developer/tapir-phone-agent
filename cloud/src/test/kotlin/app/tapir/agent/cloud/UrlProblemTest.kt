package app.tapir.agent.cloud

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Each rejection names the rule it broke, so the app can word it in the user's language. */
class UrlProblemTest {
    private fun problem(url: String, lan: Boolean = true): BaseUrlProblem =
        assertIs<BaseUrlVerdict.Rejected>(BaseUrlPolicy.evaluate(url, lan)).problem

    @Test
    fun everyRuleHasItsOwnProblem() {
        assertEquals(BaseUrlProblem.EMPTY, problem("  "))
        assertEquals(BaseUrlProblem.INVALID_CHARACTERS, problem("https://exa mple.com"))
        assertEquals(BaseUrlProblem.MISSING_SCHEME, problem("api.example.com/v1"))
        assertEquals(BaseUrlProblem.USER_INFO, problem("https://user:pw@x.example"))
        assertEquals(BaseUrlProblem.QUERY_OR_FRAGMENT, problem("https://x.example/v1?key=1"))
        assertEquals(BaseUrlProblem.NO_HOST, problem("https://bad_host.example"))
        assertEquals(BaseUrlProblem.INVALID_HOST, problem("https://" + "a".repeat(64) + ".example"))
        assertEquals(BaseUrlProblem.HTTPS_ONLY, problem("ftp://x.example"))
        assertEquals(BaseUrlProblem.HTTPS_ONLY, problem("http://192.168.1.5", lan = false))
        assertEquals(BaseUrlProblem.CLEARTEXT_NOT_PRIVATE, problem("http://api.example.com"))
    }

    @Test
    fun englishReasonIsKept() {
        val rejected = assertIs<BaseUrlVerdict.Rejected>(BaseUrlPolicy.evaluate("http://api.example.com", true))
        assertEquals("http:// is only allowed for localhost and private IP addresses such as 192.168.x.x", rejected.reason)
    }
}
