package app.tapir.agent.direct.core

/** The session as the UI sees it. */
sealed interface SessionPhase {
    val sessionId: Long?

    data object None : SessionPhase {
        override val sessionId: Long? get() = null
    }
    data class Active(override val sessionId: Long) : SessionPhase
    data class Paused(override val sessionId: Long, val reason: PauseReason) : SessionPhase
}

/** Device facts sampled before a decision. */
data class Conditions(
    val serviceConnected: Boolean,
    val screenInteractive: Boolean,
    val keyguardLocked: Boolean,
)

/** Identifies "the screen as last read": invalid after any action, pause or resume. */
data class SnapshotToken(val sessionId: Long, val epoch: Long, val actionSeq: Long, val sequence: Long)

/**
 * The session lifecycle. Pure and not thread-safe: the engine calls it under one lock.
 *
 *   None --open--> Active <--resume-- Paused
 *                    |  \--pause(reason)--> Paused
 *                    \--stop(reason)--> None  (from Active or Paused)
 *
 * Pauses are sticky: only [resume] (explicit, by app code) leaves Paused, and only when the
 * conditions allow acting. A further pause while paused keeps the first reason. Every
 * transition into or out of Paused bumps [epoch], which invalidates snapshots and makes
 * in-flight reads discard their result.
 */
class SessionStateMachine {
    var phase: SessionPhase = SessionPhase.None
        private set
    var lastStop: StopReason? = null
        private set
    var epoch: Long = 0
        private set

    private var nextId = 1L
    private var overlayShown = false
    private var actionSeq = 0L
    private var snapshotSeq = 0L
    private var latestSnapshot: SnapshotToken? = null

    val currentId: Long? get() = phase.sessionId

    /** Number of recorded actions in the current session (for "has the screen been acted on since"). */
    val actions: Long get() = actionSeq

    sealed interface OpenResult {
        data class Opened(val sessionId: Long) : OpenResult
        data class Refused(val refusal: Refusal) : OpenResult
    }

    fun open(c: Conditions): OpenResult {
        if (!c.serviceConnected) return OpenResult.Refused(Refusal.ServiceNotConnected)
        if (phase != SessionPhase.None) return OpenResult.Refused(Refusal.SessionAlreadyOpen)
        if (!c.screenInteractive) return OpenResult.Refused(Refusal.ScreenOff)
        if (c.keyguardLocked) return OpenResult.Refused(Refusal.Locked)
        val id = nextId++
        phase = SessionPhase.Active(id)
        overlayShown = false
        actionSeq = 0
        latestSnapshot = null
        epoch++
        return OpenResult.Opened(id)
    }

    /** The overlay of session [id] is on screen; nothing is done before this. */
    fun overlayShown(id: Long): Boolean {
        if (currentId != id) return false
        overlayShown = true
        return true
    }

    /** Active -> Paused. Returns true if this call paused the session. */
    fun pause(reason: PauseReason): Boolean {
        val p = phase as? SessionPhase.Active ?: return false
        phase = SessionPhase.Paused(p.sessionId, reason)
        epoch++
        latestSnapshot = null
        return true
    }

    /** Paused -> Active if conditions allow; otherwise the refusal (the session stays paused). */
    fun resume(id: Long, c: Conditions): Refusal? {
        val p = phase
        if (p.sessionId != id) return Refusal.NoSession
        if (p is SessionPhase.Active) return null
        if (!c.serviceConnected) return Refusal.ServiceNotConnected
        if (!overlayShown) return Refusal.OverlayNotShown
        if (!c.screenInteractive) return Refusal.ScreenOff
        if (c.keyguardLocked) return Refusal.Locked
        phase = SessionPhase.Active(id)
        epoch++
        return null
    }

    /** Ends session [id] (or whichever is open, if [id] is null). Returns true if one was ended. */
    fun stop(id: Long?, reason: StopReason): Boolean {
        val current = currentId ?: return false
        if (id != null && id != current) return false
        phase = SessionPhase.None
        lastStop = reason
        overlayShown = false
        latestSnapshot = null
        epoch++
        return true
    }

    /**
     * May session [id] act or read now? Null if yes. Screen-off and keyguard found here pause the
     * session (the caller publishes the new state).
     */
    fun checkAct(id: Long, c: Conditions): Refusal? {
        val p = phase
        if (p.sessionId != id) return Refusal.NoSession
        if (p is SessionPhase.Paused) return Refusal.SessionPaused(p.reason)
        if (!c.serviceConnected) return Refusal.ServiceNotConnected
        if (!overlayShown) return Refusal.OverlayNotShown
        if (!c.screenInteractive) {
            pause(PauseReason.SCREEN_OFF)
            return Refusal.SessionPaused(PauseReason.SCREEN_OFF)
        }
        if (c.keyguardLocked) {
            pause(PauseReason.KEYGUARD)
            return Refusal.SessionPaused(PauseReason.KEYGUARD)
        }
        return null
    }

    /** True if session [id] is still active and nothing paused it since [sinceEpoch]. */
    fun stillActive(id: Long, sinceEpoch: Long): Boolean =
        phase == SessionPhase.Active(id) && epoch == sinceEpoch

    /** Refusal explaining why [stillActive] is false. */
    fun whyNotActive(id: Long): Refusal = when (val p = phase) {
        is SessionPhase.Paused -> if (p.sessionId == id) Refusal.SessionPaused(p.reason) else Refusal.NoSession
        is SessionPhase.Active -> if (p.sessionId == id) Refusal.StaleSnapshot else Refusal.NoSession
        SessionPhase.None -> Refusal.NoSession
    }

    /** Something that may change the screen is about to be done. */
    fun recordAction(id: Long) {
        if (currentId == id) {
            actionSeq++
            latestSnapshot = null
        }
    }

    /** A new snapshot of session [id] taken during [atEpoch]; null if that is no longer current. */
    fun newSnapshot(id: Long, atEpoch: Long): SnapshotToken? {
        if (!stillActive(id, atEpoch)) return null
        val t = SnapshotToken(id, epoch, actionSeq, ++snapshotSeq)
        latestSnapshot = t
        return t
    }

    /** Elements of the snapshot with [sequence] may be used: it is the latest and nothing happened since. */
    fun isSnapshotCurrent(id: Long, sequence: Long): Boolean {
        val t = latestSnapshot ?: return false
        return t.sessionId == id && t.sequence == sequence && t.epoch == epoch && t.actionSeq == actionSeq &&
            phase == SessionPhase.Active(id)
    }
}
