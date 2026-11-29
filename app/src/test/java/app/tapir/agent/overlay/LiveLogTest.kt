package app.tapir.agent.overlay

import app.tapir.agent.chat.ChatSession
import app.tapir.agent.overlay.LiveLog.Kind
import app.tapir.agent.ui.chat.ChatItem
import app.tapir.agent.ui.chat.Choice
import app.tapir.agent.ui.chat.ConfirmAnswer
import app.tapir.agent.ui.chat.TaskStep
import app.tapir.agent.ui.floating.PanelPending
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveLogTest {
    private val wait = "Needs your answer. Open the chat."

    private fun texts(lines: List<LiveLog.Line>) = lines.map { it.text }

    private fun task(vararg steps: String, id: String = "t1") =
        ChatItem.Task(id, "Task", steps.map { TaskStep(it, done = false) }, running = true)

    @Test
    fun `what was there when the log started is history`() {
        val log = LiveLog()
        val lines = log.update(listOf(ChatItem.User("u0", "old"), ChatItem.Agent("a0", "old reply")), wait, 0)
        assertEquals(emptyList(), lines)
    }

    @Test
    fun `steps, agent and user lines appear in order, newest last`() {
        val log = LiveLog(cap = 4)
        log.update(emptyList(), wait, 0)
        var items = listOf<ChatItem>(ChatItem.User("u1", "Book a table"))
        log.update(items, wait, 100)
        items = items + task("Opening the app")
        log.update(items, wait, 200)
        items = items.map { if (it is ChatItem.Task) task("Opening the app", "Tapping Reserve") else it } + ChatItem.Agent("a1", "Done.")
        val lines = log.update(items, wait, 300)
        assertEquals(listOf("Book a table", "Opening the app", "Tapping Reserve", "Done."), texts(lines))
        assertEquals(listOf(Kind.USER, Kind.STEP, Kind.STEP, Kind.AGENT), lines.map { it.kind })
    }

    @Test
    fun `the user keeps to the right, the agent to the left, the waiting line to the middle`() {
        val log = LiveLog(cap = 4)
        log.update(emptyList(), wait, 0)
        val items = listOf(ChatItem.User("u1", "Book a table"), task("Opening the app"), ChatItem.Agent("a1", "Done."), ChatItem.Confirm("k1", "Pay"))
        val lines = log.update(items, wait, 100)
        assertEquals(
            listOf(LiveLog.Side.END, LiveLog.Side.START, LiveLog.Side.START, LiveLog.Side.CENTER),
            lines.map { it.side },
        )
    }

    @Test
    fun `only steps are drawn behind the step mark`() {
        val log = LiveLog(cap = 4)
        log.update(emptyList(), wait, 0)
        val items = listOf(ChatItem.User("u1", "Book a table"), task("Opening the app"), ChatItem.Agent("a1", "Done."), ChatItem.Confirm("k1", "Pay"))
        val lines = log.update(items, wait, 100)
        assertEquals(listOf("Book a table", "\u25B8 Opening the app", "Done.", wait), lines.map { it.shownText })
        assertEquals(listOf("Book a table", "Opening the app", "Done.", wait), texts(lines))
    }

    @Test
    fun `an entry makes one line only, however often the items repeat`() {
        val log = LiveLog()
        log.update(emptyList(), wait, 0)
        val items = listOf(task("Step one"))
        log.update(items, wait, 10)
        log.update(items, wait, 20)
        // The step marked done is the same step.
        val lines = log.update(listOf(ChatItem.Task("t1", "Task", listOf(TaskStep("Step one", done = true)), running = false)), wait, 30)
        assertEquals(listOf("Step one"), texts(lines))
    }

    @Test
    fun `at most three lines by default, the newest`() {
        val log = LiveLog()
        log.update(emptyList(), wait, 0)
        val items = ArrayList<ChatItem>()
        for (i in 1..6) {
            items += ChatItem.Agent("a$i", "line $i")
            log.update(items, wait, i * 10L)
        }
        assertEquals(listOf("line 4", "line 5", "line 6"), texts(log.visible(70)))
        assertEquals(3, LiveLog.CAP)
    }

    @Test
    fun `a larger cap keeps more lines, the newest`() {
        val log = LiveLog(cap = 4)
        log.update(emptyList(), wait, 0)
        val items = ArrayList<ChatItem>()
        for (i in 1..6) {
            items += ChatItem.Agent("a$i", "line $i")
            log.update(items, wait, i * 10L)
        }
        assertEquals(listOf("line 3", "line 4", "line 5", "line 6"), texts(log.visible(70)))
    }

    @Test
    fun `lines fade after six seconds and are gone soon after`() {
        val log = LiveLog()
        log.update(emptyList(), wait, 0)
        val line = log.update(listOf(ChatItem.Agent("a1", "hello")), wait, 1_000).single()
        assertFalse(log.fading(line, 6_999))
        assertTrue(log.fading(line, 7_000))
        assertEquals(listOf("hello"), texts(log.visible(7_599)))
        assertEquals(emptyList(), log.visible(7_600))
        assertEquals(7_000, log.nextChange(1_000))
        assertEquals(7_600, log.nextChange(7_000))
        assertNull(log.nextChange(7_600))
    }

    @Test
    fun `the waiting line stays until answered and stays among the four`() {
        val log = LiveLog(cap = 4)
        log.update(emptyList(), wait, 0)
        val confirm = ChatItem.Confirm("c1", "Pay 12 EUR")
        var items = listOf<ChatItem>(confirm)
        val lines = log.update(items, wait, 100)
        assertEquals(listOf(wait), texts(lines))
        assertFalse(log.fading(lines.single(), 60_000))
        assertNull(log.nextChange(100))
        // Four newer lines: the waiting line is still shown, with the three newest, and stays at
        // the bottom, next to the capsule.
        for (i in 1..4) {
            items = items + ChatItem.Agent("a$i", "line $i")
            log.update(items, wait, 100L + i)
        }
        assertEquals(listOf("line 2", "line 3", "line 4", wait), texts(log.visible(200)))
        assertEquals(listOf(wait), texts(log.visible(60_000)))
        // Answered: gone.
        items = items.map { if (it is ChatItem.Confirm) it.copy(answer = ConfirmAnswer.Approved) else it }
        assertEquals(emptyList(), log.update(items, wait, 60_001))
    }

    @Test
    fun `choices and hand-overs wait, the stop and hand-back buttons do not`() {
        assertTrue(waitingForUser(listOf(ChatItem.Choices("c5", listOf(Choice("ask:0", "Yes"))))))
        assertTrue(waitingForUser(listOf(ChatItem.HandOver("h1", "Your turn", "Log in", waiting = true))))
        assertFalse(waitingForUser(listOf(ChatItem.HandOver("h1", "Your turn", "Log in", waiting = false))))
        assertFalse(waitingForUser(listOf(ChatItem.Choices(ChatSession.STOP_ITEM, listOf(Choice(ChatSession.SYS_STOP, "Stop"))))))
        assertFalse(waitingForUser(listOf(ChatItem.Choices(ChatSession.HAND_BACK_ITEM, listOf(Choice(ChatSession.SYS_HAND_BACK, "Give back"))))))
        assertFalse(waitingForUser(listOf(ChatItem.Agent("a", "hi"))))
    }

    // The waiting line and the panel use one definition: the line shows exactly when the panel
    // offers something to answer, last item or not.

    @Test
    fun `nothing pending, no waiting line`() {
        val items = listOf(ChatItem.User("u1", "Open Maps"), ChatItem.Agent("a2", "Done."))
        assertFalse(waitingForUser(items))
        assertTrue(PanelPending.of(floatingItems(items)).isEmpty)
    }

    @Test
    fun `an old answered choice does not count`() {
        // An answered choice leaves the conversation (ChatSession.choose); what is left is history.
        val log = LiveLog()
        log.update(emptyList(), wait, 0)
        val asked = listOf(ChatItem.Agent("a1", "Which one?"), ChatItem.Choices("q2", listOf(Choice("ask:0", "This"))))
        assertEquals(wait, log.update(asked, wait, 10).last().text)
        val answered = listOf(asked[0], ChatItem.User("u3", "This"), ChatItem.Agent("a4", "OK"))
        assertFalse(waitingForUser(answered))
        assertTrue(log.update(answered, wait, 20).none { it.kind == Kind.WAITING })
        // An answered confirmation stays, folded: it does not count either.
        assertFalse(waitingForUser(listOf(ChatItem.Confirm("k5", "Pay", answer = ConfirmAnswer.Denied), ChatItem.Agent("a6", "x"))))
    }

    @Test
    fun `a pending choice followed by a message still counts, and the panel shows it`() {
        val pause = ChatItem.Choices("c2", listOf(Choice(ChatSession.SYS_CONTINUE, "Continue", primary = true), Choice(ChatSession.SYS_STOP, "Stop")))
        val stop = ChatItem.Choices(ChatSession.STOP_ITEM, listOf(Choice(ChatSession.SYS_STOP, "Stop")))
        val items = listOf(ChatItem.Agent("a1", "Paused."), pause, ChatItem.Agent("a3", "More"), stop)
        assertTrue(waitingForUser(items))
        assertEquals(listOf("c2"), PanelPending.of(floatingItems(items)).choices.map { it.id })
    }

    @Test
    fun `a pending confirmation and a waiting hand-over count wherever they are`() {
        val stop = ChatItem.Choices(ChatSession.STOP_ITEM, listOf(Choice(ChatSession.SYS_STOP, "Stop")))
        val confirm = listOf(ChatItem.Confirm("k1", "Pay 12 EUR"), ChatItem.Agent("a2", "x"), stop)
        assertTrue(waitingForUser(confirm))
        assertEquals("k1", PanelPending.of(floatingItems(confirm)).confirm?.id)
        val handOver = listOf(ChatItem.HandOver("h1", "Your turn", "Log in", waiting = true), ChatItem.Agent("a2", "x"), stop)
        assertTrue(waitingForUser(handOver))
        assertEquals("h1", PanelPending.of(floatingItems(handOver)).handOver?.id)
    }

    @Test
    fun `a new question after an answer gets a new waiting line`() {
        val log = LiveLog()
        log.update(emptyList(), wait, 0)
        val first = log.update(listOf(ChatItem.Choices("c1", listOf(Choice("ask:0", "Yes")))), wait, 10).single()
        log.update(emptyList(), wait, 20)
        val second = log.update(listOf(ChatItem.Choices("c2", listOf(Choice("ask:0", "Yes")))), wait, 30).single()
        assertTrue(first.key != second.key)
        assertEquals(30, second.shownAt)
    }

    @Test
    fun `a whole conversation loaded at once makes no lines`() {
        val log = LiveLog()
        log.update(emptyList(), wait, 0)
        val loaded = (1..10).map { ChatItem.Agent("x$it", "old $it") }
        assertEquals(emptyList(), log.update(loaded, wait, 10))
        assertEquals(listOf("new"), texts(log.update(loaded + ChatItem.User("u", "new"), wait, 20)))
    }

    @Test
    fun `thoughts and blank texts make no lines`() {
        val log = LiveLog()
        log.update(emptyList(), wait, 0)
        val lines = log.update(listOf(ChatItem.Thought("th1", "thinking"), ChatItem.Agent("a1", "  "), task(" ")), wait, 10)
        assertEquals(emptyList(), lines)
    }

    @Test
    fun `a stopped capsule's status stays in the middle, follows its text and goes with it`() {
        val log = LiveLog()
        log.update(emptyList(), wait, 0)
        val items = listOf(ChatItem.User("u1", "go"), ChatItem.Agent("a1", "On it"))
        val first = log.update(items, wait, 10, status = "Paused because you touched the screen").single { it.kind == Kind.STATUS }
        assertEquals(LiveLog.Side.CENTER, first.side)
        assertTrue(first.sticky)
        // Long after the others have gone it is still there, and nothing wakes up for it.
        assertEquals(listOf(first), log.visible(60_000))
        assertNull(log.nextChange(60_000))
        val changed = log.update(items, wait, 60_010, status = "Paused because you opened Tapir").single()
        assertEquals(first.key, changed.key)
        assertEquals("Paused because you opened Tapir", changed.text)
        assertEquals(emptyList(), log.update(items, wait, 60_020, status = null))
    }

    @Test
    fun `the status and waiting lines win over older lines within the cap`() {
        val log = LiveLog()
        log.update(emptyList(), wait, 0)
        val items = listOf(
            ChatItem.Agent("a1", "one"), ChatItem.Agent("a2", "two"), ChatItem.Agent("a3", "three"),
            ChatItem.Choices("c1", listOf(Choice(ChatSession.SYS_CONTINUE, "Continue"))),
        )
        val lines = log.update(items, wait, 10, status = "Paused")
        assertEquals(listOf("three", wait, "Paused"), texts(lines))
    }

    @Test
    fun `a question stays with the waiting line until it is answered, then fades`() {
        val log = LiveLog()
        log.update(emptyList(), wait, 0)
        val asked = listOf(ChatItem.Agent("a1", "Which address?"))
        val lines = log.update(asked, wait, 10, waiting = true, question = true)
        assertEquals(listOf("Which address?", wait), texts(lines))
        assertTrue(lines.first().pinned)
        // Long after a line would have gone, both are still there, and nothing is due.
        assertEquals(listOf("Which address?", wait), texts(log.visible(60_000)))
        assertNull(log.nextChange(60_000))
        // Answered: the waiting line goes, the question fades out from now.
        val answered = asked + ChatItem.User("u2", "Home")
        val after = log.update(answered, wait, 60_010, waiting = false, question = false)
        val q = after.single { it.key == "a:a1" }
        assertFalse(q.pinned)
        assertTrue(log.fading(q, 60_010))
        assertEquals(listOf("Home"), texts(log.visible(60_010 + LiveLog.FADE_MILLIS)))
    }

    @Test
    fun `the question and the waiting line win over newer lines within the cap`() {
        val log = LiveLog()
        log.update(emptyList(), wait, 0)
        val asked = listOf(ChatItem.Agent("a1", "Which address?"))
        log.update(asked, wait, 10, waiting = true, question = true)
        val more = asked + listOf(ChatItem.User("u2", "one"), ChatItem.User("u3", "two"), ChatItem.User("u4", "three"))
        assertEquals(listOf("Which address?", "three", wait), texts(log.update(more, wait, 20, waiting = true, question = true)))
    }

    @Test
    fun `a question asked before the log started is brought into view`() {
        val log = LiveLog()
        val asked = listOf(ChatItem.Agent("a1", "Which address?"))
        assertEquals(listOf("Which address?", wait), texts(log.update(asked, wait, 0, waiting = true, question = true)))
    }

    private val yourTurn = "Your turn. Tap \"I'm done\" when you have finished."

    private fun handOver(waiting: Boolean = true, reason: String? = "This looks like a sign-in, password or code step.") =
        ChatItem.HandOver("h1", "Your turn", "Please do this part yourself.", waiting, reason)

    @Test
    fun `a waiting hand-over keeps its reason above its own waiting line until it ends, then fades`() {
        val log = LiveLog()
        log.update(listOf(task("Opening the app")), wait, 0)
        val items = listOf(task("Opening the app", "Tapping Sign in"), handOver())
        val lines = log.update(items, yourTurn, 10, waiting = true)
        assertEquals(listOf("Tapping Sign in", "This looks like a sign-in, password or code step.", yourTurn), texts(lines))
        val reason = lines[1]
        assertEquals(Kind.HAND_OVER, reason.kind)
        assertEquals(LiveLog.Side.CENTER, reason.side)
        assertEquals(3, reason.maxLines)
        assertTrue(reason.pinned)
        // Long after: the step went, the reason and the waiting line stay, nothing is due.
        assertEquals(listOf(reason.text, yourTurn), texts(log.visible(60_000)))
        assertNull(log.nextChange(60_000))
        // Done: the waiting line goes, the reason fades out from now.
        val done = listOf(task("Opening the app", "Tapping Sign in"), handOver(waiting = false))
        val after = log.update(done, yourTurn, 60_010, waiting = false)
        val r = after.single { it.key == "h:h1" }
        assertFalse(r.pinned)
        assertTrue(log.fading(r, 60_010))
        assertEquals(emptyList(), texts(log.visible(60_010 + LiveLog.FADE_MILLIS)))
    }

    @Test
    fun `a hand-over's reason and waiting line win over older lines within the cap`() {
        val log = LiveLog()
        log.update(emptyList(), wait, 0)
        val items = listOf(ChatItem.Agent("a1", "one"), ChatItem.Agent("a2", "two"), ChatItem.Agent("a3", "three"), handOver())
        assertEquals(listOf("three", "This looks like a sign-in, password or code step.", yourTurn), texts(log.update(items, yourTurn, 10, waiting = true)))
        // And over newer ones: what the user types meanwhile goes above them.
        val more = items + listOf(ChatItem.User("u4", "four"), ChatItem.User("u5", "five"))
        assertEquals(listOf("five", "This looks like a sign-in, password or code step.", yourTurn), texts(log.update(more, yourTurn, 20, waiting = true)))
    }

    @Test
    fun `a hand-over that started before the log is brought into view`() {
        val log = LiveLog()
        assertEquals(listOf("This looks like a sign-in, password or code step.", yourTurn), texts(log.update(listOf(handOver()), yourTurn, 0, waiting = true)))
    }

    @Test
    fun `a hand-over without a reason has its waiting line only`() {
        val log = LiveLog()
        log.update(emptyList(), wait, 0)
        assertEquals(listOf(yourTurn), texts(log.update(listOf(handOver(reason = " ")), yourTurn, 10, waiting = true)))
        assertEquals(listOf(yourTurn), texts(log.update(listOf(handOver(reason = null)), yourTurn, 20, waiting = true)))
    }

    @Test
    fun `the waiting line follows its text`() {
        val log = LiveLog()
        log.update(emptyList(), wait, 0)
        log.update(listOf(ChatItem.Confirm("k1", "Pay")), wait, 10, waiting = true)
        val lines = log.update(listOf(ChatItem.Confirm("k1", "Pay"), handOver()), yourTurn, 20, waiting = true)
        assertEquals(yourTurn, lines.single { it.kind == Kind.WAITING }.text)
        assertEquals(1, lines.count { it.kind == Kind.WAITING })
    }
}
