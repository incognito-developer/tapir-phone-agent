package app.tapir.agent.direct.core

/**
 * Decides who produced each touch-down on the real screen. Pure and single-threaded (the engine
 * calls it under its lock); all times are SystemClock.uptimeMillis().
 *
 * Signals (see the Android side):
 *  - A 1x1 px, always-touchable watcher overlay with FLAG_WATCH_OUTSIDE_TOUCH receives an
 *    ACTION_OUTSIDE for the first finger-down of every touch sequence that lands on a window below
 *    it - the user's and our own dispatched gestures alike. For other apps' windows the platform
 *    zeroes the coordinates, so only the event time and flags are usable.
 *  - Tapir's panel window receives its own ACTION_DOWNs directly ([panelDown]).
 *  - The platform tags input injected by any accessibility service with a flag (hidden constant
 *    0x800); whether it survives onto ACTION_OUTSIDE is learned at run time ([injectedFlagTrusted]).
 *  - Our dispatchGesture call and its completion callback bracket the time our touch-downs occur.
 *
 * Rules, in order, for each ACTION_OUTSIDE ([outsideTouch]):
 *  1. Same event time as a recorded panel down: the touch was on Tapir's panel -> [TouchVerdict.PANEL].
 *  2. It matches an unused expected touch-down of an in-flight gesture (event time within
 *     [expected - early, expected + late], and not after that gesture finished) -> OWN.
 *     Once an own touch has been seen carrying the injected flag, a touch without it never
 *     matches (it is the user's even if the timing fits).
 *  3. It carries the injected flag -> OTHER_INJECTED (another accessibility service).
 *  4. Otherwise it is deferred briefly: the panel's own ACTION_DOWN may arrive after the
 *     ACTION_OUTSIDE, and while the user is typing in the panel their keyboard touches look exactly
 *     like touches on the app. A deferred touch resolves (see [resolve], [panelFocusLost]) to
 *       - PANEL if the panel reports a down with that event time,
 *       - USER if the panel was not focused, after [panelMatchMillis],
 *       - USER if the panel was focused and loses window focus within [typingWindowMillis]
 *         (tapping another app moves window focus to it; keyboard keys do not), unless Tapir
 *         released the focus itself (sending, answering, Back),
 *       - KEYBOARD (ignored) if the panel was focused and kept focus for [typingWindowMillis].
 */
