package app.tapir.agent.pilot

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Sign-in, password and code steps: what the wording refuses, and Tapir's own hand-over. */
class SecretStepTest {

    private fun Harness.started() = apply { brain.thenActions(openApp("Maps")) }

    private fun refusedNote(h: Harness) = "Not run: ${TaskRunner.SECRET_STEP}" in h.brain.steps.last().text

    // ---- the word lists ------------------------------------------------------------------------

    @Test
    fun valueAndLoginWordsAreSeparateLists() {
        assertTrue(RiskWords.VALUE.match("Type the PIN") != null)
        assertTrue(RiskWords.VALUE.match("인증번호 입력") != null)
        assertTrue(RiskWords.VALUE.match("Enter the verification code") != null)
        assertNull(RiskWords.VALUE.match("Tap Sign in"))
        assertTrue(RiskWords.LOGIN.match("Tap Sign in") != null)
        assertTrue(RiskWords.LOGIN.match("Open the login page") != null)
        assertTrue(RiskWords.LOGIN.match("Type the e-mail on the sign-in form") != null)
        assertTrue(RiskWords.LOGIN.match("로그인 버튼 누르기") != null)
        assertNull(RiskWords.LOGIN.match("Type the PIN"))
        assertNull(RiskWords.VALUE.match("Open the shopping list"))
        assertNull(RiskWords.LOGIN.match("Open the shopping list"))
    }

    // ---- the rule, row by row ------------------------------------------------------------------

