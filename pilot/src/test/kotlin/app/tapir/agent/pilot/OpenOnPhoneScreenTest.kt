package app.tapir.agent.pilot

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * open_app on the virtual screen for an app that is open on the phone's own screen: the user is
 * asked every time whether to close it there; only then it is closed and opened again.
 */
class OpenOnPhoneScreenTest {
    private val chat = AppRef("com.example.chat", "Chat")

    private fun Harness.refusedOnce(visible: Boolean? = false) {
        device.results.addLast(DeviceResult.OpenOnPhoneScreen(visible))
    }

    @Test
    fun confirmedItIsClosedThereAndOpenedHere() = runTest {
        val h = Harness(this)
        h.refusedOnce(visible = true)
        h.brain.thenActions(openApp("Chat")).thenActions(finishCall())
        h.pilot.send("message mom")
        h.settle()
        assertEquals(listOf("open com.example.chat", "close on phone com.example.chat", "open com.example.chat"), h.device.actions)
        val ask = h.ui.confirms.single()
        assertEquals(setOf(ConfirmCause.CLOSE_ON_PHONE_SCREEN), ask.causes)
        assertEquals(chat, ask.app)
        assertEquals(true, ask.visibleOnPhone)
        assertTrue("open_app Chat → done" in h.brain.steps[1].text || "→ done" in h.brain.steps[1].text)
        assertTrue(h.ui.closeFailures.isEmpty())
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
    }

    @Test
    fun cancelledNothingIsClosedAndTheModelIsToldNotToRetry() = runTest {
        val h = Harness(this)
        h.ui.approve = { false }
        h.refusedOnce()
        h.brain.thenActions(openApp("Chat")).thenActions(openApp("Chat")).thenActions(finishCall("Could not", false))
        h.pilot.send("message mom")
        h.settle()
        assertEquals(listOf("open com.example.chat"), h.device.actions, "nothing closed, and the second open_app is not even tried")
        assertEquals(1, h.ui.confirms.size, "the same task does not ask again after a no")
        assertTrue(TaskRunner.CLOSE_DECLINED in h.brain.steps[1].text)
        assertTrue(TaskRunner.CLOSE_DECLINED_BEFORE in h.brain.steps[2].text)
    }

    @Test
    fun askedAgainInTheNextTaskNoRememberedConsent() = runTest {
        val h = Harness(this)
        h.refusedOnce()
        h.brain.thenActions(openApp("Chat")).thenActions(finishCall())
        h.pilot.send("one")
        h.settle()
        h.refusedOnce()
        h.brain.thenActions(openApp("Chat")).thenActions(finishCall())
        h.pilot.send("two")
        h.settle()
        assertEquals(2, h.ui.confirms.size)
        assertEquals(2, h.device.actions.count { it.startsWith("close on phone") })
    }

    @Test
    fun aRemovalThatFailsIsSaidToTheUserAndTheModel() = runTest {
        val h = Harness(this)
        h.refusedOnce()
        h.device.closeResults.addLast(DeviceResult.Failed("platform"))
        h.brain.thenActions(openApp("Chat")).thenActions(finishCall("Could not", false))
        h.pilot.send("message mom")
        h.settle()
        assertEquals(listOf("open com.example.chat", "close on phone com.example.chat"), h.device.actions)
        assertEquals(listOf(chat), h.ui.closeFailures)
        assertTrue(TaskRunner.CLOSE_FAILED in h.brain.steps[1].text)
    }

    @Test
    fun stillRefusedAfterClosingIsSaidToTheUserAndTheModel() = runTest {
        val h = Harness(this)
        h.refusedOnce()
        h.refusedOnce()
        h.brain.thenActions(openApp("Chat")).thenActions(finishCall("Could not", false))
        h.pilot.send("message mom")
        h.settle()
        assertEquals(listOf("open com.example.chat", "close on phone com.example.chat", "open com.example.chat"), h.device.actions)
        assertEquals(listOf(chat), h.ui.closeFailures)
        assertTrue(TaskRunner.CLOSE_FAILED in h.brain.steps[1].text)
    }

    @Test
    fun aForbiddenAppIsRefusedBeforeAnyOfThis() = runTest {
        val h = Harness(this)
        h.policy.levels["com.example.chat"] = AppLevel.FORBIDDEN
        h.ui.handBack = { HandBack.DECLINED }
        h.refusedOnce()
        h.brain.thenActions(openApp("Chat")).thenActions(finishCall("Could not", false))
        h.pilot.send("message mom")
        h.settle()
        assertTrue(h.device.actions.isEmpty())
        assertTrue(h.ui.confirms.isEmpty())
    }

    @Test
    fun tapirItselfIsNeverClosed() = runTest {
        val h = Harness(this)
        h.policy.levels[Harness.OWN] = AppLevel.ALLOWED
        h.device.apps = h.device.apps + LaunchableApp(Harness.OWN, "Tapir")
        h.refusedOnce()
        h.brain.thenActions(openApp("Tapir")).thenActions(finishCall())
        h.pilot.send("open tapir")
        h.settle()
        assertTrue(h.device.actions.none { it.startsWith("close on phone") })
        assertTrue(h.ui.confirms.isEmpty())
    }
}
