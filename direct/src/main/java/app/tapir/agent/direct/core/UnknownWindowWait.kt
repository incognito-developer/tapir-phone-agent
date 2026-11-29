package app.tapir.agent.direct.core

/**
 * A window without a root node usually is a window in transition: an app's window that is being
 * opened, moved to the back or animated away (Tapir's own activity right after a session opens
 * is the common case), whose content the framework does not hand out yet. The screen check
 * refuses such a window ([Refusal.UnknownWindow], fail closed); this asks again a few times over
 * about [WAITS_MILLIS] before that refusal counts. Nothing is read or done in between: every
 * try is a whole new check, and only an answer other than [Refusal.UnknownWindow] (allowed, or
 * any other refusal) ends the wait early. Other refusals are never retried. Pure; the caller
 * supplies the clock.
 */
object UnknownWindowWait {
    /** Pauses between tries: 7 tries over 1.8 s, denser at first (transitions are short). */
    val WAITS_MILLIS: List<Long> = listOf(100L, 200L, 300L, 400L, 400L, 400L)

    class Outcome<T>(val value: T, val refusal: Refusal?, val tries: Int)

    /**
     * [attempt] reads the windows and checks them. [mayRetry]: false stops waiting (e.g. the
     * session was paused or stopped meanwhile); the last answer is returned as it is.
     * [onUnknown] is told about the first and, if it is still unknown, the last unknown answer.
     */
    suspend fun <T> run(
        attempt: () -> Pair<T, Refusal?>,
        wait: suspend (Long) -> Unit,
        mayRetry: () -> Boolean = { true },
        waits: List<Long> = WAITS_MILLIS,
        onUnknown: (tries: Int, value: T) -> Unit = { _, _ -> },
    ): Outcome<T> {
        var tries = 1
        var (value, refusal) = attempt()
        if (refusal != Refusal.UnknownWindow) return Outcome(value, refusal, tries)
        onUnknown(tries, value)
        for (pause in waits) {
            if (!mayRetry()) break
            wait(pause)
            if (!mayRetry()) break
            tries++
            val next = attempt()
            value = next.first
            refusal = next.second
            if (refusal != Refusal.UnknownWindow) return Outcome(value, refusal, tries)
        }
        if (tries > 1) onUnknown(tries, value)
        return Outcome(value, refusal, tries)
    }

    /**
     * Shapes of the windows that have no root (so no package): kind, layer, bounds, flags and
     * whether there is a title. Never the title itself.
     */
    fun rootless(windows: List<WindowFacts>): List<String> =
        windows.filter { it.packageName == null }.sortedByDescending { it.layer }.map { w ->
            "#${w.id} ${w.kind} layer=${w.layer} bounds=${w.bounds} active=${w.active} focused=${w.focused} title=${w.title != null}"
        }
}
