package app.tapir.agent.core

import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.core.Refusal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The direct-control adapter: element operations first, refusals passed on, never worked around. */
@OptIn(ExperimentalCoroutinesApi::class)
class DirectSurfaceTest {
    private val ops = FakeDirectOps(41)
    private var scope: CoroutineScope? = null

    private fun runTest(body: suspend TestScope.(DirectSurface) -> Unit) = kotlinx.coroutines.test.runTest {
        val s = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        scope = s
        try {
            body(DirectSurface(ops, s, CoreLog.NONE, CoreConfig(panelFocusWaitMillis = 1_000)))
        } finally {
            s.cancel()
        }
    }

    @Test
    fun readingAdaptsTheSnapshotAndShowsNoContentInLogs() = runTest { surface ->
        val reading = surface.readScreen().valueOrNull()!!
        assertEquals(3, reading.items.size)
        assertEquals(ItemRole.BUTTON, reading.item(1)!!.role)
        assertEquals(ItemRole.TEXT_FIELD, reading.item(3)!!.role)
        assertTrue(reading.toPromptText().contains("Sign in"))
        assertFalse(reading.toString().contains("Sign in"))
        assertFalse(reading.item(1).toString().contains("Sign in"))
        assertFalse(reading.toString().contains("Name"))
    }

    @Test
    fun aTapOnAKnownElementBecomesANodeClick() = runTest { surface ->
        surface.readScreen()
        assertEquals(ActionResult.DONE, surface.tap(300f, 150f))
        assertEquals(listOf("read", "tapElement:1:false"), ops.calls)
        // Without a fresh reading the same point is a plain tap.
        assertEquals(ActionResult.DONE, surface.tap(300f, 150f))
        assertEquals("tap", ops.calls.last())
    }

    @Test
    fun aSwipeOnAListBecomesANodeScroll() = runTest { surface ->
        surface.readScreen()
        // Finger moves up: the content scrolls down.
        assertEquals(ActionResult.DONE, surface.swipe(500f, 1500f, 500f, 600f, 300))
        assertEquals("scrollElement:2:DOWN", ops.calls.last())
        assertEquals(ScrollWay.DOWN, DirectSurface.scrollWayFor(0f, 100f, 0f, 0f))
        assertEquals(ScrollWay.UP, DirectSurface.scrollWayFor(0f, 0f, 0f, 100f))
        assertEquals(ScrollWay.RIGHT, DirectSurface.scrollWayFor(100f, 0f, 0f, 0f))
        assertEquals(null, DirectSurface.scrollWayFor(0f, 0f, 100f, 100f))
    }

    @Test
    fun textGoesThroughTheFieldAndElementTextReplaces() = runTest { surface ->
        surface.text("hello")
        assertEquals("enterText:INSERT", ops.calls.last())
        val reading = surface.readScreen().valueOrNull()!!
        assertEquals(ActionResult.DONE, surface.setElementText(reading, 3, "Kim"))
        assertEquals("setElementText:3:REPLACE", ops.calls.last())
    }

    @Test
    fun typingWithReplaceSetsTheWholeField() = runTest { surface ->
        surface.text("new", replace = true)
        assertEquals("enterText:REPLACE", ops.calls.last())
        surface.text("", replace = true)
        assertEquals("enterText:REPLACE", ops.calls.last())
    }

    @Test
    fun anEditIsPlannedOnTheFieldInTheModuleAndMakesTheReadingStale() = runTest { surface ->
        val reading = surface.readScreen().valueOrNull()!!
        ops.field = app.tapir.agent.direct.FieldContent("I live in Seoul", 15, 15)
        val r = surface.editText(app.tapir.agent.hand.elements.FieldEdit.Replace("Seoul", "Busan"))
        assertEquals(app.tapir.agent.hand.elements.EditOutcome(app.tapir.agent.hand.elements.EditResult.DONE, matches = 1), r.valueOrNull())
        assertEquals("I live in Busan", ops.changes.single().text)
        assertEquals("edit", ops.calls.last())
        assertEquals(ActionProblem.ScreenChanged, surface.setElementText(reading, 3, "x").problemOrNull())
        ops.answer = { if (it == "edit") DirectResult.Refused(Refusal.PasswordInsertUnsupported) else null }
        assertEquals(ActionProblem.PasswordInsertUnsupported, surface.editText(app.tapir.agent.hand.elements.FieldEdit.SelectAll).problemOrNull())
    }

