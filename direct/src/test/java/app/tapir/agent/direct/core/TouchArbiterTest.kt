package app.tapir.agent.direct.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TouchArbiterTest {
    private fun arbiter() = TouchArbiter(earlyToleranceMillis = 15, lateToleranceMillis = 400, graceAfterFinishMillis = 150, panelMatchMillis = 50, typingWindowMillis = 400)

    /** Outside touch while the panel is not focused; resolves deferred verdicts after the wait. */
    private fun TouchArbiter.touch(eventTime: Long, now: Long = eventTime + 2, injected: Boolean = false, focused: Boolean = false): TouchVerdict {
        val v = outsideTouch(eventTime, now, injected, focused)
        if (v != TouchVerdict.DEFERRED) return v
        return resolve(now + (if (focused) typingWindowMillis else panelMatchMillis)) ?: TouchVerdict.DEFERRED
    }

    @Test
    fun userTouchWithNoGestureInFlightPauses() {
        val a = arbiter()
        assertEquals(TouchVerdict.DEFERRED, a.outsideTouch(1000, 1002, injectedFlag = false, panelFocused = false))
        assertNull(a.resolve(1030)) // still waiting for a possible panel down
        assertEquals(TouchVerdict.USER, a.resolve(1052))
        assertTrue(TouchVerdict.USER.pauses)
    }

    @Test
    fun ownTapIsRecognised() {
        val a = arbiter()
        a.gestureDispatched(1, dispatchedAt = 1000, downOffsets = listOf(0))
        assertEquals(TouchVerdict.OWN, a.touch(1004))
        a.gestureFinished(1, 1060)
        assertFalse(a.hasDeferred)
    }

    @Test
    fun userTouchDuringOwnLongSwipeAfterOurDownPauses() {
        val a = arbiter()
        a.gestureDispatched(1, 1000, listOf(0))
        assertEquals(TouchVerdict.OWN, a.touch(1003))
        // Our only touch-down is accounted for; anything else is the user.
        assertEquals(TouchVerdict.USER, a.touch(1200))
    }

    @Test
    fun userTouchThatStealsOurSlotIsCaughtWhenOurDownArrives() {
        val a = arbiter()
        a.gestureDispatched(1, 1000, listOf(0))
        assertEquals(TouchVerdict.OWN, a.touch(1001)) // the user's, but indistinguishable
        assertEquals(TouchVerdict.USER, a.touch(1010)) // ours: no slot left -> pause
    }

    @Test
    fun touchAfterTheGestureFinishedIsNeverOwn() {
        val a = arbiter()
        a.gestureDispatched(1, 1000, listOf(0))
        assertEquals(TouchVerdict.OWN, a.touch(1002))
        a.gestureFinished(1, 1060)
        // A second slot-shaped touch within the late tolerance but after completion is the user.
        a.gestureDispatched(2, 2000, listOf(0))
        a.gestureFinished(2, 2055) // our down was lost (e.g. landed above the watcher)
        assertEquals(TouchVerdict.USER, a.touch(2100, now = 2101))
    }

    @Test
    fun touchBeforeDispatchIsNotOwn() {
        val a = arbiter()
        a.gestureDispatched(1, 1000, listOf(0))
        assertEquals(TouchVerdict.USER, a.touch(900))
    }

    @Test
    fun finishedGesturesArePrunedAfterGrace() {
        val a = arbiter()
        a.gestureDispatched(1, 1000, listOf(0))
        a.gestureFinished(1, 1050)
        assertEquals(TouchVerdict.USER, a.touch(1040, now = 1300)) // arrives late, gesture already pruned
    }

    @Test
    fun sequentialStrokesExpectOneDownEach() {
        val a = arbiter()
        val strokes = listOf(
            app.tapir.agent.direct.model.GestureStroke(listOf(app.tapir.agent.direct.model.GesturePoint(1f, 1f)), 100, 0),
            app.tapir.agent.direct.model.GestureStroke(listOf(app.tapir.agent.direct.model.GesturePoint(2f, 2f)), 100, 300),
        )
        a.gestureDispatched(1, 1000, GesturePlan.expectedDownOffsets(strokes))
        assertEquals(TouchVerdict.OWN, a.touch(1002))
        assertEquals(TouchVerdict.OWN, a.touch(1303))
        assertEquals(TouchVerdict.USER, a.touch(1350))
    }

    @Test
    fun injectedFlagIsLearnedThenRequired() {
        val a = arbiter()
        a.gestureDispatched(1, 1000, listOf(0))
        assertEquals(TouchVerdict.OWN, a.touch(1002, injected = true))
        assertTrue(a.injectedFlagTrusted)
        a.gestureFinished(1, 1050)
        a.gestureDispatched(2, 2000, listOf(0))
        // A flagless touch at exactly the expected time is now known to be the user's.
        assertEquals(TouchVerdict.USER, a.touch(2001, injected = false))
        assertEquals(TouchVerdict.OWN, a.touch(2004, injected = true))
    }

    @Test
    fun injectedTouchThatIsNotOursIsAnotherService() {
        val a = arbiter()
        assertEquals(TouchVerdict.OTHER_INJECTED, a.touch(1000, injected = true))
        assertTrue(TouchVerdict.OTHER_INJECTED.pauses)
    }

    @Test
    fun touchesOnTheTapirPanelNeverPause() {
        val a = arbiter()
        // Panel down delivered first, then (if the watcher sees it at all) the outside event.
        assertEquals(TouchVerdict.PANEL, a.panelDown(1000))
        assertEquals(TouchVerdict.PANEL, a.touch(1000))
        // Outside event first, panel down shortly after: the deferred touch is dropped.
        assertEquals(TouchVerdict.DEFERRED, a.outsideTouch(2000, 2001, injectedFlag = false, panelFocused = false))
        a.panelDown(2000)
        assertNull(a.resolve(2100))
        assertFalse(a.hasDeferred)
        assertFalse(TouchVerdict.PANEL.pauses)
    }

    @Test
    fun typingOnTheKeyboardForThePanelNeverPauses() {
        val a = arbiter()
        // Keyboard keys: the panel keeps window focus.
        repeat(5) { k ->
            val t = 1000L + k * 120
            assertEquals(TouchVerdict.DEFERRED, a.outsideTouch(t, t + 1, injectedFlag = false, panelFocused = true))
        }
        assertNull(a.resolve(1100))
        var verdicts = listOfNotNull(a.resolve(2000))
        assertEquals(listOf(TouchVerdict.KEYBOARD), verdicts)
        assertFalse(a.hasDeferred)
        assertFalse(TouchVerdict.KEYBOARD.pauses)
        verdicts = listOfNotNull(a.panelFocusLost(2100))
        assertEquals(emptyList(), verdicts) // nothing pending
    }

    @Test
    fun touchingTheAppWhileTypingPausesWhenFocusMovesToIt() {
        val a = arbiter()
        assertEquals(TouchVerdict.DEFERRED, a.outsideTouch(1000, 1001, injectedFlag = false, panelFocused = true))
        assertEquals(TouchVerdict.USER, a.panelFocusLost(1080))
        assertFalse(a.hasDeferred)
    }

    @Test
    fun theLastKeysBeforeSendAreNotATouchOnTheApp() {
        // Send (or an answer button, or Back) makes Tapir let go of the focus itself.
        val a = arbiter()
        assertEquals(TouchVerdict.DEFERRED, a.outsideTouch(1000, 1001, injectedFlag = false, panelFocused = true))
        assertNull(a.panelFocusLost(1080, released = true))
        assertEquals(TouchVerdict.KEYBOARD, a.resolve(1401))
        assertFalse(a.hasDeferred)
    }

    @Test
    fun focusLostLongAfterAKeyPressIsNotAttributedToIt() {
        val a = arbiter()
        a.outsideTouch(1000, 1001, injectedFlag = false, panelFocused = true)
        assertNull(a.panelFocusLost(1500))
        assertEquals(TouchVerdict.KEYBOARD, a.resolve(1500))
    }

    @Test
    fun userWinsWhenResolvingMixedDeferrals() {
        val a = arbiter()
        a.outsideTouch(1000, 1000, injectedFlag = false, panelFocused = true) // keyboard-ish
        a.outsideTouch(1300, 1300, injectedFlag = false, panelFocused = false) // app touch after focus left
        assertEquals(TouchVerdict.USER, a.resolve(1500))
        assertNull(a.nextResolveAt())
    }

    @Test
    fun nextResolveAtAndReset() {
        val a = arbiter()
        assertNull(a.nextResolveAt())
        a.outsideTouch(1000, 1001, injectedFlag = false, panelFocused = false)
        assertEquals(1051, a.nextResolveAt())
        a.gestureDispatched(1, 1000, listOf(0))
        a.reset()
        assertNull(a.nextResolveAt())
        assertEquals(0, a.gesturesInFlight)
    }
}