    @Test
    fun enterDescribedAsGoingToTheSignInPageRuns() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(pressEnter("Go to the Gmail sign-in page")).thenActions(finishCall())
        h.pilot.send("sign in to Gmail")
        h.settle()
        assertEquals(listOf("open com.example.maps", "enter"), h.device.actions)
    }

    @Test
    fun tappingASignInButtonRuns() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(tap(540, 900, "Tap the Sign in button", "expected" to "The login form with the password field"))
            .thenActions(tap(540, 1000, "로그인 버튼 누르기"))
            .thenActions(finishCall())
        h.pilot.send("sign in")
        h.settle()
        assertEquals(listOf("open com.example.maps", "tap 540,900", "tap 540,1000"), h.device.actions)
    }

    @Test
    fun typingTheEmailOnTheSignInFormIsRefused() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(typeText("me@example.com", "Type the e-mail on the sign-in form")).thenActions(finishCall())
        h.pilot.send("sign in")
        h.settle()
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        assertTrue(refusedNote(h))
    }

    @Test
    fun typingWhoseExpectedTextNamesAValueIsRefused() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(call("type_text", "text" to "x", "intent" to "Fill the field", "expected" to "The password is filled in"))
            .thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        assertTrue(refusedNote(h))
    }

    @Test
    fun editingWithSignInWordingIsRefused() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(call("delete_text", "count" to 1, "intent" to "Fix the login name")).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        assertTrue(refusedNote(h))
    }

    @Test
    fun tappingAPinDigitIsRefused() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(tap(300, 1500, "Tap 4 on the PIN keypad")).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        assertTrue(refusedNote(h))
    }

    @Test
    fun enterNamingAValueIsRefusedButItsExpectedTextDoesNotStopIt() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(pressEnter("Search", "expected" to "The password reset page"))
            .thenActions(pressEnter("Submit the one-time code"))
            .thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf("open com.example.maps", "enter"), h.device.actions)
        assertTrue(refusedNote(h))
    }

    @Test
    fun theRefusalSaysTheNextStepIsHandOver() {
        assertTrue("your next step is hand_over" in TaskRunner.SECRET_STEP)
        assertTrue("Do not try it another way" in TaskRunner.SECRET_STEP)
    }

    // ---- typing on the way to a sign-in page (m42) --------------------------------------------

    private fun typed(text: String, intent: String, expected: String = "") =
        Action.TypeText(Meta(intent, expected, Outcome.NONE, "", false, "", emptyList()), text, "type_text")

    private fun refused(a: Action.Screen, field: FieldKind?) = runBlocking { SecretSteps.refuses(a) { field } }

    /** One type_text with [field] focused; true when it ran. */
    private fun runsIn(field: FieldKind?, text: String, intent: String): Boolean {
        var ran = false
        runTest {
            val h = Harness(this).started()
            h.device.fieldKind = field
            h.brain.thenActions(typeText(text, intent)).thenActions(finishCall())
            h.pilot.send("sign in")
            h.settle()
            ran = h.device.actions == listOf("open com.example.maps", "type $text")
            assertEquals(!ran, refusedNote(h), "the refusal note goes with a step that did not run")
        }
        return ran
    }

    @Test
    fun aUrlTypedIntoTheAddressBarRuns() {
        assertTrue(runsIn(FieldKind.ADDRESS, "https://accounts.google.com/signin", "Type the Google sign-in page's URL into the address bar"))
        assertTrue(runsIn(FieldKind.ADDRESS, "https://nid.naver.com/nidlogin.login", "주소창에 네이버 로그인 페이지 주소 입력"))
    }

    @Test
    fun aBareHostTypedIntoTheAddressBarRuns() {
        assertTrue(runsIn(FieldKind.ADDRESS, "accounts.google.com", "Type accounts.google.com to open the Google sign-in page"))
        assertTrue(runsIn(FieldKind.ADDRESS, "accounts.google.com", "구글 로그인 페이지로 가려고 accounts.google.com 입력"))
    }

    @Test
    fun aSearchForTheSignInPageRuns() {
        assertTrue(runsIn(FieldKind.SEARCH, "구글 로그인", "검색창에 구글 로그인 검색"))
        assertTrue(runsIn(FieldKind.ADDRESS, "구글 로그인", "주소창에 구글 로그인 검색"))
        assertTrue(runsIn(FieldKind.SEARCH, "google sign in", "Search for the Google sign-in page"))
    }

    @Test
    fun theSameTypingIntoASignInFormIsRefused() {
        // The device says the focused field is no address or search field: wording does not override it.
        for (field in listOf(FieldKind.OTHER, FieldKind.EMAIL)) {
            assertFalse(runsIn(field, "accounts.google.com", "Type accounts.google.com to open the Google sign-in page"))
            assertFalse(runsIn(field, "구글 로그인", "구글 로그인 검색"))
        }
    }

    @Test
    fun theUsernameAndIdOnASignInFormAreRefusedWhateverIsKnownOfTheField() {
        for (field in listOf(null, FieldKind.OTHER, FieldKind.EMAIL)) {
            assertFalse(runsIn(field, "jsmith", "Type the username for login"))
            assertFalse(runsIn(field, "hong123", "로그인 아이디 입력"))
            assertFalse(runsIn(field, "hong123", "Type the ID on the sign-in form"))
        }
    }

    @Test
    fun anythingWithAnAtSignIsRefusedEvenInTheAddressBar() {
        for (field in listOf(FieldKind.ADDRESS, FieldKind.SEARCH, null)) {
            assertTrue(refused(typed("me@example.com", "Type the e-mail on the sign-in form"), field))
            assertTrue(refused(typed("me@gmail.com", "주소창에 로그인 이메일 입력"), field))
            assertTrue(refused(typed("accounts.google.com", "Sign in as me@gmail.com: go to accounts.google.com"), field))
            assertTrue(refused(typed("accounts.google.com", "Go to the login page", expected = "me@gmail.com is filled in"), field))
        }
        assertFalse(runsIn(FieldKind.ADDRESS, "me@example.com", "Type the e-mail on the sign-in form"))
    }

    @Test
    fun valueWordingIsRefusedEvenInTheAddressBar() {
        for (field in listOf(FieldKind.ADDRESS, FieldKind.SEARCH, null)) {
            assertTrue(refused(typed("accounts.google.com", "Type the password to sign in"), field))
            assertTrue(refused(typed("accounts.google.com", "로그인 비밀번호 입력"), field))
            assertTrue(refused(typed("123456", "Enter the verification code"), field))
            assertTrue(refused(typed("accounts.google.com", "Go to the sign-in page", expected = "The password field is filled"), field))
            assertTrue(refused(typed("x", "Fill the field", expected = "인증번호가 입력됨"), field))
        }
        assertFalse(runsIn(FieldKind.ADDRESS, "accounts.google.com", "Type the password to sign in"))
    }

    @Test
    fun theFieldIsReadOnlyWhenSignInWordingLeavesItToTheField() = runTest {
        val h = Harness(this).started()
        h.device.fieldKind = FieldKind.ADDRESS
        h.brain.thenActions(typeText("maps", "Type the search"))
            .thenActions(typeText("1234", "Type the PIN"))
            .thenActions(typeText("me@example.com", "Type the e-mail to log in"))
            .thenActions(typeText("accounts.google.com", "Go to the login page"))
            .thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(1, h.device.fieldKindReads, "read for the last step only")
        assertEquals(listOf("open com.example.maps", "type maps", "type accounts.google.com"), h.device.actions)
        assertTrue(h.traces.any { it == "sign-in wording on typing: focused field address" })
    }

    @Test
    fun withoutAFieldKindOnlyNarrowAddressWordingRuns() {
        // No device signal: the text must look like an address and the intent be about going there.
        assertTrue(runsIn(null, "accounts.google.com", "Go to the Google sign-in page"))
        assertTrue(runsIn(null, "https://accounts.google.com", "Open the sign-in page"))
        assertTrue(runsIn(null, "nid.naver.com", "네이버 로그인 페이지로 이동"))
        assertTrue(runsIn(null, "https://nid.naver.com/nidlogin.login", "로그인 주소 입력"))
        // A search is no address: without a device signal it is not run.
        assertFalse(runsIn(null, "구글 로그인", "구글 로그인 검색"))
        // An address-like text, but the intent is not about going anywhere.
        assertFalse(runsIn(null, "accounts.google.com", "Type it into the login form"))
        // About going somewhere, but naming who signs in.
        assertFalse(runsIn(null, "naver.com", "로그인 이메일 주소의 도메인 입력"))
        assertFalse(runsIn(null, "john.smith", "Type the username to open the login"))
    }

    @Test
    fun anEditInTheAddressBarRunsAndElsewhereIsRefused() {
        val fix = Action.EditText(
            Meta("Fix the login page address", "", Outcome.NONE, "", false, "", emptyList()),
            TextEditRequest.Replace("acounts", "accounts", Occurrence.Only),
            "edit_text",
        )
        val clear = Action.EditText(Meta("주소창의 로그인 주소 지우기", "", Outcome.NONE, "", false, "", emptyList()), TextEditRequest.Delete(5), "delete_text")
        assertFalse(refused(fix, FieldKind.ADDRESS))
        assertFalse(refused(clear, FieldKind.ADDRESS))
        assertTrue(refused(fix, FieldKind.OTHER))
        assertTrue(refused(fix, null), "no address-like text left in the field")
        assertTrue(refused(clear, null))
    }

    @Test
    fun typingIntoTheAddressBarTwiceIsNotHandedOver() = runTest {
        // The bug: two address-bar steps refused in a row handed the screen to the user.
        val h = Harness(this).started()
        h.device.fieldKind = FieldKind.ADDRESS
        h.brain.thenActions(typeText("accounts.google.com", "Type the Google login page into the address bar"))
            .thenActions(pressEnter("Go to the login page"))
            .thenActions(typeText("구글 로그인", "구글 로그인 검색"))
            .thenActions(finishCall())
        h.pilot.send("sign in to Google")
        h.settle()
        assertTrue(h.ui.handOvers.isEmpty())
        assertEquals(listOf("open com.example.maps", "type accounts.google.com", "enter", "type 구글 로그인"), h.device.actions)
    }

    @Test
    fun whatLooksLikeAnAddress() {
        for (t in listOf("accounts.google.com", "https://accounts.google.com/signin?hl=ko", "naver.com/login", "nid.naver.com",
            "http://localhost:8080", "m.daum.net:443/x", "네이버.com", " accounts.google.com ")) {
            assertTrue(SecretSteps.looksLikeAddress(t), t)
        }
        for (t in listOf("", "google", "구글 로그인", "google sign in", "me@gmail.com", "https://me@site.com", "192.168.0.1",
            "a.b c.com", "hong123", "accounts.google.com\nsecret", ".com", "google.")) {
            assertFalse(SecretSteps.looksLikeAddress(t), t)
        }
    }

    // ---- Tapir's own hand-over -----------------------------------------------------------------

    @Test
    fun twoRefusedStepsInARowAreHandedOverByTapir() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(typeText("me@example.com", "Type the e-mail on the sign-in form"))
            .thenActions(typeText("secret", "Type the password"))
            .thenActions(finishCall())
        h.pilot.send("sign in")
        h.settle()
        assertEquals(listOf<HandOverRequest>(HandOverRequest.SecretStep), h.ui.handOvers)
        val last = h.brain.steps.last().text
        assertTrue(TaskRunner.SECRET_HANDED_BACK in last)
        assertFalse(refusedNote(h), "the refusal's own advice is gone once Tapir handed over")
        assertTrue("Tapir handed this part to the user → the user did it and handed the screen back" in last)
        assertTrue(h.traces.any { it == "hand-over: automatic, sign-in step" })
        assertEquals(listOf("open com.example.maps"), h.device.actions)
    }

    @Test
    fun aRefusalOnTheDeviceCountsLikeOneByWording() = runTest {
        val h = Harness(this).started()
        h.device.results += DeviceResult.Done // open_app
        h.device.results += DeviceResult.SecretField("The focused field is a password field.")
        h.device.results += DeviceResult.SecretField("The focused field looks like a password, code or card field.")
        h.brain.thenActions(typeText("a", "Fill the field"))
            .thenActions(typeText("b", "Fill the other field"))
            .thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf<HandOverRequest>(HandOverRequest.SecretStep), h.ui.handOvers)
    }

    @Test
    fun aStepThatRunsInBetweenStartsTheCountAgain() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(typeText("me@example.com", "Type the e-mail on the sign-in form"))
            .thenActions(tap(540, 900, "Tap Next"))
            .thenActions(typeText("secret", "Type the password"))
            .thenActions(finishCall())
        h.pilot.send("sign in")
        h.settle()
        assertTrue(h.ui.handOvers.isEmpty())
        assertTrue(h.pilot.state.value is PilotState.Finished)
    }

    @Test
    fun theModelsOwnHandOverInBetweenStartsTheCountAgain() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(typeText("me@example.com", "Type the e-mail on the sign-in form"))
            .thenActions(handOverCall())
            .thenActions(typeText("secret", "Type the password"))
            .thenActions(finishCall())
        h.pilot.send("sign in")
        h.settle()
        assertEquals(listOf<HandOverRequest>(HandOverRequest.Requested("Please log in")), h.ui.handOvers)
    }

    @Test
    fun theSameAgainRightAfterTheHandBackPausesInsteadOfLooping() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(typeText("a", "Type the e-mail on the sign-in form"))
            .thenActions(typeText("b", "Type the password"))
            .thenActions(typeText("c", "Type the PIN"))
            .thenActions(tap(1, 1, "Tap 1 on the PIN keypad"))
            .thenActions(finishCall())
        h.pilot.send("sign in")
        h.settle()
        assertEquals(1, h.ui.handOvers.size, "handed over once, not again")
        assertEquals(PauseReason.SecretStep, (h.pilot.state.value as PilotState.Paused).reason)
    }

    @Test
    fun aStepThatRunsAfterTheHandBackAllowsAnotherHandOver() = runTest {
        val h = Harness(this).started()
        h.brain.thenActions(typeText("a", "Type the e-mail on the sign-in form"))
            .thenActions(typeText("b", "Type the password"))
            .thenActions(tap(540, 900, "Tap Continue"))
            .thenActions(typeText("c", "Type the verification code"))
            .thenActions(tap(1, 1, "Tap 1 on the PIN keypad"))
            .thenActions(finishCall())
        h.pilot.send("sign in")
        h.settle()
        assertEquals(listOf<HandOverRequest>(HandOverRequest.SecretStep, HandOverRequest.SecretStep), h.ui.handOvers)
        assertTrue(h.pilot.state.value is PilotState.Finished)
    }

    @Test
    fun aDeclinedHandOverIsToldToTheModel() = runTest {
        val h = Harness(this).started()
        h.ui.handBack = { HandBack.DECLINED }
        h.brain.thenActions(typeText("a", "Type the e-mail on the sign-in form"))
            .thenActions(typeText("b", "Type the password"))
            .thenActions(finishCall())
        h.pilot.send("sign in")
        h.settle()
        assertTrue(TaskRunner.SECRET_HAND_OVER_DECLINED in h.brain.steps.last().text)
    }
}
