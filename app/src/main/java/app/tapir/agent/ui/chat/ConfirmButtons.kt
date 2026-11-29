package app.tapir.agent.ui.chat

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.tapir.agent.R

/**
 * The answers on a held action, wherever it is shown (the chat's card, the floating panel):
 * Approve (the main one), Approve for this task where it is offered, Don't. Pure (unit-tested).
 */
internal object ConfirmButtons {
    const val APPROVE = "confirm:approve"
    const val TASK = "confirm:task"
    const val DENY = "confirm:deny"

    fun choices(confirm: ChatItem.Confirm, approve: String, task: String, deny: String): List<Choice> = buildList {
        add(Choice(APPROVE, confirm.approveLabel ?: approve, primary = true))
        if (confirm.offerTask) add(Choice(TASK, task))
        add(Choice(DENY, confirm.denyLabel ?: deny))
    }

    fun answerOf(choiceId: String): ConfirmAnswer? = when (choiceId) {
        APPROVE -> ConfirmAnswer.Approved
        TASK -> ConfirmAnswer.ApprovedForTask
        DENY -> ConfirmAnswer.Denied
        else -> null
    }

    /** The folded card's label once answered. */
    @StringRes
    fun answeredLabel(answer: ConfirmAnswer): Int = when (answer) {
        ConfirmAnswer.Approved -> R.string.confirm_approved
        ConfirmAnswer.ApprovedForTask -> R.string.confirm_approved_task
        ConfirmAnswer.Denied -> R.string.confirm_denied
    }
}

/** The answers as buttons that wrap by width, as the other choices do. */
@Composable
internal fun ConfirmAnswerButtons(confirm: ChatItem.Confirm, onAnswer: (ConfirmAnswer) -> Unit, modifier: Modifier = Modifier, gap: Dp = 10.dp) {
    val choices = ConfirmButtons.choices(
        confirm,
        approve = stringResource(R.string.confirm_approve),
        task = stringResource(R.string.confirm_approve_task),
        deny = stringResource(R.string.confirm_deny),
    )
    ChoiceButtons(choices, { id -> ConfirmButtons.answerOf(id)?.let(onAnswer) }, modifier, gap = gap)
}
