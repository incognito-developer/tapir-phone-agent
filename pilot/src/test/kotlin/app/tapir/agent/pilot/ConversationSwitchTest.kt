package app.tapir.agent.pilot

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [Pilot.switchConversation]: the model's context and the saved task follow the store. */
class ConversationSwitchTest {

    private fun storeWith(vararg lines: Pair<HistoryEntry.Kind, String>) = FakeStore().apply {
        conversationText = SavedConversation.encode(lines.map { HistoryEntry(it.first, it.second) })
    }

    @Test
    fun theModelSeesOnlyTheConversationSwitchedTo() = runTest {
        val h = Harness(this)
        h.brain.thenActions(replyCall("Hello"))
        h.pilot.send("hi from the first")
        h.settle()
        val other = storeWith(HistoryEntry.Kind.USER to "about trains", HistoryEntry.Kind.AGENT to "Trains it is")
        h.pilot.switchConversation(other)
        h.brain.thenActions(replyCall("ok"))
        h.pilot.send("and now?")
        h.settle()
        val text = h.brain.steps.last().text
        assertTrue("User: about trains\nTapir: Trains it is" in text, text)
        assertTrue("hi from the first" !in text)
        // What follows is kept in the new store; the old one keeps its own.
        assertTrue("and now?" in other.conversationText!!)
        assertTrue("and now?" !in h.store.conversationText!!)
    }

    @Test
    fun anEmptyStoreStartsWithNoMemory() = runTest {
        val h = Harness(this)
        h.brain.thenActions(replyCall("Hello"))
        h.pilot.send("remember me")
        h.settle()
        h.pilot.switchConversation(FakeStore())
        h.brain.thenActions(replyCall("ok"))
        h.pilot.send("who am I?")
        h.settle()
        assertTrue("# Earlier conversation" !in h.brain.steps.last().text)
    }

    @Test
    fun aTaskSavedInTheOtherConversationWaitsPausedAndContinuesThere() = runTest {
        val before = Harness(this)
        before.brain.thenActions(openApp("Maps")).then { awaitCancellation() }
        before.pilot.send("find coffee")
        before.settle()
        val saved = before.store // holds the interrupted task

        val h = Harness(this)
        h.pilot.switchConversation(saved)
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.Interrupted), h.pilot.state.value)
        assertEquals(listOf<PauseReason>(PauseReason.Interrupted), h.ui.paused)
        h.brain.thenActions(finishCall("Found it"))
        h.pilot.continueTask()
        h.settle()
        assertTrue("find coffee" in h.brain.steps.single().text)
        assertNull(saved.saved, "the task ended in its own conversation")
        assertTrue("Done. Found it" in saved.conversationText!!)
        assertNull(h.store.saved)
        assertNull(h.store.conversationText, "nothing written to the conversation left")
    }

    @Test
    fun aStopBeforeTheSwitchEndsTheTaskInTheOldConversation() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).then { awaitCancellation() }
        h.pilot.send("find coffee")
        h.settle()
        val next = FakeStore()
        h.pilot.stop()
        h.pilot.switchConversation(next)
        h.settle()
        assertEquals(PilotState.Idle, h.pilot.state.value)
        assertEquals(listOf(TaskOutcome.STOPPED), h.ended.map { it.outcome })
        assertNull(h.store.saved)
        assertTrue("Stopped by the user" in h.store.conversationText!!)
        assertNull(next.saved)
        assertNull(next.conversationText)
    }

    @Test
    fun aSwitchWhileATaskIsStillActiveIsIgnored() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).then(actions())
        h.pilot.send("find coffee")
        h.settle()
        h.brain.then(textOnly("still nothing"))
        h.settle()
        val paused = h.pilot.state.value
        assertTrue(paused is PilotState.Paused, "$paused")
        val other = storeWith(HistoryEntry.Kind.USER to "x", HistoryEntry.Kind.AGENT to "y")
        h.pilot.switchConversation(other)
        h.settle()
        assertEquals(paused, h.pilot.state.value)
        assertTrue(h.store.saved != null, "the paused task stays where it was")
    }
}
