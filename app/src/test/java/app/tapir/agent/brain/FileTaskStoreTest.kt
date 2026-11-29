package app.tapir.agent.brain

import app.tapir.agent.pilot.HistoryEntry
import app.tapir.agent.pilot.TaskSnapshot
import app.tapir.agent.pilot.TokenUsage
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileTaskStoreTest {

    private val entries = listOf(
        HistoryEntry(HistoryEntry.Kind.USER, "open \"maps\"\nplease"),
        HistoryEntry(HistoryEntry.Kind.TASK, "Done. Maps is open"),
        HistoryEntry(HistoryEntry.Kind.AGENT, "Anything else?"),
    )

    private fun newDir() = Files.createTempDirectory(File("build/tmp").apply { mkdirs() }.toPath(), "pilot").toFile() // in the module, not /tmp

    @Test
    fun conversationSavesLoadsAndClearsBesideTheTask() = runTest {
        val dir = newDir()
        try {
            val taskFile = File(dir, "pilot/task.json")
            val conversationFile = File(dir, "pilot/conversation.json")
            val store = FileTaskStore(taskFile, conversationFile)
            assertEquals(emptyList(), store.loadConversation(), "missing file")

            store.saveConversation(entries)
            assertEquals(entries, FileTaskStore(taskFile, conversationFile).loadConversation(), "a new store reads it back")
            assertFalse(File(dir, "pilot/conversation.json.tmp").exists())

            val snapshot = TaskSnapshot(
                "go", null, entries, null, emptyList(), emptyList(), emptyList(),
                1, 1, 10, 0, 5, TokenUsage(1, 2), emptySet(), emptySet(), emptySet(),
            )
            store.save(snapshot)
            store.clear() // the task ended: the conversation stays
            assertNull(store.load())
            assertEquals(entries, store.loadConversation())

            store.saveConversation(emptyList()) // the user deleted the conversation
            assertFalse(conversationFile.exists())
            assertEquals(emptyList(), store.loadConversation())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptConversationFileReadsAsEmpty() = runTest {
        val dir = newDir()
        try {
            val conversationFile = File(dir, "conversation.json")
            val store = FileTaskStore(File(dir, "task.json"), conversationFile)
            for (text in listOf("", "{broken", "{\"version\": 1, \"conversation\": \"x\"}", "\u0000\u0001")) {
                conversationFile.writeText(text)
                assertEquals(emptyList(), store.loadConversation(), "for $text")
            }
            conversationFile.delete()
            conversationFile.mkdirs() // a directory where the file should be: unreadable
            assertEquals(emptyList(), store.loadConversation())
            assertTrue(conversationFile.isDirectory)
        } finally {
            dir.deleteRecursively()
        }
    }
}
