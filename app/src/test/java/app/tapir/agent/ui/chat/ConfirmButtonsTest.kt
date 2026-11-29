package app.tapir.agent.ui.chat

import app.tapir.agent.R
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The answers on a held action: Approve (the main one), Approve for this task where offered, Don't. */
class ConfirmButtonsTest {
    private fun choices(c: ChatItem.Confirm) = ConfirmButtons.choices(c, approve = "Approve", task = "For this task", deny = "Don't")

    @Test
    fun theThirdAnswerSitsBetweenTheOtherTwoWhereOffered() {
        val offered = choices(ChatItem.Confirm("k1", "Tap Buy", appLabel = "Shop", offerTask = true))
        assertEquals(listOf("Approve", "For this task", "Don't"), offered.map { it.label })
        assertEquals(listOf(true, false, false), offered.map { it.primary })
        assertEquals(
            listOf(ConfirmAnswer.Approved, ConfirmAnswer.ApprovedForTask, ConfirmAnswer.Denied),
            offered.map { ConfirmButtons.answerOf(it.id) },
        )
        val plain = choices(ChatItem.Confirm("k2", "Tap Pay", appLabel = "Shop"))
        assertEquals(listOf("Approve", "Don't"), plain.map { it.label })
        // Its own words (closing an app on the phone's screen) and never the third answer.
        val closing = choices(ChatItem.Confirm("k3", "Close Chrome there?", approveLabel = "Close and open", denyLabel = "Cancel"))
        assertEquals(listOf("Close and open", "Cancel"), closing.map { it.label })
        assertNull(ConfirmButtons.answerOf("ask:0"))
    }

    @Test
    fun theFoldedCardSaysHowItWasAnswered() {
        assertEquals(R.string.confirm_approved, ConfirmButtons.answeredLabel(ConfirmAnswer.Approved))
        assertEquals(R.string.confirm_approved_task, ConfirmButtons.answeredLabel(ConfirmAnswer.ApprovedForTask))
        assertEquals(R.string.confirm_denied, ConfirmButtons.answeredLabel(ConfirmAnswer.Denied))
    }
}