class TouchArbiter(
    private val earlyToleranceMillis: Long = 15,
    private val lateToleranceMillis: Long = 400,
    private val graceAfterFinishMillis: Long = 150,
    val panelMatchMillis: Long = 50,
    val typingWindowMillis: Long = 400,
) {
    private class Slot(val expectedAt: Long) { var used = false }
    private class Pending(val id: Long, val dispatchedAt: Long, val slots: List<Slot>, val lastExpected: Long) {
        var finishedAt: Long? = null
    }
    private class Deferred(val eventTime: Long, val receivedAt: Long, val panelFocused: Boolean)

    private val gestures = ArrayList<Pending>()
    private val deferred = ArrayList<Deferred>()
    private val panelDowns = ArrayDeque<Long>()

    /** Set once an own touch carried the injected flag; from then on the flag is required. */
    var injectedFlagTrusted = false
        private set

    fun gestureDispatched(id: Long, dispatchedAt: Long, downOffsets: List<Long>) {
        val slots = downOffsets.map { Slot(dispatchedAt + it) }
        gestures += Pending(id, dispatchedAt, slots, slots.maxOfOrNull { it.expectedAt } ?: dispatchedAt)
    }

    fun gestureFinished(id: Long, now: Long) {
        gestures.firstOrNull { it.id == id }?.finishedAt = now
    }

    /** Tapir's panel received an ACTION_DOWN with this event time. Always PANEL: never pauses. */
    fun panelDown(eventTime: Long): TouchVerdict {
        panelDowns.addLast(eventTime)
        while (panelDowns.size > 16) panelDowns.removeFirst()
        deferred.removeAll { it.eventTime == eventTime }
        return TouchVerdict.PANEL
    }

    fun outsideTouch(eventTime: Long, now: Long, injectedFlag: Boolean, panelFocused: Boolean): TouchVerdict {
        prune(now)
        if (eventTime in panelDowns) return TouchVerdict.PANEL
        if (!injectedFlagTrusted || injectedFlag) {
            val slot = findSlot(eventTime)
            if (slot != null) {
                slot.used = true
                if (injectedFlag) injectedFlagTrusted = true
                return TouchVerdict.OWN
            }
        }
        if (injectedFlag) return TouchVerdict.OTHER_INJECTED
        deferred += Deferred(eventTime, now, panelFocused)
        return TouchVerdict.DEFERRED
    }

    /**
     * The panel lost window focus. Deferred touches made while it was focused were on another app,
     * unless Tapir let go of the focus itself ([released]: the user sent a message, answered, or
     * pressed Back): then the keys typed just before stay keys and resolve as [TouchVerdict.KEYBOARD].
     */
    fun panelFocusLost(now: Long, released: Boolean = false): TouchVerdict? {
        if (released) return null
        val hit = deferred.filter { it.panelFocused && now - it.receivedAt <= typingWindowMillis }
        if (hit.isEmpty()) return null
        deferred.removeAll(hit.toSet())
        return TouchVerdict.USER
    }

    /** Resolves deferred touches whose wait is over. USER wins over KEYBOARD if both are due. */
    fun resolve(now: Long): TouchVerdict? {
        var result: TouchVerdict? = null
        val it = deferred.iterator()
        while (it.hasNext()) {
            val d = it.next()
            val wait = if (d.panelFocused) typingWindowMillis else panelMatchMillis
            if (now - d.receivedAt < wait) continue
            it.remove()
            val v = if (d.panelFocused) TouchVerdict.KEYBOARD else TouchVerdict.USER
            if (result != TouchVerdict.USER) result = v
        }
        return result
    }

    /** Earliest time [resolve] could return something, or null if nothing is deferred. */
    fun nextResolveAt(): Long? =
        deferred.minOfOrNull { it.receivedAt + if (it.panelFocused) typingWindowMillis else panelMatchMillis }

    val hasDeferred: Boolean get() = deferred.isNotEmpty()
    val gesturesInFlight: Int get() = gestures.count { it.finishedAt == null }

    fun reset() {
        gestures.clear()
        deferred.clear()
        panelDowns.clear()
    }

    private fun findSlot(eventTime: Long): Slot? {
        for (g in gestures) {
            val finished = g.finishedAt
            if (finished != null && eventTime > finished) continue
            val slot = g.slots.firstOrNull { !it.used && eventTime >= it.expectedAt - earlyToleranceMillis && eventTime <= it.expectedAt + lateToleranceMillis }
            if (slot != null) return slot
        }
        return null
    }

    private fun prune(now: Long) {
        gestures.removeAll { g ->
            val finished = g.finishedAt
            if (finished != null) now > finished + graceAfterFinishMillis
            // A gesture whose callback never came: give up once no slot can match any more.
            else now > g.lastExpected + lateToleranceMillis + 60_000
        }
    }
}

enum class TouchVerdict {
    /** One of our dispatched gestures. */
    OWN,
    /** The user touched the screen outside Tapir's panel: pause. */
    USER,
    /** Another accessibility service injected input: pause. */
    OTHER_INJECTED,
    /** On Tapir's panel: never pauses. */
    PANEL,
    /** The user typing on their keyboard into Tapir's panel: never pauses. */
    KEYBOARD,
    /** Not decided yet; the engine calls resolve() at nextResolveAt(). */
    DEFERRED;

    val pauses: Boolean get() = this == USER || this == OTHER_INJECTED
}
