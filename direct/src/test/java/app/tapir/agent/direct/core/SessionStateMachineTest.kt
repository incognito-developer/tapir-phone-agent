package app.tapir.agent.direct.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionStateMachineTest {
    private val ok = Conditions(serviceConnected = true, screenInteractive = true, keyguardLocked = false)

    private fun opened(): Pair<SessionStateMachine, Long> {
        val m = SessionStateMachine()
        val id = (m.open(ok) as SessionStateMachine.OpenResult.Opened).sessionId
        assertTrue(m.overlayShown(id))
        return m to id
    }

    @Test
    fun nothingWithoutASession() {
        val m = SessionStateMachine()
        assertEquals(SessionPhase.None, m.phase)
        assertEquals(Refusal.NoSession, m.checkAct(1, ok))
        assertEquals(Refusal.NoSession, m.resume(1, ok))
        assertFalse(m.pause(PauseReason.USER_TOUCH))
        assertFalse(m.stop(null, StopReason.CLOSED_BY_APP))
    }

    @Test
    fun openRefusals() {
        val m = SessionStateMachine()
        assertEquals(SessionStateMachine.OpenResult.Refused(Refusal.ServiceNotConnected), m.open(ok.copy(serviceConnected = false)))
        assertEquals(SessionStateMachine.OpenResult.Refused(Refusal.ScreenOff), m.open(ok.copy(screenInteractive = false)))
        assertEquals(SessionStateMachine.OpenResult.Refused(Refusal.Locked), m.open(ok.copy(keyguardLocked = true)))
        assertTrue(m.open(ok) is SessionStateMachine.OpenResult.Opened)
        assertEquals(SessionStateMachine.OpenResult.Refused(Refusal.SessionAlreadyOpen), m.open(ok))
    }

    @Test
    fun noActingBeforeTheOverlayIsShown() {
        val m = SessionStateMachine()
        val id = (m.open(ok) as SessionStateMachine.OpenResult.Opened).sessionId
        assertEquals(Refusal.OverlayNotShown, m.checkAct(id, ok))
        assertFalse(m.overlayShown(id + 1))
        assertTrue(m.overlayShown(id))
        assertNull(m.checkAct(id, ok))
    }

    @Test
    fun everyPauseReasonIsStickyUntilExplicitResume() {
        for (reason in PauseReason.entries) {
            val (m, id) = opened()
            assertTrue(m.pause(reason))
            assertEquals(SessionPhase.Paused(id, reason), m.phase)
            assertEquals(Refusal.SessionPaused(reason), m.checkAct(id, ok))
            // A second cause keeps the first reason.
            assertFalse(m.pause(PauseReason.USER_TOUCH))
            assertEquals(SessionPhase.Paused(id, reason), m.phase)
            // Still paused after any number of checks; only resume leaves Paused.
            repeat(3) { assertEquals(Refusal.SessionPaused(reason), m.checkAct(id, ok)) }
            assertNull(m.resume(id, ok))
            assertEquals(SessionPhase.Active(id), m.phase)
            assertNull(m.checkAct(id, ok))
        }
    }

    @Test
    fun screenOffAndKeyguardFoundAtCheckTimePause() {
        val (m, id) = opened()
        assertEquals(Refusal.SessionPaused(PauseReason.SCREEN_OFF), m.checkAct(id, ok.copy(screenInteractive = false)))
        assertEquals(SessionPhase.Paused(id, PauseReason.SCREEN_OFF), m.phase)

        val (m2, id2) = opened()
        assertEquals(Refusal.SessionPaused(PauseReason.KEYGUARD), m2.checkAct(id2, ok.copy(keyguardLocked = true)))
        assertEquals(SessionPhase.Paused(id2, PauseReason.KEYGUARD), m2.phase)
    }

    @Test
    fun resumeRefusedWhileConditionsForbidActing() {
        val (m, id) = opened()
        m.pause(PauseReason.SCREEN_OFF)
        assertEquals(Refusal.ScreenOff, m.resume(id, ok.copy(screenInteractive = false)))
        assertEquals(Refusal.Locked, m.resume(id, ok.copy(keyguardLocked = true)))
        assertEquals(Refusal.ServiceNotConnected, m.resume(id, ok.copy(serviceConnected = false)))
        assertTrue(m.phase is SessionPhase.Paused)
        assertEquals(Refusal.NoSession, m.resume(id + 1, ok))
        assertNull(m.resume(id, ok))
    }

    @Test
    fun stopFromActiveOrPausedAndByAnyCause() {
        for (reason in StopReason.entries) {
            val (m, id) = opened()
            if (reason.ordinal % 2 == 0) m.pause(PauseReason.USER_TOUCH)
            assertFalse(m.stop(id + 1, reason))
            assertTrue(m.stop(if (reason == StopReason.SERVICE_DISCONNECTED) null else id, reason))
            assertEquals(SessionPhase.None, m.phase)
            assertEquals(reason, m.lastStop)
            assertEquals(Refusal.NoSession, m.checkAct(id, ok))
            assertEquals(Refusal.NoSession, m.resume(id, ok))
        }
    }

    @Test
    fun serviceLossRefusesActing() {
        val (m, id) = opened()
        assertEquals(Refusal.ServiceNotConnected, m.checkAct(id, ok.copy(serviceConnected = false)))
    }

    @Test
    fun newSessionGetsNewIdAndOldIdIsDead() {
        val (m, id) = opened()
        m.stop(id, StopReason.CLOSED_BY_APP)
        val id2 = (m.open(ok) as SessionStateMachine.OpenResult.Opened).sessionId
        assertTrue(id2 != id)
        m.overlayShown(id2)
        assertEquals(Refusal.NoSession, m.checkAct(id, ok))
        assertNull(m.checkAct(id2, ok))
    }

    @Test
    fun snapshotsAreValidOnlyUntilTheNextActionPauseOrNewerSnapshot() {
        val (m, id) = opened()
        val epoch = m.epoch
        val s1 = m.newSnapshot(id, epoch)!!
        assertTrue(m.isSnapshotCurrent(id, s1.sequence))
        val s2 = m.newSnapshot(id, epoch)!!
        assertFalse(m.isSnapshotCurrent(id, s1.sequence))
        assertTrue(m.isSnapshotCurrent(id, s2.sequence))
        m.recordAction(id)
        assertFalse(m.isSnapshotCurrent(id, s2.sequence))

        val s3 = m.newSnapshot(id, m.epoch)!!
        m.pause(PauseReason.USER_TOUCH)
        assertFalse(m.isSnapshotCurrent(id, s3.sequence))
        m.resume(id, ok)
        assertFalse(m.isSnapshotCurrent(id, s3.sequence))
    }

    @Test
    fun readsStartedBeforeAPauseAreDiscarded() {
        val (m, id) = opened()
        val epoch = m.epoch
        m.pause(PauseReason.USER_TOUCH)
        m.resume(id, ok)
        assertFalse(m.stillActive(id, epoch))
        assertNull(m.newSnapshot(id, epoch))
        assertTrue(m.stillActive(id, m.epoch))
    }

    @Test
    fun whyNotActiveExplains() {
        val (m, id) = opened()
        m.pause(PauseReason.KEYGUARD)
        assertEquals(Refusal.SessionPaused(PauseReason.KEYGUARD), m.whyNotActive(id))
        m.stop(id, StopReason.STOPPED_BY_USER)
        assertEquals(Refusal.NoSession, m.whyNotActive(id))
    }
}
