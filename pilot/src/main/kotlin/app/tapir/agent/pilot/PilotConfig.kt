package app.tapir.agent.pilot

/**
 * Limits and knobs. Only [ownPackageName] has no default.
 *
 * @param ownPackageName Tapir's package; never opened or acted in.
 * @param stepDelayMillis pause between acting and the next screenshot.
 * @param maxSteps steps before the task pauses (and can be continued); null = no step limit.
 * @param maxActiveMillis working time before the task pauses; time spent waiting for the user
 *   does not count; null = no time limit.
 * @param maxConsecutiveFailures steps in a row in which an action failed or was rejected.
 * @param tokenBudget all tokens of one task ([TokenUsage.total]); null = no budget.
 * @param logBudgetChars when the progress log grows past this, its older lines are summarised.
 * @param keepRecentLogLines lines kept verbatim when summarising.
 * @param historyEntries conversation entries (messages, replies, task summaries) kept for context.
 * @param extraConfirmWords additional risky-action patterns (see [RiskWords]).
 */
data class PilotConfig(
    val ownPackageName: String,
    val stepDelayMillis: Long = 1_000,
    val maxSteps: Int? = null,
    val maxActiveMillis: Long? = null,
    val maxConsecutiveFailures: Int = 5,
    val tokenBudget: Long? = null,
    val maxOutputTokens: Int = 4_096,
    val summaryMaxOutputTokens: Int = 1_024,
    val reasoning: String? = null,
    val logBudgetChars: Int = 6_000,
    val keepRecentLogLines: Int = 10,
    val historyEntries: Int = 20,
    val extraConfirmWords: List<String> = emptyList(),
) {
    init {
        require((maxSteps == null || maxSteps > 0) && (maxActiveMillis == null || maxActiveMillis > 0) && maxConsecutiveFailures > 0 && keepRecentLogLines > 0 && historyEntries >= 0)
    }
}

/** Wall-clock time in milliseconds; tests pass the virtual time of their scheduler. */
fun interface Clock {
    fun nowMillis(): Long

    companion object {
        val SYSTEM = Clock { System.currentTimeMillis() }
    }
}
