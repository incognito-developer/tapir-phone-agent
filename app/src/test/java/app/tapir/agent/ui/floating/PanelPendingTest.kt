package app.tapir.agent.ui.floating

import app.tapir.agent.ui.chat.ChatItem
import app.tapir.agent.ui.chat.Choice
import app.tapir.agent.ui.chat.ConfirmAnswer
import app.tapir.agent.ui.chat.TaskStep
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the open panel shows below its messages. */
class PanelPendingTest {
    private fun choices(id: String) = ChatItem.Choices(id, listOf(Choice("x:$id", "Pick", primary = true)))

    @Test
    fun nothingWaits() {
        val p = PanelPending.of(listOf(ChatItem.User("u1", "Hi"), ChatItem.Agent("a2", "Hello")))
        assertTrue(p.isEmpty)
    }

    @Test
    fun aChoiceStaysReachableWhenItIsNotTheLastItem() {
        val items = listOf(ChatItem.Agent("a1", "Paused."), choices("c2"), ChatItem.Agent("a3", "More text"), ChatItem.User("u4", "Hm"))
        assertEquals(listOf("c2"), PanelPending.of(items).choices.map { it.id })
    }

    @Test
    fun severalRowsOldestFirstAtMostThree() {
        val items = listOf(choices("c1"), ChatItem.Agent("a2", "x"), choices("c3"), choices("c4"), choices("c5"))
        assertEquals(listOf("c3", "c4", "c5"), PanelPending.of(items).choices.map { it.id })
        assertTrue(PanelPending.of(listOf(ChatItem.Choices("c9", emptyList()))).isEmpty)
    }

    @Test
    fun theNewestOpenConfirmationAndHandOverWhereverTheyAre() {
        val answered = ChatItem.Confirm("k1", "Pay", answer = ConfirmAnswer.Approved)
        val open = ChatItem.Confirm("k2", "Send")
        val done = ChatItem.HandOver("h3", "Your turn", "b", waiting = false)
        val waiting = ChatItem.HandOver("h4", "Your turn", "b", waiting = true)
        val p = PanelPending.of(listOf(answered, open, waiting, ChatItem.Agent("a5", "x"), done))
        assertEquals("k2", p.confirm?.id)
        assertEquals("h4", p.handOver?.id)
        val none = PanelPending.of(listOf(answered, done))
        assertNull(none.confirm)
        assertNull(none.handOver)
    }
}

/** The open panel's scrolling message list. */
class PanelMessagesTest {
    @Test
    fun theNewestTwentyOldestFirst() {
        val items = buildList<ChatItem> {
            add(ChatItem.Task("t0", "Open Maps", emptyList(), running = true))
            repeat(25) { i -> add(if (i % 2 == 0) ChatItem.User("u$i", "q$i") else ChatItem.Agent("a$i", "r$i")) }
            add(ChatItem.Choices("c", listOf(Choice("x", "X"))))
        }
        val shown = panelMessages(items)
        assertEquals(PANEL_MESSAGES, shown.size)
        assertEquals("a5", shown.first().id)
        assertEquals("u24", shown.last().id)
    }

    @Test
    fun likeTheChatScreenButWithoutWhatWaitsBelow() {
        val items = listOf(
            ChatItem.User("u", "Book a table"),
            ChatItem.Task("t", "Book", listOf(TaskStep("Open", true)), running = true),
            ChatItem.Thought("th", "The list is long"),
            ChatItem.Progress("p", "Reading", active = true),
            ChatItem.Confirm("k0", "Pay", answer = ConfirmAnswer.Approved),
            ChatItem.Confirm("k1", "Pay again"),
            ChatItem.HandOver("h0", "Log in", "", waiting = false),
            ChatItem.HandOver("h1", "Log in again", "", waiting = true),
            ChatItem.Choices("c", listOf(Choice("x", "X"))),
            ChatItem.Agent("a", "Done."),
        )
        assertEquals(listOf("u", "t", "th", "k0", "h0", "a"), panelMessages(items).map { it.id })
    }

    @Test
    fun followsTheNewestOnlyNearTheEnd() {
        assertTrue(followsNewest(value = 0, max = 0, slack = 24))
        assertTrue(followsNewest(value = 480, max = 500, slack = 24))
        assertTrue(followsNewest(value = 500, max = 500, slack = 24))
        assertFalse(followsNewest(value = 300, max = 500, slack = 24))
    }

    @Test
    fun theAreaIsShorterInLandscape() {
        assertEquals(0.45f, messageAreaShare(landscape = false))
        assertTrue(messageAreaShare(landscape = true) < messageAreaShare(landscape = false))
    }
}

class CompactMessagesTest {
    @Test
    fun theCompactViewStartsAtTheQuestionAndShowsTheAnswer() {
        val items = listOf(
            ChatItem.User("u1", "play a song"), ChatItem.Agent("a2", "Opening YouTube"),
            ChatItem.Agent("a3", "Which song?"), ChatItem.User("u4", "Yesterday"),
        )
        assertEquals(listOf("a3", "u4"), compactMessages(items, "a3").map { it.id })
        assertEquals(emptyList(), compactMessages(items, null))
        assertEquals(emptyList(), compactMessages(items, "gone"))
    }

    @Test
    fun aPendingConfirmationIsDrawnOnceAndItsAnswerShowsAfter() {
        val pending = listOf(ChatItem.Agent("a1", "x"), ChatItem.Confirm("k2", "Pay 12 EUR"))
        // Pending: only in the answer area, not among the messages.
        assertEquals(emptyList(), compactMessages(pending, "k2"))
        assertTrue(panelMessages(pending).none { it.id == "k2" })
        assertEquals("k2", PanelPending.of(pending).confirm?.id)
        val answered = listOf(ChatItem.Agent("a1", "x"), ChatItem.Confirm("k2", "Pay 12 EUR", answer = ConfirmAnswer.Approved))
        assertEquals(listOf("k2"), compactMessages(answered, "k2").map { it.id })
        assertNull(PanelPending.of(answered).confirm)
    }
}
