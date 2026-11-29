package app.tapir.agent.pilot

/**
 * "Approve for this task": the user's third answer to a confirmation. For the rest of the task,
 * in the same app, steps that would be asked about run without asking, except:
 *  - money-moving wording ([RiskWords.MONEY]) in the step's intent or stated reason: asked every
 *    time, and the third answer is not offered;
 *  - [ConfirmCause.APP_EXTRA_CONFIRM] (the user set the app to be asked at every tap; that wins)
 *    and [ConfirmCause.CLOSE_ON_PHONE_SCREEN] (another question);
 *  - an unknown app.
 * Kept with the task only (never a setting, never carried to another task). Pure (unit-tested).
 */
internal object TaskApproval {
    enum class Tier(val label: String) {
        /** Can be approved for the task, and is once the user did. */
        COVERABLE("task approval offered"),

        /** Money-moving wording: asked every time. */
        MONEY("money wording"),

        /** Asked every time for another reason (the app's own setting, another question, no app). */
        ALWAYS("task approval not offered"),
    }

    /** Money-moving wording in the texts the wording check reads (the intent and the stated reason). */
    fun moneyWording(intent: String, reason: String): Boolean = RiskWords.MONEY.match(intent, reason) != null

    fun tier(causes: Set<ConfirmCause>, packageName: String?, money: Boolean): Tier = when {
        money -> Tier.MONEY
        packageName == null || ConfirmCause.APP_EXTRA_CONFIRM in causes || ConfirmCause.CLOSE_ON_PHONE_SCREEN in causes -> Tier.ALWAYS
        else -> Tier.COVERABLE
    }

    /** The step runs without asking: it would be asked about, can be covered, and its app was approved for the task. */
    fun covers(approved: Set<String>, causes: Set<ConfirmCause>, packageName: String?, money: Boolean): Boolean =
        causes.isNotEmpty() && tier(causes, packageName, money) == Tier.COVERABLE && packageName in approved

    /** The causes for the log, fixed words only. */
    fun causesLabel(causes: Set<ConfirmCause>): String =
        ConfirmCause.entries.filter { it in causes }.joinToString(", ") { cause ->
            when (cause) {
                ConfirmCause.MODEL_FLAGGED -> "model flagged"
                ConfirmCause.RISKY_WORDING -> "risky wording"
                ConfirmCause.APP_EXTRA_CONFIRM -> "app asks at every tap"
                ConfirmCause.CLOSE_ON_PHONE_SCREEN -> "close on the phone's screen"
            }
        }.ifEmpty { "none" }
}
