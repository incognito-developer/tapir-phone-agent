package app.tapir.agent.hand.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WindowSettleTest {
    private class FakeClock {
        var now = 1_000L
        val sleeps = ArrayList<Long>()
        var clears = 0
        fun sleep(ms: Long) { sleeps += ms; now += ms }
    }

    private fun poll(c: FakeClock, max: Long, probe: () -> Boolean) =
        WindowSettle.poll(max, 100, { c.now }, c::sleep, { c.clears++ }, probe)

    @Test
    fun windowsAlreadyThereCostNothing() {
        val c = FakeClock()
        val r = poll(c, 1_500) { true }
        assertTrue(r.found)
        assertEquals(1, r.tries)
        assertEquals(0, r.waitedMillis)
        assertTrue(c.sleeps.isEmpty())
        assertEquals(0, c.clears)
    }

    @Test
    fun windowsAppearingLaterAreFoundAndCacheIsClearedBetweenTries() {
        val c = FakeClock()
        var calls = 0
        val r = poll(c, 1_500) { ++calls >= 4 }
        assertTrue(r.found)
        assertEquals(4, r.tries)
        assertEquals(300, r.waitedMillis)
        assertEquals(3, c.clears)
    }

    @Test
    fun waitIsBoundedAndNeverSleepsPastTheDeadline() {
        val c = FakeClock()
        val r = poll(c, 250) { false }
        assertFalse(r.found)
        assertEquals(listOf(100L, 100L, 50L), c.sleeps)
        assertEquals(250, r.waitedMillis)
        assertEquals(4, r.tries) // the last probe runs after the last clear
    }
}
