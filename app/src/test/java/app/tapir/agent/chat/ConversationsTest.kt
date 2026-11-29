package app.tapir.agent.chat

import app.tapir.agent.pilot.HistoryEntry
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.SavedConversation
import app.tapir.agent.pilot.TaskEnd
import app.tapir.agent.pilot.TaskOutcome
import app.tapir.agent.pilot.TokenUsage
import app.tapir.agent.records.TaskRecord
import app.tapir.agent.ui.chat.ChatItem
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pure rules of the conversations, and their folder layout (see [ConversationStore]). */
class ConversationsTest {

    private fun user(id: String, text: String) = ChatItem.User(id, text)

    @Test
    fun theTitleIsTheFirstLineCutToSixtyCharacters() {
        assertEquals("Find a cafe", Conversations.titleOf("\n  Find a cafe  \nnear the station"))
        val long = "a".repeat(80)
        val t = Conversations.titleOf(long)
        assertEquals(Conversations.MAX_TITLE, t.length)
        assertTrue(t.endsWith("…"))
        assertEquals("", Conversations.titleOf("  \n "))
    }

    @Test
    fun aConversationIsListedFromItsFirstMessageAndMovesUpWithEachNewOne() {
        assertNull(Conversations.afterChange(null, "c1", listOf(ChatItem.Agent("a0", "Hi")), 10), "empty: never listed")
        val h = assertNotNull(Conversations.afterChange(null, "c1", listOf(user("u0", "Book a table\nfor two")), 10))
        assertEquals("Book a table", h.title)
        assertEquals(1, h.messages)
        assertEquals(10, h.createdAtMillis)
        assertNull(Conversations.afterChange(h, "c1", listOf(user("u0", "x"), ChatItem.Agent("a1", "ok")), 20), "agent lines do not move it")
        val later = assertNotNull(Conversations.afterChange(h, "c1", listOf(user("u0", "x"), user("u1", "and wine")), 30))
        assertEquals(2, later.messages)
        assertEquals(30, later.updatedAtMillis)
        assertEquals(10, later.createdAtMillis)
        assertEquals("Book a table", later.title)
    }

    @Test
    fun taskCountsAddUpAndTheCostIsUnknownOnceOneTaskHadNoEstimate() {
        val h = ConversationHeader("c1", "t", 1, 1)
        val one = Conversations.withTask(h, 1_000, 0.25, 5)
        assertEquals(1, one.tasks)
        assertEquals(1_000, one.tokens)
        assertEquals(0.25, one.costUsd)
        val two = Conversations.withTask(one, 500, null, 6)
        assertEquals(2, two.tasks)
        assertNull(two.costUsd)
        assertNull(Conversations.withTask(two, 1, 1.0, 7).costUsd, "never a partial sum")
    }

    @Test
    fun theIndexRoundTripsNewestFirstAndSkipsWhatItCannotTrust() {
        val index = ConversationIndex(
            "c2",
            listOf(
                ConversationHeader("c1", "Old", 1, 5, messages = 1, tasks = 2, tokens = 30, costUsd = null),
                ConversationHeader("c2", "New 한글", 2, 9, messages = 3, tasks = 1, tokens = 10, costUsd = 0.5),
            ),
        )
        val back = assertNotNull(Conversations.decode(Conversations.encode(index)))
        assertEquals("c2", back.current)
        assertEquals(listOf("c2", "c1"), back.conversations.map { it.id })
        assertEquals(index.conversations.toSet(), back.conversations.toSet())
        assertNull(Conversations.decode("not json"))
        assertNull(Conversations.decode("""{"v": 99, "conversations": []}"""))
        val unsafe = Conversations.decode("""{"v":1,"current":"../x","conversations":[{"id":"../../etc"},{"id":"c3","title":"ok"}]}""")
        assertEquals(listOf("c3"), unsafe?.conversations?.map { it.id }, "an id is a folder name: only letters and digits")
        assertNull(unsafe?.current)
    }

    @Test
    fun newIdsNeverRepeat() {
        assertEquals("c100", Conversations.newId(100, emptyList()))
        assertEquals("c102", Conversations.newId(100, listOf("c100", "c101")))
    }

    @Test
    fun onlyRunningWaitingOrPausedTasksAreInProgress() {
        assertTrue(Conversations.taskInProgress(PilotState.Working(1, "x")))
        assertTrue(Conversations.taskInProgress(PilotState.Paused(app.tapir.agent.pilot.PauseReason.Repeating)))
        assertTrue(!Conversations.taskInProgress(PilotState.Idle))
        assertTrue(!Conversations.taskInProgress(PilotState.Finished("done", true)))
    }

    @Test
    fun aSwitchToTheOpenOneJustShowsTheChatAndOneThatStopsATaskAsksFirst() {
        assertEquals(Conversations.SwitchStep.SHOW_CHAT, Conversations.switchStep("c1", "c1", taskInProgress = true))
        assertEquals(Conversations.SwitchStep.ASK, Conversations.switchStep("c2", "c1", taskInProgress = true))
        assertEquals(Conversations.SwitchStep.ASK, Conversations.switchStep(null, "c1", taskInProgress = true))
        assertEquals(Conversations.SwitchStep.SWITCH, Conversations.switchStep("c2", "c1", taskInProgress = false))
        assertEquals(Conversations.SwitchStep.SWITCH, Conversations.switchStep(null, "c1", taskInProgress = false))
    }

