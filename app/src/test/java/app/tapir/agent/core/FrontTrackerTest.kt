package app.tapir.agent.core

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FrontTrackerTest {
    @Test
    fun inFrontWhileAnyActivityIsStarted() {
        val t = FrontTracker()
        assertFalse(t.inFront)
        assertTrue(t.started())
        assertTrue(t.started()) // another one over it
        assertTrue(t.stopped(changingConfigurations = false))
        assertFalse(t.stopped(changingConfigurations = false))
    }

    @Test
    fun aReCreationIsNoChange() {
        val t = FrontTracker()
        t.started()
        assertTrue(t.stopped(changingConfigurations = true), "still in front while it is re-created")
        assertTrue(t.started())
        assertFalse(t.stopped(changingConfigurations = false))
    }

    @Test
    fun aStrayStopDoesNotGoBelowNothing() {
        val t = FrontTracker()
        assertFalse(t.stopped(changingConfigurations = false))
        assertTrue(t.started())
        assertFalse(t.stopped(changingConfigurations = false))
    }
}
