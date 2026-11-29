package app.tapir.agent.pilot

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PilotLoopTest {

    @Test
    fun happyPathMultiStepTask() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps", "지도 열기"))
            .thenActions(tap(540, 200, "검색창 누르기", "memo" to listOf("Maps opened")))
            .thenActions(typeText("coffee", "커피 입력"))
            .thenActions(finishCall("커피 검색 결과를 열었어요"))
        h.pilot.send("지도에서 커피 검색해줘")
        h.settle()

        assertEquals(listOf("open com.example.maps", "tap 540,200", "type coffee"), h.device.actions)
        assertEquals("지도에서 커피 검색해줘", h.card.title)
        assertEquals(listOf("지도 열기", "검색창 누르기", "커피 입력"), h.card.steps)
        assertEquals(true, h.card.finished)
        assertEquals(listOf("커피 검색 결과를 열었어요"), h.ui.said)
        assertEquals(PilotState.Finished("커피 검색 결과를 열었어요", true), h.pilot.state.value)
        assertNull(h.store.saved)
        assertTrue(h.store.saves >= 4 && h.store.clears == 1)

        val r = h.brain.steps
        assertEquals(4, r.size)
        assertEquals(0, r[0].images.size, "nothing is captured before the first screen action")
        assertTrue("Not seen yet" in r[0].text)
        assertEquals(1, r[1].images.size)
        assertEquals(2, r[2].images.size, "previous and current")
        assertEquals(2, r[3].images.size)
        assertTrue("1. 지도 열기 | open_app(\"Maps\") → done" in r[3].text)
        assertTrue("3. 커피 입력 | type_text(\"coffee\") → done" in r[3].text)
        assertTrue("- Maps opened" in r[3].text)
        assertEquals(TokenUsage(input = 400, output = 40), h.pilot.usage.value)
        assertEquals(h.pilot.usage.value, h.ui.lastUsage)
        // The step delay ran between actions: 3 executed steps of 1 s each.
        assertEquals(3_000, testScheduler.currentTime)
    }

    @Test
    fun plainReplyHasNoTaskCardAndEntersHistory() = runTest {
        val h = Harness(this)
        h.brain.thenActions(replyCall("안녕하세요!"))
            .thenActions(replyCall("Fine"))
        h.pilot.send("안녕")
        h.settle()
        assertEquals(listOf("안녕하세요!"), h.ui.said)
        assertTrue(h.ui.cards.isEmpty())
        assertEquals(PilotState.Idle, h.pilot.state.value)
        assertEquals(0, h.device.captures)

        h.pilot.send("how are you")
        h.settle()
        val second = h.brain.steps[1].text
        assertTrue("User: 안녕\nTapir: 안녕하세요!" in second)
        assertTrue("# Request from the user\nhow are you" in second)
    }

    @Test
    fun finishedTaskHandsOnlyItsSummaryToTheConversation() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).thenActions(finishCall("Opened Maps")).thenActions(replyCall("ok"))
        h.pilot.send("open maps")
        h.settle()
        h.pilot.send("thanks")
        h.settle()
        val text = h.brain.steps.last().text
        assertTrue("User: open maps\nTask result: Done. Opened Maps" in text)
        assertFalse("open_app" in text.substringBefore("# Request from the user"))
    }

    @Test
    fun pixelsAreMappedToTheScreenAndClampedAtTheEdge() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).thenActions(tap(1080, 2400)).thenActions(tap(0, 0)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf("open com.example.maps", "tap 1079,2399", "tap 0,0"), h.device.actions)
    }

    @Test
    fun normalisedCoordinatesUseTheScreenSize() = runTest {
        val h = Harness(this, brain = FakeBrain(BrainProfile(CoordinateConvention.NORMALISED_1000)))
        h.device.size = ScreenSize(1000, 2000)
        h.brain.thenActions(openApp("Maps")).thenActions(tap(500, 250)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals("tap 500,500", h.device.actions[1])
    }

    @Test
    fun outOfRangeAndMalformedActionsAreReportedNotRun() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps"))
            .thenActions(tap(1200, 100))
            .thenActions(call("tap", "x" to 10, "intent" to "Tap"))
            .thenActions(call("tap", "x" to 10, "y" to 10))
            .thenActions(call("fly", "intent" to "Fly"))
            .thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        val last = h.brain.steps.last().text
        assertTrue("x = 1200 is outside the screenshot (0-1080)" in last)
        assertTrue("\"y\" is missing" in last)
        assertTrue("\"intent\" is missing" in last)
        assertTrue("fly: unknown tool" in last)
        // The latest rejection is also explained in the volatile notes.
        assertTrue("# About your last reply\n- Not run: fly: unknown tool." in last)
    }

    @Test
    fun tapBeforeAnyScreenshotIsRejectedAndTheScreenIsThenShown() = runTest {
        val h = Harness(this)
        h.brain.thenActions(tap(10, 10)).thenActions(finishCall())
        h.pilot.send("tap something")
        h.settle()
        assertTrue(h.device.actions.isEmpty())
        val second = h.brain.steps[1]
        assertTrue("no current screenshot to aim at" in second.text)
        assertEquals(1, second.images.size)
    }

    @Test
    fun secureFrameCannotBeTappedAndIsDescribed() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).thenActions(tap(10, 10)).thenActions(finishCall())
        h.pilot.send("go")
        h.device.nextCapture = { Capture.Secure }
        h.settle()
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        assertTrue("the capture is black" in h.brain.steps[1].text)
        assertTrue("no current screenshot to aim at" in h.brain.steps[2].text)
    }

    @Test
    fun anUnidentifiedWindowCannotBeTappedAndIsDescribedHonestly() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).thenActions(tap(10, 10)).thenActions(finishCall())
        h.pilot.send("go")
        h.device.nextCapture = { Capture.Unidentified }
        h.settle()
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        assertTrue(PromptBuilder.UNIDENTIFIED_SCREEN in h.brain.steps[1].text)
        assertTrue("protects this screen" !in h.brain.steps[1].text)
        assertTrue("no current screenshot to aim at" in h.brain.steps[2].text)
        assertTrue(h.ui.handOvers.isEmpty(), "no automatic hand-over")
    }

    @Test
    fun aForbiddenWindowIsNamedToTheModel_toldOnce_andTheHandOverSaysWhy() = runTest {
        val h = Harness(this)
        val wallet = AppRef("com.samsung.android.spay", "Samsung Wallet")
        h.brain.thenActions(openApp("Maps")).thenActions(waitCall(1)).thenActions(handOverCall("Close the wallet")).thenActions(finishCall())
        h.pilot.send("go")
        h.device.nextCapture = { Capture.Forbidden(wallet, smallWindow = true) }
        h.settle()
        val seen = h.brain.steps[1].text
        assertTrue(PromptBuilder.forbiddenScreen(wallet) in seen)
        assertTrue("Samsung Wallet (com.samsung.android.spay)" in seen && "set to Forbidden" in seen)
        assertTrue("protects this screen" !in seen && "capture is black" !in seen)
        // Two captures with the same block (after open_app and after wait): the user is told once.
        assertEquals(listOf<ScreenBlock>(ScreenBlock.ForbiddenApp(wallet, smallWindow = true)), h.ui.blocks)
        val handOver = h.ui.handOvers.single() as HandOverRequest.Requested
        assertEquals(ScreenBlock.ForbiddenApp(wallet, smallWindow = true), handOver.blockedBy)
    }

    @Test
    fun aBlockIsToldAgainOnlyAfterTheScreenWasSeen() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).thenActions(waitCall(1)).thenActions(waitCall(2)).thenActions(waitCall(3)).thenActions(waitCall(4))
            .thenActions(finishCall())
        h.pilot.send("go")
        val answers = ArrayDeque(listOf(Capture.Secure, Capture.Secure, Capture.Frame(h.device.frame(1)), Capture.Secure, Capture.Unidentified))
        h.device.nextCapture = { answers.removeFirstOrNull() ?: Capture.Unidentified }
        h.settle()
        assertEquals(listOf(ScreenBlock.Protected, ScreenBlock.Protected, ScreenBlock.Unidentified), h.ui.blocks)
        // A hand-over with nothing blocking says nothing about a block.
        assertEquals(null, ScreenBlock.of(Capture.Frame(h.device.frame(1))))
    }

    @Test
    fun screenGonePausesTheTask() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps"))
        h.pilot.send("go")
        h.device.nextCapture = { Capture.ScreenGone }
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.ScreenGone), h.pilot.state.value)
        assertEquals(listOf<PauseReason>(PauseReason.ScreenGone), h.ui.paused)
        assertTrue(h.store.saved != null)
    }

    @Test
    fun waitActionWaitsItsOwnTime() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).thenActions(waitCall(4)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(5_000, testScheduler.currentTime)
        assertTrue("wait(4s) → waited" in h.brain.steps.last().text)
    }

    @Test
    fun waitOutOfBoundsIsRejected() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).thenActions(waitCall(60)).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertTrue("seconds = 60 is outside 1-10" in h.brain.steps.last().text)
        assertEquals(1_000, testScheduler.currentTime)
    }
}
