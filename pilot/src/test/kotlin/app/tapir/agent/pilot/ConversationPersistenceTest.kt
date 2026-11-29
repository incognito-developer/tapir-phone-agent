package app.tapir.agent.pilot

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The model's conversation context survives a restart of the app (a new [Pilot] on the same store). */
class ConversationPersistenceTest {

    private val earlier = "# Earlier conversation"

    @Test
    fun conversationContinuesAfterARestart() = runTest {
        val before = Harness(this)
        before.brain.thenActions(replyCall("Hello"))
        before.pilot.send("hi")
        before.settle()
        before.brain.thenActions(openApp("Maps")).thenActions(finishCall("Maps is open"))
        before.pilot.send("open maps")
        before.settle()

        val after = Harness(this, store = before.store) // the process died; same storage
        after.pilot.restore()
        after.settle()
        assertEquals(PilotState.Idle, after.pilot.state.value, "no task was saved, so nothing waits")
        after.brain.thenActions(replyCall("You asked me to open Maps"))
        after.pilot.send("what did I ask?")
        after.settle()

        val text = after.brain.steps.single().text
        assertTrue("$earlier (oldest first)\nUser: hi\nTapir: Hello\nUser: open maps\nTask result: Done. Maps is open" in text, text)
        assertTrue("frame-" !in before.store.conversationText!!, "text only")
    }

    @Test
    fun restoreKeepsOnlyTheNewestEntries() = runTest {
        val config = PilotConfig(Harness.OWN, historyEntries = 2)
        val store = FakeStore()
        store.saveConversation(
            listOf(
                HistoryEntry(HistoryEntry.Kind.USER, "old"),
                HistoryEntry(HistoryEntry.Kind.AGENT, "older reply"),
                HistoryEntry(HistoryEntry.Kind.USER, "new"),
                HistoryEntry(HistoryEntry.Kind.AGENT, "newer reply"),
            ),
        )
        val h = Harness(this, config, store = store)
        h.pilot.restore()
        h.brain.thenActions(replyCall("ok"))
        h.pilot.send("next")
        h.settle()
        val text = h.brain.steps.single().text
        assertTrue("(oldest first)\nUser: new\nTapir: newer reply\n#" in text && "User: old" !in text && "older reply" !in text, text)
    }

    @Test
    fun clearedConversationIsGoneAfterARestart() = runTest {
        val before = Harness(this)
        before.brain.thenActions(replyCall("Hello"))
        before.pilot.send("hi")
        before.settle()
        assertTrue(before.pilot.clearConversation())
        before.settle()
        assertNull(before.store.conversationText, "nothing left in the store")

        val after = Harness(this, store = before.store)
        after.pilot.restore()
        after.brain.thenActions(replyCall("ok"))
        after.pilot.send("anything")
        after.settle()
        assertTrue(earlier !in after.brain.steps.single().text)
    }

    @Test
    fun missingOrCorruptConversationReadsAsEmpty() = runTest {
        for (stored in listOf(null, "not json", "[]", "{\"version\": 99, \"conversation\": []}", "{\"version\": 1}",
            "{\"version\": 1, \"conversation\": [{\"kind\": \"NOPE\", \"text\": \"x\"}]}",
            "{\"version\": 1, \"conversation\": [{\"kind\": \"USER\"}]}")) {
            val h = Harness(this)
            h.store.conversationText = stored
            h.pilot.restore()
            h.settle()
            assertEquals(PilotState.Idle, h.pilot.state.value)
            h.brain.thenActions(replyCall("ok"))
            h.pilot.send("hello")
            h.settle()
            assertTrue(earlier !in h.brain.steps.single().text, "for $stored")
            assertEquals(PilotState.Idle, h.pilot.state.value)
        }
    }

    @Test
    fun savedConversationRoundTrips() {
        val entries = listOf(
            HistoryEntry(HistoryEntry.Kind.USER, "say \"hi\"\nplease"),
            HistoryEntry(HistoryEntry.Kind.AGENT, "Hi"),
            HistoryEntry(HistoryEntry.Kind.TASK, "Done. ✓"),
        )
        assertEquals(entries, SavedConversation.decode(SavedConversation.encode(entries)))
        assertEquals(emptyList(), SavedConversation.decode(SavedConversation.encode(emptyList())))
        assertEquals(emptyList(), SavedConversation.decode(""))
    }

    @Test
    fun savedTaskSnapshotTakesPrecedence() = runTest {
        val h = Harness(this)
        h.store.saveConversation(listOf(HistoryEntry(HistoryEntry.Kind.USER, "stale"), HistoryEntry(HistoryEntry.Kind.AGENT, "stale reply")))
        val started = listOf(HistoryEntry(HistoryEntry.Kind.USER, "hi"), HistoryEntry(HistoryEntry.Kind.AGENT, "Hello"))
        h.store.saved = TaskSnapshot(
            request = "find coffee", title = "find coffee", conversation = started, summary = null,
            log = listOf("1. Open Maps | open_app(\"Maps\") → done"), memo = emptyList(), additions = emptyList(),
            step = 1, stepsSinceContinue = 1, activeMillis = 3_000, consecutiveFailures = 0, budgetTokens = 110,
            usage = TokenUsage(input = 100, output = 10), allowedOnce = setOf("com.example.maps"),
            deniedApps = emptySet(), handOverOffered = emptySet(),
        )
        h.pilot.restore()
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.Interrupted), h.pilot.state.value)
        assertEquals(started, h.store.loadConversation(), "the task's context replaced the stored one")

        h.brain.thenActions(finishCall("Found it"))
        h.pilot.continueTask()
        h.settle()
        val text = h.brain.steps.single().text
        assertTrue("User: hi\nTapir: Hello" in text && "stale" !in text, text)
        assertEquals(
            started + HistoryEntry(HistoryEntry.Kind.USER, "find coffee") + HistoryEntry(HistoryEntry.Kind.TASK, "Done. Found it"),
            h.store.loadConversation(),
        )
    }
}