    @Test
    fun aNotificationLeadsToItsConversationWhileItExistsElseToTheChatAsItIs() {
        val listed = listOf(ConversationHeader("c1", "a", 1, 1), ConversationHeader("c2", "b", 1, 2))
        assertEquals("c2", Conversations.noticeTarget("c2", "c1", listed))
        assertEquals("c1", Conversations.noticeTarget("c9", "c1", listed), "deleted: the chat as it is")
        assertEquals("c1", Conversations.noticeTarget(null, "c1", listed), "from before there were several")
        assertEquals("c3", Conversations.noticeTarget("c3", "c3", listed), "the open one, not listed yet")
    }

    // ---- migration ---------------------------------------------------------------------------

    private fun tempDir(): File = Files.createTempDirectory(File("build/tmp").apply { mkdirs() }.toPath(), "conversations").toFile() // in the module, not /tmp

    private fun record(started: Long, cost: Double?) = TaskRecord.of(
        TaskEnd(started, 1_000, 3, TokenUsage(input = 100, output = 20), TaskOutcome.SUCCESS, title = "t"),
        provider = "Claude", model = "m", mode = "virtual", costUsd = cost,
    )

    @Test
    fun theSingleConversationOfEarlierVersionsBecomesTheFirstOneAndNothingIsLost() = kotlinx.coroutines.test.runTest {
        val files = tempDir()
        val legacy = LegacyConversationFiles(
            chat = File(files, "chat/conversation.json"),
            context = File(files, "pilot/conversation.json"),
            task = File(files, "pilot/task.json"),
            records = File(files, "records/tasks.jsonl"),
        )
        val chat = listOf(user("u0", "Order lunch\nfrom the usual place"), ChatItem.Agent("a1", "Done"), user("u2", "Thanks"))
        legacy.chat.parentFile!!.mkdirs()
        legacy.chat.writeText(ChatArchive.encode(chat))
        legacy.context.parentFile!!.mkdirs()
        val contextText = SavedConversation.encode(listOf(HistoryEntry(HistoryEntry.Kind.USER, "Order lunch")))
        legacy.context.writeText(contextText)
        legacy.task.writeText("saved task, copied as it is")
        legacy.records.parentFile!!.mkdirs()
        legacy.records.writeText(listOf(record(1_000, 0.1), record(2_000, 0.2)).joinToString("\n") { it.encode() })

        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)
        val store = ConversationStore(File(files, "conversations"), legacy, io = dispatcher, clock = { 9_999 })
        val index = store.open()
        val h = index.conversations.single()
        assertEquals(h.id, index.current, "it is the one open")
        assertEquals("Order lunch", h.title)
        assertEquals(2, h.messages)
        assertEquals(2, h.tasks)
        assertEquals(240, h.tokens)
        assertEquals(0.3, h.costUsd!!, 1e-9)
        val dir = File(files, "conversations/${h.id}")
        assertEquals(chat, ChatArchive.decode(File(dir, "chat.json").readText()))
        assertEquals(contextText, File(dir, "context.json").readText())
        assertEquals("saved task, copied as it is", File(dir, "task.json").readText())
        assertTrue(!legacy.chat.exists() && !legacy.context.exists() && !legacy.task.exists(), "moved, not copied")
        assertTrue(legacy.records.exists(), "the task records stay where they are")
        assertTrue(File(files, "conversations/index.json").exists())

        // The next start reads the list.
        val again = ConversationStore(File(files, "conversations"), legacy, io = dispatcher).open()
        assertEquals(index, again)
        files.deleteRecursively()
    }

    /** A first start whose migration failed writes no index, but its session may make folders. */
    @Test
    fun foldersFromASessionWithoutAnIndexAreListedNextToTheMigratedConversation() = kotlinx.coroutines.test.runTest {
        val files = tempDir()
        val root = File(files, "conversations")
        val legacy = LegacyConversationFiles(
            File(files, "chat/conversation.json"), File(files, "pilot/conversation.json"),
            File(files, "pilot/task.json"), File(files, "records/tasks.jsonl"),
        )
        legacy.chat.parentFile!!.mkdirs()
        legacy.chat.writeText(ChatArchive.encode(listOf(user("u0", "From the old version"))))
        legacy.chat.setLastModified(1_000_000)
        File(root, "c1000000").mkdirs() // the id the migrated one would get from that time
        File(root, "c1000000/chat.json").writeText(ChatArchive.encode(listOf(user("u0", "Made in that session"))))
        val index = ConversationStore(root, legacy, io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)).open()
        assertEquals(setOf("From the old version", "Made in that session"), index.conversations.map { it.title }.toSet())
        assertEquals(2, index.conversations.map { it.id }.toSet().size, "no id taken twice")
        assertTrue(!legacy.chat.exists())
        assertNotNull(Conversations.decode(File(root, "index.json").readText()))
        files.deleteRecursively()
    }

    @Test
    fun withNothingFromEarlierVersionsTheListStartsEmpty() = kotlinx.coroutines.test.runTest {
        val files = tempDir()
        val legacy = LegacyConversationFiles(File(files, "a"), File(files, "b"), File(files, "c"), File(files, "d"))
        val index = ConversationStore(File(files, "conversations"), legacy, io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)).open()
        assertEquals(ConversationIndex(null, emptyList()), index)
        files.deleteRecursively()
    }

    @Test
    fun anUnreadableListIsRebuiltFromTheFolders() = kotlinx.coroutines.test.runTest {
        val files = tempDir()
        val root = File(files, "conversations")
        File(root, "c5").mkdirs()
        File(root, "c5/chat.json").writeText(ChatArchive.encode(listOf(user("u0", "Weather tomorrow"))))
        File(root, "index.json").writeText("{broken")
        val index = ConversationStore(root, null, io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)).open()
        assertEquals(listOf("c5"), index.conversations.map { it.id })
        assertEquals("Weather tomorrow", index.conversations.single().title)
        assertEquals("c5", index.current)
        files.deleteRecursively()
    }
}
