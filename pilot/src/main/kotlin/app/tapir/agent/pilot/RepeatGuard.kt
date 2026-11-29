package app.tapir.agent.pilot

import java.security.MessageDigest

/**
 * Notices the model choosing the same action(s) at the same place again while the screenshot is
 * byte-identical to the one it chose them on last time (so the last attempt changed nothing).
 * The first repeat is skipped with a warning, the next one stops the task. `wait` never counts.
 */
internal class RepeatGuard {
    enum class Verdict { OK, SKIP_AND_WARN, STOP }

    private var last: List<Action> = emptyList()
    private var lastHash: String? = null
    private var strikes = 0

    /** [actions] about to run, chosen on a screen whose content hash is [screenHash]. */
    fun check(actions: List<Action>, screenHash: String?): Verdict {
        val countable = screenHash != null && actions.isNotEmpty() &&
            actions.all { it is Action.Screen && it !is Action.Wait }
        val same = countable && screenHash == lastHash && last.size == actions.size &&
            last.zip(actions).all { (a, b) -> a.sameAs(b) }
        last = if (countable) actions else emptyList()
        lastHash = if (countable) screenHash else null
        if (!same) {
            strikes = 0
            return Verdict.OK
        }
        strikes++
        return if (strikes == 1) Verdict.SKIP_AND_WARN else Verdict.STOP
    }

    fun reset() {
        last = emptyList()
        lastHash = null
        strikes = 0
    }

    companion object {
        fun hash(shot: Screenshot): String =
            MessageDigest.getInstance("SHA-256").digest(shot.bytes).joinToString("") { "%02x".format(it) }
    }
}
