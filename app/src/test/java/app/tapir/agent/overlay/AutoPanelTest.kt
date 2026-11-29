package app.tapir.agent.overlay

import app.tapir.agent.chat.ChatSession
import app.tapir.agent.direct.OverlayMode
import app.tapir.agent.direct.OverlayMode.CAPSULE
import app.tapir.agent.direct.OverlayMode.CHAT
import app.tapir.agent.overlay.AutoPanel.Act
import app.tapir.agent.pilot.PauseReason
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.WaitReason
import app.tapir.agent.ui.chat.ChatItem
import app.tapir.agent.ui.chat.Choice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutoPanelTest {
    private val question = AutoPanel.Wait("q:a1:", opens = true)
    private val next = AutoPanel.Wait("q:a3:", opens = true)

    /** The host: applies what [AutoPanel] decides and tells it about the mode. */
    private class Host(val auto: AutoPanel = AutoPanel(), var mode: OverlayMode = CAPSULE) {
        fun wait(w: AutoPanel.Wait?, shown: Boolean = true): Act = auto.onWait(w, mode, shown).also { if (it == Act.OPEN) set(CHAT) }
        fun due(typing: Boolean = false): Act = auto.onCloseDue(mode, typing).also { if (it == Act.CLOSE) set(CAPSULE) }
        fun set(m: OverlayMode) {
            mode = m
            auto.onMode(m)
        }
    }

    @Test
    fun opensForAQuestionAndClosesAfterTheAnswerShowed() {
        val h = Host()
        assertEquals(Act.OPEN, h.wait(question))
        assertTrue(h.auto.openedByItself)
        assertEquals(Act.LEAVE, h.wait(question), "the same wait again")
        h.auto.onUserSent(answer = true)
        assertEquals(Act.CLOSE_LATER, h.wait(null))
        assertEquals(Act.CLOSE, h.due())
        assertEquals(CAPSULE, h.mode)
        assertFalse(h.auto.openedByItself)
    }

    @Test
    fun notForAHandOverNorWhenTheUserOpenedThePanel() {
        val h = Host()
        assertEquals(Act.LEAVE, h.wait(AutoPanel.Wait("h:h1", opens = false)))
        assertEquals(CAPSULE, h.mode)
        h.wait(null)
        h.set(CHAT) // the user's own tap
        assertEquals(Act.LEAVE, h.wait(question))
        assertEquals(Act.LEAVE, h.wait(null), "the user's panel stays open")
        assertEquals(CHAT, h.mode)
    }

    @Test
    fun staysOpenOnceTheUserScrolledOrSaidSomethingElseOrIsTyping() {
        for (doing in listOf<(Host) -> Unit>({ it.auto.onUserScrolled() }, { it.auto.onUserSent(answer = false) })) {
            val h = Host()
            h.wait(question)
            doing(h)
            assertEquals(Act.LEAVE, h.wait(null))
            assertEquals(CHAT, h.mode)
        }
        val h = Host()
        h.wait(question)
        assertEquals(Act.CLOSE_LATER, h.wait(null))
        assertEquals(Act.LEAVE, h.due(typing = true))
        assertEquals(CHAT, h.mode)
    }

    @Test
    fun collapsedDuringTheWaitIsNotOpenedAgainForIt() {
        val h = Host()
        h.wait(question)
        h.set(CAPSULE) // the user's collapse
        assertEquals(Act.LEAVE, h.wait(question))
        assertEquals(Act.LEAVE, h.wait(null))
        // A question asked again later is a new one.
        assertEquals(Act.OPEN, h.wait(next))
    }

    @Test
    fun aNewWaitWhileStillOpenKeepsItOpenAndMarked() {
        val h = Host()
        h.wait(question)
        assertEquals(Act.CLOSE_LATER, h.wait(null))
        assertEquals(Act.LEAVE, h.wait(next), "already open")
        assertTrue(h.auto.openedByItself)
        assertEquals(Act.LEAVE, h.due(), "the close planned for the first wait does not apply")
        assertEquals(CHAT, h.mode)
        assertEquals(Act.CLOSE_LATER, h.wait(null))
        assertEquals(Act.CLOSE, h.due())
    }

    @Test
    fun whileTapirIsInFrontItWaitsForTheOverlayToShowAgain() {
        val h = Host()
        assertEquals(Act.LEAVE, h.wait(question, shown = false))
        assertEquals(Act.OPEN, h.wait(question, shown = true))
    }

    @Test
    fun theWaitsKeyFollowsWhatIsAsked() {
        val asking = PilotState.WaitingForUser(WaitReason.QUESTION)
        val q1 = AutoPanel.of(listOf(ChatItem.Agent("a1", "Which one?")), asking)!!
        assertTrue(q1.opens)
        val q2 = AutoPanel.of(listOf(ChatItem.Agent("a1", "Which one?"), ChatItem.User("u2", "x"), ChatItem.Agent("a3", "And now?")), asking)!!
        assertNotEquals(q1.key, q2.key)
        val confirm = AutoPanel.of(listOf(ChatItem.Confirm("k1", "Pay")), PilotState.WaitingForUser(WaitReason.CONFIRMATION))!!
        assertTrue(confirm.opens)
        assertTrue(AutoPanel.of(emptyList(), PilotState.WaitingForUser(WaitReason.APP_ACCESS))!!.opens)
        assertFalse(AutoPanel.of(listOf(ChatItem.HandOver("h1", "Log in", "", waiting = true)), PilotState.WaitingForUser(WaitReason.HAND_OVER))!!.opens)
        // The user's touch and a paused task's go-ahead are not waits it opens for.
        assertNull(AutoPanel.of(emptyList(), PilotState.WaitingForUser(WaitReason.USER_IN_CONTROL)))
        val pause = ChatItem.Choices("c1", listOf(Choice(ChatSession.SYS_CONTINUE, "Continue")))
        assertNull(AutoPanel.of(listOf(pause), PilotState.Paused(PauseReason.StepLimit)))
        assertNull(AutoPanel.of(emptyList(), PilotState.Working(2, null)))
    }

    @Test
    fun anAutoOpenedPanelIsCompactUntilTheUserExpandsIt() {
        val h = Host()
        h.wait(AutoPanel.Wait("q:a1:", opens = true, anchor = "a1"))
        assertTrue(h.auto.compact)
        assertEquals("a1", h.auto.compactFrom)
        // A new wait while still open: the compact view moves on to it.
        h.wait(null)
        h.wait(AutoPanel.Wait("c:k2", opens = true, anchor = "k2"))
        assertEquals("k2", h.auto.compactFrom)
        h.auto.onUserExpanded()
        assertFalse(h.auto.compact)
        assertNull(h.auto.compactFrom)
        // Expanding shows the user wants it open: no closing by itself.
        assertEquals(Act.LEAVE, h.wait(null))
        assertEquals(CHAT, h.mode)
        // Collapsed and opened again for a new wait: compact again.
        h.set(CAPSULE)
        h.wait(AutoPanel.Wait("q:a3:", opens = true, anchor = "a3"))
        assertTrue(h.auto.compact)
    }

    @Test
    fun aPanelTheUserOpenedIsNeverCompact() {
        val h = Host()
        h.set(CHAT)
        h.wait(AutoPanel.Wait("q:a1:", opens = true, anchor = "a1"))
        assertFalse(h.auto.compact)
    }

    @Test
    fun theWaitsAnchorIsTheQuestionOrTheConfirmation() {
        val asking = PilotState.WaitingForUser(WaitReason.QUESTION)
        assertEquals("a1", AutoPanel.of(listOf(ChatItem.User("u0", "go"), ChatItem.Agent("a1", "Which one?")), asking)!!.anchor)
        assertEquals("k1", AutoPanel.of(listOf(ChatItem.Agent("a0", "x"), ChatItem.Confirm("k1", "Pay")), PilotState.WaitingForUser(WaitReason.CONFIRMATION))!!.anchor)
    }
}