    @Test
    fun anOldReadingIsRefusedWithoutAsking() = runTest { surface ->
        val old = surface.readScreen().valueOrNull()!!
        surface.back()
        val n = ops.calls.size
        assertEquals(ActionResult.NotDone(ActionProblem.ScreenChanged), surface.tapElement(old, 1))
        assertEquals(ActionResult.NotDone(ActionProblem.ScreenChanged), surface.scrollElement(old, 2, ScrollWay.DOWN))
        assertEquals(n, ops.calls.size)
    }

    @Test
    fun aStaleRefusalIsNotRetriedByCoordinates() = runTest { surface ->
        surface.readScreen()
        ops.answer = { if (it.startsWith("tapElement")) DirectResult.Refused(Refusal.StaleSnapshot) else null }
        assertEquals(ActionResult.NotDone(ActionProblem.ScreenChanged), surface.tap(300f, 150f))
        assertEquals(listOf("read", "tapElement:1:false"), ops.calls)
    }

    @Test
    fun touchesWaitBrieflyForTheUsersTyping() = runTest { surface ->
        ops.panelTyping.value = true
        val tap = scope!!.async { surface.tap(5f, 5f) }
        runCurrent()
        assertTrue(ops.calls.isEmpty())
        ops.panelTyping.value = false
        runCurrent()
        assertEquals(ActionResult.DONE, tap.await())
        assertEquals(listOf("tap"), ops.calls)
    }

    @Test
    fun enterIsTheFieldsImeActionAndItsRefusalsAreTheirOwn() = runTest { surface ->
        assertEquals(true, surface.readScreen().valueOrNull()!!.item(3)!!.multiLine, "the field kind comes along")
        assertEquals(ActionResult.DONE, surface.enter())
        assertEquals("imeEnter", ops.calls.last())
        ops.answer = { if (it == "imeEnter") DirectResult.Refused(Refusal.ActionUnsupported) else null }
        assertEquals(ActionResult.NotDone(ActionProblem.ActionUnsupported), surface.enter())
        ops.answer = { if (it == "imeEnter") DirectResult.Refused(Refusal.NoFocusedField) else null }
        assertEquals(ActionResult.NotDone(ActionProblem.NoFocusedField), surface.enter())
    }

    @Test
    fun stillTypingIsExplainedNotForced() = runTest { surface ->
        ops.panelTyping.value = true
        ops.answer = { if (it == "back") DirectResult.Refused(Refusal.PanelHasInputFocus) else null }
        val back = scope!!.async { surface.back() }
        advanceTimeBy(1_500)
        runCurrent()
        assertEquals(ActionResult.NotDone(ActionProblem.WaitingForYourTyping), back.await())
        assertEquals(listOf("back"), ops.calls)
    }

    @Test
    fun pauseFollowsTheSessionAndReleaseCloses() = runTest { surface ->
        runCurrent()
        ops.pauseReason.value = app.tapir.agent.direct.core.PauseReason.OTHER_INPUT
        runCurrent()
        assertEquals(PauseCause.OTHER_INPUT, surface.pause.value)
        assertEquals(ActionResult.DONE, surface.continueAfterPause())
        runCurrent()
        assertEquals(null, surface.pause.value)
        surface.release()
        assertTrue(ops.closed)
        assertFalse(surface.alive.value)
    }

    @Test
    fun captureRefusalIsMapped() = runTest { surface ->
        assertEquals(ActionResult.NotDone(ActionProblem.ScreenGone), surface.capture())
    }
}
