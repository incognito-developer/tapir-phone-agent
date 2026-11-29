package app.tapir.agent.pilot

import kotlin.test.assertFalse
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SafetyTest {

    // ---- app scope -----------------------------------------------------------------------------

    @Test
    fun forbiddenAppIsNotOpenedAndAHandOverIsOfferedOnce() = runTest {
        val h = Harness(this)
        h.policy.levels["com.example.chat"] = AppLevel.FORBIDDEN
        h.ui.handBack = { HandBack.DECLINED }
        h.brain.thenActions(openApp("Chat")).thenActions(openApp("Chat")).thenActions(finishCall("Could not", false))
        h.pilot.send("message mom")
        h.settle()
        assertTrue(h.device.actions.isEmpty())
        assertEquals(listOf<HandOverRequest>(HandOverRequest.ForbiddenApp(AppRef("com.example.chat", "Chat"))), h.ui.handOvers)
        val text = h.brain.steps.last().text
        assertTrue("Chat (com.example.chat) is off limits to Tapir; do not act in it." in text)
        // Firm even if the user asks, and the model can tell it apart from an app the user declined.
        assertTrue("It is set as not allowed in Tapir's settings: do not reach it or its service another way (a browser, another app), even if the user asks" in text)
        assertTrue(text.contains("where they can change it. The user declined to do it themselves."))
        assertEquals(PilotState.Finished("Could not", false), h.pilot.state.value)
    }

    @Test
    fun tapirItselfIsForbiddenWhateverThePolicySays() = runTest {
        val h = Harness(this)
        h.policy.levels[Harness.OWN] = AppLevel.ALLOWED
        h.device.apps = h.device.apps + LaunchableApp(Harness.OWN, "Tapir")
        h.device.foreground = Harness.OWN
        h.brain.thenActions(openApp("Tapir")).thenActions(tap(1, 1)).thenActions(finishCall())
        h.pilot.send("open tapir")
        h.settle()
        assertTrue(h.device.actions.isEmpty())
        assertTrue(h.ui.handOvers.isEmpty(), "no hand-over into Tapir itself")
        assertTrue("Tapir (${Harness.OWN}) is off limits" in h.brain.steps.last().text)
        assertTrue("It is Tapir's own app, which you may never operate." in h.brain.steps.last().text)
    }

    @Test
    fun sensitiveAppsStartForbiddenUntilTheUserDecides() = runTest {
        val h = Harness(this)
        h.policy.default = null
        h.policy.sensitive += "com.android.settings"
        h.ui.handBack = { HandBack.DECLINED }
        h.brain.thenActions(openApp("Settings")).thenActions(finishCall())
        h.pilot.send("turn on dark mode")
        h.settle()
        assertTrue(h.device.actions.isEmpty())
        assertTrue(h.ui.accessAsks.isEmpty(), "a forbidden default is not asked about")
        assertTrue("Settings (com.android.settings) is off limits" in h.brain.steps.last().text)
    }

    @Test
    fun aPreviouslyProtectedAppIsUsedOnceTheUserAllowsIt() = runTest {
        val h = Harness(this)
        h.policy.default = null
        h.policy.sensitive += "com.android.settings"
        h.policy.levels["com.android.settings"] = AppLevel.ALLOWED
        h.brain.thenActions(openApp("Settings")).thenActions(tap(1, 1)).thenActions(finishCall())
        h.pilot.send("turn on dark mode")
        h.settle()
        assertEquals(listOf("open com.android.settings", "tap 1,1"), h.device.actions)
        assertTrue(h.ui.handOvers.isEmpty())
    }

    @Test
    fun anAllowedSensitiveAppStillConfirmsRiskyWording() = runTest {
        val h = Harness(this)
        h.policy.levels["com.android.settings"] = AppLevel.ALLOWED
        h.ui.approve = { false }
        h.brain.thenActions(openApp("Settings")).thenActions(tap(1, 1, "Tap Install")).thenActions(finishCall())
        h.pilot.send("install the update")
        h.settle()
        assertEquals(listOf("open com.android.settings"), h.device.actions)
        assertEquals(setOf(ConfirmCause.RISKY_WORDING), h.ui.confirms.single().causes)
    }

    @Test
    fun financialAppsStartForbiddenUntilTheUserDecides() = runTest {
        val h = Harness(this)
        h.policy.default = null
        h.policy.financial += "com.example.bank"
        h.brain.thenActions(openApp("Bank")).thenActions(finishCall())
        h.pilot.send("check my balance")
        h.settle()
        assertTrue(h.device.actions.isEmpty())

        h.policy.levels["com.example.bank"] = AppLevel.ALLOWED
        h.brain.thenActions(openApp("Bank")).thenActions(finishCall())
        h.pilot.send("check my balance")
        h.settle()
        assertEquals(listOf("open com.example.bank"), h.device.actions)
    }

    @Test
    fun askEveryTimeOnceIsRememberedForTheTaskOnly() = runTest {
        val h = Harness(this)
        h.policy.default = null
        h.ui.access = { AppAccess.ONCE }
        h.brain.thenActions(openApp("Chat")).thenActions(tap(1, 1)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf(AppRef("com.example.chat", "Chat")), h.ui.accessAsks, "asked once for open and tap")
        assertEquals(listOf("open com.example.chat", "tap 1,1"), h.device.actions)

        h.brain.thenActions(openApp("Chat")).thenActions(finishCall())
        h.pilot.send("again")
        h.settle()
        assertEquals(2, h.ui.accessAsks.size, "a new task asks again")
    }

    @Test
    fun askEveryTimeAlwaysIsStored() = runTest {
        val h = Harness(this)
        h.policy.default = null
        h.ui.access = { AppAccess.ALWAYS }
        h.brain.thenActions(openApp("Chat")).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(AppLevel.ALLOWED, h.policy.levels["com.example.chat"])
        h.brain.thenActions(openApp("Chat")).thenActions(finishCall())
        h.pilot.send("again")
        h.settle()
        assertEquals(1, h.ui.accessAsks.size)
        assertEquals(2, h.device.actions.size)
    }

    @Test
    fun askEveryTimeNoBlocksForTheTask() = runTest {
        val h = Harness(this)
        h.policy.default = null
        h.ui.access = { AppAccess.NO }
        h.brain.thenActions(openApp("Chat")).thenActions(openApp("Chat")).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertTrue(h.device.actions.isEmpty())
        assertEquals(1, h.ui.accessAsks.size)
        val text = h.brain.steps.last().text
        assertTrue("the user did not allow Chat in this task; do not use it, and do not reach the same thing another way on your own." in text)
        assertTrue("You may offer another way with ask_user; if the user asks for another app or the website, use that." in text)
        assertFalse("not allowed in Tapir's settings" in text, "a declined app is not a forbidden one")
    }

    @Test
    fun aTypedAnswerToTheAccessQuestionReadsAsTheUsersOwnRequest() = runTest {
        val h = Harness(this)
        h.policy.default = null
        h.ui.access = { awaitCancellation() }
        h.brain.thenActions(openApp("Chat")).thenActions(finishCall())
        h.pilot.send("play the song")
        h.settle()
        assertEquals(PilotState.WaitingForUser(WaitReason.APP_ACCESS), h.pilot.state.value)
        h.pilot.send("do it in the web browser instead")
        h.settle()
        val text = h.brain.steps.last().text
        // The user's words first, marked as their reply; then the note that lets them count.
        val said = text.indexOf("- Asked whether Tapir may use Chat, the user wrote instead: do it in the web browser instead")
        val note = text.lastIndexOf("if the user asks for another app or the website, use that")
        assertTrue(said >= 0 && note > said, text)
    }

    @Test
    fun aTypedAnswerToAConfirmationIsMarkedAsTheUsersReply() = runTest {
        val h = Harness(this)
        h.ui.approve = { awaitCancellation() }
        h.brain.thenActions(openApp("Maps")).thenActions(tap(1, 1, "Place the order", "risky" to true)).thenActions(finishCall())
        h.pilot.send("order lunch")
        h.settle()
        h.pilot.send("order it on the website instead")
        h.settle()
        val text = h.brain.steps.last().text
        assertTrue("- Asked to approve \"Place the order\", the user wrote instead: order it on the website instead" in text, text)
        assertTrue("If the user asks for another way themselves, that is a new instruction: follow it." in text)
    }

    @Test
    fun foregroundAppIsCheckedBeforeEveryTouch() = runTest {
        val h = Harness(this)
        h.policy.levels["com.example.bank"] = AppLevel.FORBIDDEN
        h.device.foreground = "com.example.bank" // say a link opened the bank app
        h.brain.thenActions(waitCall(1)).thenActions(tap(1, 1)).thenActions(back()).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf("back"), h.device.actions, "the tap in the forbidden app is refused; back is a way out")
        assertEquals(1, h.ui.handOvers.size)
    }

    @Test
    fun anAppInFrontThatIsNotKnownIsNeitherTouchedNorTypedInto_andTheTaskPausesAtTheFailureLimit() = runTest {
        val h = Harness(this)
        h.policy.levels["com.example.maps"] = AppLevel.ASK_EVERY_TIME
        h.device.foreground = null // the lookup failed: the app's level cannot be checked
        h.brain.thenActions(waitCall(1)).thenActions(tap(1, 1)).thenActions(typeText("hi")).thenActions(back())
            .thenActions(pressEnter()).thenActions(tap(2, 2)).thenActions(typeText("ho")).thenActions(tap(3, 3)).thenActions(typeText("hu"))
            .thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        // Back is a way out, not a touch in the app: it is not held back.
        assertEquals(listOf("back"), h.device.actions)
        assertTrue(h.ui.accessAsks.isEmpty(), "no level was looked up for an unknown app")
        assertTrue(TaskRunner.UNKNOWN_APP in h.brain.steps[2].text)
        // Shown to the user as a window Tapir cannot identify (again after each look that saw a frame).
        assertTrue(h.ui.blocks.isNotEmpty() && h.ui.blocks.all { it == ScreenBlock.Unidentified }, "${h.ui.blocks}")
        // Bounded: five refusals in a row after the back reach the failure limit.
        assertEquals(PilotState.Paused(PauseReason.FailureLimit), h.pilot.state.value)
    }

    @Test
    fun onAScreenWhoseAppIsNotKnownNothingIsTypedEither() = runTest {
        val h = Harness(this)
        h.device.foreground = null
        h.device.nextCapture = { Capture.Unidentified } // what the device answers then: nothing captured
        h.brain.thenActions(waitCall(1)).thenActions(typeText("hi")).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertTrue(h.device.actions.isEmpty())
        assertTrue(TaskRunner.UNKNOWN_APP in h.brain.steps[2].text)
        assertTrue(h.brain.steps.all { it.images.isEmpty() }, "no frame reached the model")
        assertEquals(listOf<ScreenBlock>(ScreenBlock.Unidentified), h.ui.blocks, "told once")
    }

    @Test
    fun extraConfirmAsksForEveryTap() = runTest {
        val h = Harness(this)
        h.policy.levels["com.example.maps"] = AppLevel.EXTRA_CONFIRM
        h.brain.thenActions(openApp("Maps")).thenActions(tap(1, 1)).thenActions(typeText("hi")).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(1, h.ui.confirms.size, "tap confirmed, open and type not")
        assertEquals(setOf(ConfirmCause.APP_EXTRA_CONFIRM), h.ui.confirms.single().causes)
        assertEquals(listOf("open com.example.maps", "tap 1,1", "type hi"), h.device.actions)
    }

    // ---- confirmation gate ---------------------------------------------------------------------

    @Test
    fun modelFlagHoldsTheActionWithACropOfTheTarget() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps"))
            .thenActions(tap(540, 1200, "Place the order", "risky" to true, "risk_reason" to "Pays 12 dollars"))
            .thenActions(finishCall())
        h.pilot.send("order lunch")
        h.settle()
        val c = h.ui.confirms.single()
        assertEquals("Place the order", c.description)
        assertEquals("Pays 12 dollars", c.reason)
        assertTrue(ConfirmCause.MODEL_FLAGGED in c.causes && ConfirmCause.RISKY_WORDING in c.causes)
        assertEquals(AppRef("com.example.maps", "Maps"), c.app)
        assertNotNull(c.screenshot)
        val f = assertNotNull(c.focus)
        assertEquals(0.5f, f.targetX)
        assertEquals(0.5f, f.targetY)
        assertTrue(f.left <= 0.5f && f.right >= 0.5f && f.top <= 0.5f && f.bottom >= 0.5f)
        assertEquals("tap 540,1200", h.device.actions.last())
    }

    @Test
    fun riskyWordingIsCaughtInCodeEvenIfTheModelDoesNotFlagIt() = runTest {
        val h = Harness(this)
        h.ui.approve = { false }
        h.brain.thenActions(openApp("Maps")).thenActions(tap(1, 1, "결제하기 버튼 누르기")).thenActions(finishCall("취소됨", false))
        h.pilot.send("결제해줘")
        h.settle()
        assertEquals(setOf(ConfirmCause.RISKY_WORDING), h.ui.confirms.single().causes)
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        val text = h.brain.steps.last().text
        assertTrue("not run: the user did not approve it" in text)
        assertTrue("Do not reach the same result another way on your own; you may offer another way with ask_user." in text)
    }

    @Test
    fun aSwipeWithRiskyWordingIsHeldTooEvenWithoutTheFlag() = runTest {
        val h = Harness(this)
        h.ui.approve = { false }
        val swipe = call("swipe", "x1" to 100, "y1" to 1200, "x2" to 900, "y2" to 1200, "intent" to "Swipe to pay")
        h.brain.thenActions(openApp("Maps")).thenActions(swipe).thenActions(finishCall("Not paid", false))
        h.pilot.send("pay the bill")
        h.settle()
        assertEquals(setOf(ConfirmCause.RISKY_WORDING), h.ui.confirms.single().causes)
        assertEquals(listOf("open com.example.maps"), h.device.actions)
    }

    @Test
    fun typingAndOpeningAppsAreNotHeldForTheirWording() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps", "Open Maps to pay")).thenActions(typeText("pay", "Type pay into the search box"))
            .thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertTrue(h.ui.confirms.isEmpty())
        assertEquals(listOf("open com.example.maps", "type pay"), h.device.actions)
    }

    @Test
    fun harmlessWordingIsNotHeld() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).thenActions(tap(1, 1, "Scroll the list in order to find the cafe")).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertTrue(h.ui.confirms.isEmpty())
    }

    @Test
    fun typingAMessageMeanwhileDeniesTheConfirmation() = runTest {
        val h = Harness(this)
        val gate = kotlinx.coroutines.CompletableDeferred<Boolean>()
        h.ui.approve = { gate.await() }
        h.brain.thenActions(openApp("Maps")).thenActions(tap(1, 1, "Send it", "risky" to true)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(PilotState.WaitingForUser(WaitReason.CONFIRMATION), h.pilot.state.value)
        h.pilot.send("wait, not yet")
        h.settle()
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        assertTrue("- Asked to approve \"Send it\", the user wrote instead: wait, not yet" in h.brain.steps.last().text)
    }

    // ---- secrets -------------------------------------------------------------------------------

    @Test
    fun passwordStepsAreRefusedInCode() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps"))
            .thenActions(typeText("hunter2", "Type the password"))
            .thenActions(tap(1, 1, "비밀번호 입력란 누르기"))
            .thenActions(finishCall())
        h.pilot.send("log in")
        h.settle()
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        // Two refused in a row: Tapir hands over by itself (SecretStepTest).
        assertEquals(listOf<HandOverRequest>(HandOverRequest.SecretStep), h.ui.handOvers)
        assertTrue("your next step is hand_over" in h.brain.steps[2].text)
    }
}
