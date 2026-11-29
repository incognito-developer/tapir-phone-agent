package app.tapir.agent.adb

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PairingProblemTest {
    @Test
    fun exceptionsMapToTypedProblems() {
        assertEquals(PairingProblem.WRONG_CODE, PairingProblem.of(AdbException.WrongPairingCode()))
        assertEquals(PairingProblem.DIALOG_CLOSED, PairingProblem.of(AdbException.PairingServiceNotFound()))
        assertEquals(PairingProblem.WIRELESS_DEBUGGING_OFF, PairingProblem.of(AdbException.WirelessDebuggingOff()))
        assertEquals(PairingProblem.CONNECTION_FAILED, PairingProblem.of(AdbException.ConnectionLost()))
        assertEquals(PairingProblem.CONNECTION_FAILED, PairingProblem.of(AdbException.Timeout("t")))
        assertEquals(PairingProblem.IDENTITY_UNAVAILABLE, PairingProblem.of(AdbException.IdentityUnavailable("x")))
        assertEquals(PairingProblem.OTHER, PairingProblem.of(AdbException.ProtocolError("x")))
        assertEquals(PairingProblem.WRONG_CODE, PairingState.Failed(AdbException.WrongPairingCode()).problem)
    }

    @Suppress("DEPRECATION")
    @Test
    fun oldConstructorsStillWork() {
        // The app (and its tests) build states positionally / with lastError =; keep that compiling.
        val s = PairingState.AwaitingCode(AdbEndpoint(37000), lastError = "x")
        assertEquals("x", s.lastError)
        assertNull(s.problem)
        assertNull(PairingState.Searching().problem)
    }
}
