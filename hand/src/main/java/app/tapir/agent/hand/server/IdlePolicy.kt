package app.tapir.agent.hand.server

/**
 * When the hand exits for being idle: no display and no binder call from the host for
 * [timeoutMillis] (0 = never). Pure; the clock is passed in so it is unit-tested on the JVM.
 */
internal object IdlePolicy {
    /** [exitNow] or, if not, when to look again ([recheckInMillis] null = no check needed). */
    data class Decision(val exitNow: Boolean, val recheckInMillis: Long?)

    fun decide(
        nowMillis: Long,
        lastActivityMillis: Long,
        timeoutMillis: Long,
        displayCount: Int,
        callsInFlight: Int = 0,
    ): Decision {
        if (timeoutMillis <= 0) return Decision(exitNow = false, recheckInMillis = null)
        // With a display (or a call still running) the hand is in use; releasing the last display
        // and finishing a call count as activity, so the full timeout runs again from then.
        if (displayCount > 0 || callsInFlight > 0) return Decision(exitNow = false, recheckInMillis = timeoutMillis)
        val idle = (nowMillis - lastActivityMillis).coerceAtLeast(0)
        return if (idle >= timeoutMillis) {
            Decision(exitNow = true, recheckInMillis = null)
        } else {
            Decision(exitNow = false, recheckInMillis = timeoutMillis - idle)
        }
    }
}
