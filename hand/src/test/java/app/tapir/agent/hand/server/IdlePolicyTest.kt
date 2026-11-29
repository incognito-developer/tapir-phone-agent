package app.tapir.agent.hand.server

import app.tapir.agent.hand.HandProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IdlePolicyTest {
    private val ten = 600_000L

    @Test
    fun exitsAfterTimeoutWithoutDisplays() {
        assertEquals(IdlePolicy.Decision(true, null), IdlePolicy.decide(1_000 + ten, 1_000, ten, 0))
        assertEquals(IdlePolicy.Decision(true, null), IdlePolicy.decide(1_000 + ten + 5, 1_000, ten, 0))
    }

    @Test
    fun rechecksForTheRemainingTime() {
        assertEquals(IdlePolicy.Decision(false, ten - 250), IdlePolicy.decide(1_250, 1_000, ten, 0))
    }

    @Test
    fun displaysOrRunningCallsKeepItAlive() {
        assertEquals(IdlePolicy.Decision(false, ten), IdlePolicy.decide(10 * ten, 0, ten, 1))
        assertEquals(IdlePolicy.Decision(false, ten), IdlePolicy.decide(10 * ten, 0, ten, 0, callsInFlight = 1))
    }

    @Test
    fun zeroDisables() {
        assertEquals(IdlePolicy.Decision(false, null), IdlePolicy.decide(Long.MAX_VALUE / 2, 0, 0, 0))
    }

    @Test
    fun clockGoingBackwardsDoesNotExit() {
        assertEquals(IdlePolicy.Decision(false, ten), IdlePolicy.decide(500, 1_000, ten, 0))
    }

    @Test
    fun validTimeouts() {
        assertEquals(600_000L, HandProtocol.DEFAULT_IDLE_TIMEOUT_MILLIS)
        assertTrue(HandProtocol.isValidIdleTimeout(0))
        assertTrue(HandProtocol.isValidIdleTimeout(1_000))
        assertTrue(HandProtocol.isValidIdleTimeout(HandProtocol.DEFAULT_IDLE_TIMEOUT_MILLIS))
        assertFalse(HandProtocol.isValidIdleTimeout(999))
        assertFalse(HandProtocol.isValidIdleTimeout(-1))
        assertFalse(HandProtocol.isValidIdleTimeout(HandProtocol.MAX_IDLE_TIMEOUT_MILLIS + 1))
    }
}
