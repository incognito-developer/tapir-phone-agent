package app.tapir.agent.pilot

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
