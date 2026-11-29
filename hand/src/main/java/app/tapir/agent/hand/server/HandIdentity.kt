package app.tapir.agent.hand.server

import android.os.Binder

/**
 * Calling identity inside the hand process.
 *
 * On a binder thread that is serving the host's call, Binder.getCallingUid() is the host's uid,
 * also for calls into framework objects that live in this process (they are not transactions, so
 * the identity is not replaced). Some of those objects record that uid: UiAutomationConnection.connect()
 * stores it as the connection's owner and later refuses disconnect() from anyone else ("Calling from
 * not trusted UID!", seen on One UI 8 when the idle timer, running as shell, tried to disconnect).
 *
 * Rule: everything the hand does for a call runs as the hand itself. HandService.onTransact clears
 * the identity for the whole dispatch right after the caller check; [asSelf] is used in addition
 * wherever an object is created or torn down that may be reached from other threads (UiAutomation),
 * so that rule never depends on which thread got there first. Calls that leave this process carry
 * the process uid (shell) regardless; this only concerns in-process checks.
 */
internal object HandIdentity {
    inline fun <T> asSelf(block: () -> T): T {
        val token = Binder.clearCallingIdentity()
        try {
            return block()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }
}

/**
 * Bounded wait for accessibility window tracking to come up for a display. Pure (clock, sleep and
 * probe are passed in) so it can be tested on the JVM.
 *
 * Why: right after a fresh UiAutomation connect, FLAG_RETRIEVE_INTERACTIVE_WINDOWS starts window
 * tracking asynchronously and the client caches the first (empty) window list; the first read on
 * the phone came 20 ms after connect and saw no window although the platform tracked it.
 */
internal object WindowSettle {
    data class Result(val found: Boolean, val tries: Int, val waitedMillis: Long) {
        override fun toString() = "found=$found tries=$tries waitedMs=$waitedMillis"
    }

    /**
     * Probes once, and while [probe] is false and less than [maxMillis] has passed: sleeps
     * [stepMillis] (never past the deadline), runs [between] (clears the cache), probes again.
     */
    fun poll(
        maxMillis: Long,
        stepMillis: Long,
        now: () -> Long,
        sleep: (Long) -> Unit,
        between: () -> Unit,
        probe: () -> Boolean,
    ): Result {
        require(maxMillis >= 0 && stepMillis > 0)
        val start = now()
        var tries = 0
        while (true) {
            tries++
            if (probe()) return Result(true, tries, now() - start)
            val elapsed = now() - start
            if (elapsed >= maxMillis) return Result(false, tries, elapsed)
            sleep(minOf(stepMillis, maxMillis - elapsed))
            between()
        }
    }
}
