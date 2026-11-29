package app.tapir.agent.chat

import app.tapir.agent.records.writeAtomically
import app.tapir.agent.ui.chat.ChatItem
import app.tapir.agent.ui.chat.ConfirmAnswer
import app.tapir.agent.ui.chat.TaskStep
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException

/**
 * The conversation as JSON, so it stays until the user deletes it. Pure.
 *
 * Kept: user and agent messages, thoughts, task cards (title, steps, footnote; never running
 * once restored), answered confirmations (their folded text; never the screen crop), finished
 * hand-overs and progress lines (as text). Dropped: buttons ([ChatItem.Choices]) and anything
 * still waiting for the user (an unanswered confirmation or a waiting hand-over), which is how
 * the chat withdraws them too. Never images, keys or open questions.
 */
internal object ChatArchive {
    private const val VERSION = 1
    const val MAX_ITEMS = 2_000

    fun encode(items: List<ChatItem>): String {
        val kept = items.mapNotNull(::toJson).takeLast(MAX_ITEMS)
        return buildJsonObject {
            put("version", VERSION)
            put("items", JsonArray(kept))
        }.toString()
    }

    /** Unreadable text or items are skipped (a broken file is an empty chat, not an error). */
    fun decode(text: String?): List<ChatItem> {
        if (text.isNullOrBlank()) return emptyList()
        val o = try {
            Json.parseToJsonElement(text) as? JsonObject ?: return emptyList()
        } catch (e: IllegalArgumentException) {
            return emptyList()
        }
        if ((o["version"] as? JsonPrimitive)?.intOrNull != VERSION) return emptyList()
        val items = o["items"] as? JsonArray ?: return emptyList()
        return items.mapNotNull { (it as? JsonObject)?.let(::fromJson) }.takeLast(MAX_ITEMS)
    }

    private fun toJson(item: ChatItem): JsonObject? = when (item) {
        is ChatItem.User -> obj("user", item.id) { put("text", item.text) }
        is ChatItem.Agent -> obj("agent", item.id) {
            put("text", item.text)
            item.detail?.let { put("detail", it) }
        }
        is ChatItem.Thought -> obj("thought", item.id) { put("text", item.text) }
        is ChatItem.Progress -> obj("progress", item.id) { put("text", item.text) }
        is ChatItem.Task -> obj("task", item.id) {
            put("title", item.title)
            put("steps", JsonArray(item.steps.map { s -> buildJsonObject { put("text", s.text); put("done", s.done) } }))
            item.footnote?.let { put("footnote", it) }
        }
        is ChatItem.Confirm -> item.answer?.let { answer ->
            obj("confirm", item.id) {
                put("action", item.action)
                item.reason?.let { put("reason", it) }
                item.appLabel?.let { put("app", it) }
                put("answer", answer.name)
            }
        }
        is ChatItem.HandOver -> if (item.waiting) null else obj("handover", item.id) {
            put("title", item.title)
            put("body", item.body)
        }
        is ChatItem.Choices -> null
    }

    private fun fromJson(o: JsonObject): ChatItem? {
        fun str(key: String) = (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val id = str("id") ?: return null
        return when (str("type")) {
            "user" -> ChatItem.User(id, str("text") ?: return null)
            "agent" -> ChatItem.Agent(id, str("text") ?: return null, str("detail"))
            "thought" -> ChatItem.Thought(id, str("text") ?: return null)
            "progress" -> ChatItem.Progress(id, str("text") ?: return null, active = false)
            "task" -> ChatItem.Task(
                id = id,
                title = str("title") ?: return null,
                steps = (o["steps"] as? JsonArray).orEmpty().mapNotNull { s ->
                    val so = s as? JsonObject ?: return@mapNotNull null
                    val text = (so["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
                    TaskStep(text, done = (so["done"] as? JsonPrimitive)?.booleanOrNull ?: true)
                },
                running = false,
                footnote = str("footnote"),
            )
            "confirm" -> ChatItem.Confirm(
                id = id,
                action = str("action") ?: return null,
                reason = str("reason"),
                appLabel = str("app"),
                target = null,
                answer = ConfirmAnswer.entries.firstOrNull { it.name == str("answer") } ?: return null,
            )
            "handover" -> ChatItem.HandOver(id, str("title") ?: return null, str("body") ?: return null, waiting = false)
            else -> null
        }
    }

    private inline fun obj(type: String, id: String, fill: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("type", type)
        put("id", id)
        fill()
    }

    /** The next free number for new ids after [items] (ids are a letter prefix and a number). */
    fun nextId(items: List<ChatItem>): Long =
        (items.mapNotNull { it.id.takeLastWhile(Char::isDigit).toLongOrNull() }.maxOrNull() ?: -1L) + 1
}

/** [ChatArchive] in one app-private file (excluded from backup); written atomically on [io]. */
internal class ChatArchiveFile(
    private val file: File,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val onProblem: (String) -> Unit = {},
) {
    private val lock = Mutex()

    suspend fun load(): List<ChatItem> = lock.withLock {
        withContext(io) {
            try {
                if (file.exists()) ChatArchive.decode(file.readText()) else emptyList()
            } catch (e: IOException) {
                emptyList()
            }
        }
    }

    suspend fun save(items: List<ChatItem>) = lock.withLock {
        withContext(io) {
            try {
                writeAtomically(file, ChatArchive.encode(items))
            } catch (e: IOException) {
                onProblem("chat not saved: ${e.javaClass.simpleName}")
            }
        }
    }

    suspend fun clear() = lock.withLock {
        withContext(io) {
            file.delete()
            File(file.parentFile, file.name + ".tmp").delete()
        }
    }
}
