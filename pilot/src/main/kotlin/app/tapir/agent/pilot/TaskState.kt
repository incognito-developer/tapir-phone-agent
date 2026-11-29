package app.tapir.agent.pilot

/** The running task's state, mutated only by the loop. [snapshot] is what gets persisted. */
internal class TaskState(
    val request: String,
    val conversation: List<HistoryEntry>,
) {
    var title: String? = null
    var summary: String? = null
    val log = mutableListOf<String>()
    val memo = mutableListOf<String>()
    val additions = mutableListOf<String>()
    var step = 0
    var stepsSinceContinue = 0
    var activeMillis = 0L

    /** Working time across continues (not reset by [resetLimits]); for the task's record. */
    var workedMillis = 0L
    var startedAtMillis = 0L
    var consecutiveFailures = 0
    var budgetTokens = 0L
    var usage = TokenUsage.ZERO
    val allowedOnce = mutableSetOf<String>()
    val deniedApps = mutableSetOf<String>()
    val handOverOffered = mutableSetOf<String>()

    /** Packages the user approved coverable confirmations for, for the rest of this task ([TaskApproval]). */
    val approvedForTask = mutableSetOf<String>()

    /** The task card exists once the first screen action ran. */
    val screenWorkStarted: Boolean get() = title != null

    fun addMemo(facts: List<String>) {
        for (f in facts) if (f !in memo) memo += f
    }

    /** Limits count again from zero (the user chose to continue). */
    fun resetLimits() {
        stepsSinceContinue = 0
        activeMillis = 0
        consecutiveFailures = 0
        budgetTokens = 0
    }

    fun snapshot() = TaskSnapshot(
        request = request,
        title = title,
        conversation = conversation,
        summary = summary,
        log = log.toList(),
        memo = memo.toList(),
        additions = additions.toList(),
        step = step,
        stepsSinceContinue = stepsSinceContinue,
        activeMillis = activeMillis,
        consecutiveFailures = consecutiveFailures,
        budgetTokens = budgetTokens,
        usage = usage,
        allowedOnce = allowedOnce.toSet(),
        deniedApps = deniedApps.toSet(),
        handOverOffered = handOverOffered.toSet(),
        approvedForTask = approvedForTask.toSet(),
        startedAtMillis = startedAtMillis,
        workedMillis = workedMillis,
    )

    companion object {
        fun from(s: TaskSnapshot) = TaskState(s.request, s.conversation).apply {
            title = s.title
            summary = s.summary
            log += s.log
            memo += s.memo
            additions += s.additions
            step = s.step
            stepsSinceContinue = s.stepsSinceContinue
            activeMillis = s.activeMillis
            consecutiveFailures = s.consecutiveFailures
            budgetTokens = s.budgetTokens
            usage = s.usage
            allowedOnce += s.allowedOnce
            deniedApps += s.deniedApps
            handOverOffered += s.handOverOffered
            approvedForTask += s.approvedForTask
            startedAtMillis = s.startedAtMillis
            workedMillis = s.workedMillis
        }
    }
}
