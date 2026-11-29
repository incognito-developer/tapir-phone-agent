package app.tapir.agent.brain

import app.tapir.agent.pilot.HistoryEntry
import app.tapir.agent.pilot.SavedConversation
import app.tapir.agent.pilot.TaskSnapshot
import app.tapir.agent.pilot.TaskStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * The current task as one JSON file ([TaskSnapshot.encode]) in app-private storage (never
 * screenshots or keys; excluded from backup), and the model's conversation context as a second
 * one ([SavedConversation.encode], text only) in [conversationFile]. Written to a temporary file
 * and renamed, so a crash mid-write leaves the previous content. An unreadable file reads as "no
 * task" / "no conversation"; an empty conversation deletes its file.
 */
internal class FileTaskStore(
    private val file: File,
    private val conversationFile: File,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : TaskStore {
    override suspend fun save(snapshot: TaskSnapshot): Unit = withContext(io) {
        try {
            writeAtomically(file, snapshot.encode())
        } catch (e: IOException) {
            android.util.Log.w("TapirTask", "task not saved: ${e.javaClass.simpleName}")
        }
    }

    override suspend fun load(): TaskSnapshot? = withContext(io) {
        try {
            if (file.exists()) TaskSnapshot.decode(file.readText()) else null
        } catch (e: IOException) {
            null
        } catch (e: IllegalArgumentException) {
            // Not ours, or from an older format (kotlinx.serialization errors are IllegalArgumentExceptions).
            null
        }
    }

    override suspend fun clear(): Unit = withContext(io) {
        delete(file)
    }

    override suspend fun saveConversation(entries: List<HistoryEntry>): Unit = withContext(io) {
        try {
            if (entries.isEmpty()) delete(conversationFile)
            else writeAtomically(conversationFile, SavedConversation.encode(entries))
        } catch (e: IOException) {
            android.util.Log.w("TapirTask", "conversation not saved: ${e.javaClass.simpleName}")
        }
    }

    override suspend fun loadConversation(): List<HistoryEntry> = withContext(io) {
        try {
            if (conversationFile.exists()) SavedConversation.decode(conversationFile.readText()) else emptyList()
        } catch (e: IOException) {
            emptyList()
        }
    }

    private fun writeAtomically(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
    }

    private fun delete(target: File) {
        target.delete()
        File(target.parentFile, target.name + ".tmp").delete()
    }
}
