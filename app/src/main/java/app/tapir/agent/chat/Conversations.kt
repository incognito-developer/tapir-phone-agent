package app.tapir.agent.chat

import app.tapir.agent.brain.FileTaskStore
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.SavedConversation
import app.tapir.agent.pilot.TaskSnapshot
import app.tapir.agent.pilot.TaskStore
import app.tapir.agent.records.TaskRecord
import app.tapir.agent.records.writeAtomically
import app.tapir.agent.ui.chat.ChatItem
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException

/**
 * What the conversations list shows of one conversation; its content lives in its own folder.
 *
 * @param title the first request, cut to one line ([Conversations.titleOf]); empty if unknown.
 * @param messages the user's messages so far (a new one moves the conversation to the top).
 * @param costUsd the estimated cost of all its tasks; null once a task had no estimate
 *   (on-device model, or a model without a price), so the list never shows a partial sum.
 */
internal data class ConversationHeader(
    val id: String,
    val title: String,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
    val messages: Int = 0,
    val tasks: Int = 0,
    val tokens: Long = 0,
    val costUsd: Double? = 0.0,
) {
    override fun toString() = "ConversationHeader(id=$id, messages=$messages, tasks=$tasks)" // no title in logs
}

/** The list of conversations (newest first) and the one that was open. */
internal data class ConversationIndex(val current: String?, val conversations: List<ConversationHeader>)

/** The pure rules of the conversations: titles, the index file, stats, migration, switching. */
internal object Conversations {
    private const val VERSION = 1
    const val MAX_TITLE = 60

    /** Ids are folder names: letters and digits only, so a broken index can never name another path. */
    private val ID = Regex("[a-z0-9]{1,40}")

    fun validId(id: String) = ID.matches(id)

    /** A new id after [taken]: "c" and the time, made unique. */
    fun newId(nowMillis: Long, taken: Collection<String>): String {
        var n = nowMillis.coerceAtLeast(0)
        while ("c$n" in taken) n++
        return "c$n"
    }

    /** The first non-blank line of [text], at most [MAX_TITLE] characters (cut with "…"). */
    fun titleOf(text: String): String {
        val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return ""
        return if (line.length <= MAX_TITLE) line else line.take(MAX_TITLE - 1).trimEnd() + "…"
    }

    fun userMessages(items: List<ChatItem>) = items.count { it is ChatItem.User }

    /**
     * The header after the chat changed to [items]: created with the first message, moved to the
     * top by each new message; null when nothing changes (and for an empty conversation, which is
     * never listed).
     */
    fun afterChange(header: ConversationHeader?, id: String, items: List<ChatItem>, nowMillis: Long): ConversationHeader? {
        val messages = userMessages(items)
        if (header == null) {
            if (messages == 0) return null
            val first = items.first { it is ChatItem.User } as ChatItem.User
            return ConversationHeader(id, titleOf(first.text), nowMillis, nowMillis, messages = messages)
        }
        if (messages == header.messages) return null
        return header.copy(
            messages = messages,
            updatedAtMillis = if (messages > header.messages) nowMillis else header.updatedAtMillis,
            title = header.title.ifEmpty { (items.firstOrNull { it is ChatItem.User } as? ChatItem.User)?.text?.let(::titleOf).orEmpty() },
        )
    }

    /** A task of the conversation ended with [tokens] and [costUsd] (null: no estimate). */
    fun withTask(header: ConversationHeader, tokens: Long, costUsd: Double?, nowMillis: Long) = header.copy(
        tasks = header.tasks + 1,
        tokens = header.tokens + tokens.coerceAtLeast(0),
        costUsd = if (costUsd == null || header.costUsd == null) null else header.costUsd + costUsd,
        updatedAtMillis = maxOf(header.updatedAtMillis, nowMillis),
    )

    /** [header] in place of the one with its id (or added), newest first. */
    fun put(list: List<ConversationHeader>, header: ConversationHeader) = sorted(list.filterNot { it.id == header.id } + header)

    fun sorted(list: List<ConversationHeader>) = list.sortedWith(compareByDescending<ConversationHeader> { it.updatedAtMillis }.thenByDescending { it.id })

    /** What a request to show conversation [target] (null: a new one) does. */
    enum class SwitchStep {
        /** It is open already: just the chat. */
        SHOW_CHAT,

        /** A task is in progress: ask the user before stopping it. */
        ASK,

        /** Switch now. */
        SWITCH,
    }

    fun switchStep(target: String?, current: String, taskInProgress: Boolean): SwitchStep = when {
        target == current -> SwitchStep.SHOW_CHAT
        taskInProgress -> SwitchStep.ASK
        else -> SwitchStep.SWITCH
    }

    /**
     * Where a notification about a task leads: its conversation while it is still listed (or still
     * the open one), otherwise just the chat as it is ([current]).
     */
    fun noticeTarget(conversation: String?, current: String, listed: List<ConversationHeader>): String =
        conversation?.takeIf { id -> id == current || listed.any { it.id == id } } ?: current

    /** A task runs, waits for the user or is paused: switching (or a new conversation) stops it first. */
    fun taskInProgress(s: PilotState) = s is PilotState.Working || s is PilotState.WaitingForUser || s is PilotState.Paused

    // ---- the index file ----------------------------------------------------------------------

    fun encode(index: ConversationIndex): String = buildJsonObject {
        put("v", VERSION)
        index.current?.let { put("current", it) }
        put(
            "conversations",
            buildJsonArray {
                for (h in index.conversations) {
                    add(
                        buildJsonObject {
                            put("id", h.id)
                            put("title", h.title)
                            put("created", h.createdAtMillis)
                            put("updated", h.updatedAtMillis)
                            put("messages", h.messages)
                            put("tasks", h.tasks)
                            put("tokens", h.tokens)
                            h.costUsd?.let { put("costUsd", it) }
                        },
                    )
                }
            },
        )
    }.toString()

    /** Null for text that is not an index of this version; unreadable entries are skipped. */
    fun decode(text: String): ConversationIndex? {
        val o = try {
            Json.parseToJsonElement(text) as? JsonObject ?: return null
        } catch (e: IllegalArgumentException) {
            return null
        }
        if ((o["v"] as? JsonPrimitive)?.intOrNull != VERSION) return null
        val list = (o["conversations"] as? JsonArray).orEmpty().mapNotNull { el ->
            val e = el as? JsonObject ?: return@mapNotNull null
            fun p(key: String) = e[key] as? JsonPrimitive
            fun long(key: String) = p(key)?.takeIf { !it.isString }?.longOrNull
            val id = p("id")?.takeIf { it.isString }?.content?.takeIf(::validId) ?: return@mapNotNull null
            ConversationHeader(
                id = id,
                title = p("title")?.takeIf { it.isString }?.content.orEmpty(),
                createdAtMillis = long("created") ?: 0,
                updatedAtMillis = long("updated") ?: 0,
                messages = p("messages")?.intOrNull ?: 0,
                tasks = p("tasks")?.intOrNull ?: 0,
                tokens = long("tokens") ?: 0,
                costUsd = p("costUsd")?.takeIf { !it.isString }?.doubleOrNull,
            )
        }.distinctBy { it.id }
        val current = (o["current"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(::validId)
        return ConversationIndex(current, sorted(list))
    }

    // ---- migration of the single conversation of earlier versions ---------------------------

    /**
     * The header of the one conversation earlier versions kept, from what it left: the chat, the
     * model's context, a saved task and the task records (all of them belonged to it). Null when
     * nothing was left. [chatTime] / [lastTime]: the files' times, for when it started and changed.
     */
    fun migrated(
        id: String,
        chat: List<ChatItem>,
        context: List<app.tapir.agent.pilot.HistoryEntry>,
        task: TaskSnapshot?,
        records: List<TaskRecord>,
        firstTime: Long,
        lastTime: Long,
    ): ConversationHeader? {
        if (chat.isEmpty() && context.isEmpty() && task == null) return null
        val request = (chat.firstOrNull { it is ChatItem.User } as? ChatItem.User)?.text
            ?: context.firstOrNull { it.kind == app.tapir.agent.pilot.HistoryEntry.Kind.USER }?.text
            ?: task?.request
            ?: ""
        val started = (records.map { it.startedAtMillis }.filter { it > 0 } + firstTime).filter { it > 0 }.minOrNull() ?: lastTime
        return ConversationHeader(
            id = id,
            title = titleOf(request),
            createdAtMillis = started,
            updatedAtMillis = maxOf(lastTime, started),
            messages = userMessages(chat),
            tasks = records.size,
            tokens = records.sumOf { it.inputTokens + it.outputTokens + it.cacheReadTokens + it.cacheWriteTokens },
            costUsd = if (records.any { it.costUsd == null }) null else records.sumOf { it.costUsd ?: 0.0 },
        )
    }
}

/** Where earlier versions kept the single conversation (read once, moved, then deleted). */
internal class LegacyConversationFiles(val chat: File, val context: File, val task: File, val records: File) {
    val all get() = listOf(chat, context, task)
}

/**
 * The conversations in app-private storage (excluded from backup like everything of Tapir's):
 * one folder per conversation under [root] (`chat.json` = [ChatArchive], `context.json` and
 * `task.json` = the pilot's [TaskStore]) and `index.json` for the list. Every write is atomic and
 * runs on [io]. On the first start of this version the single conversation of earlier versions
 * becomes the first conversation; its files are deleted only once the copies and the index exist.
 */
internal class ConversationStore(
    private val root: File,
    private val legacy: LegacyConversationFiles?,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onProblem: (String) -> Unit = {},
) {
    private val lock = Mutex()
    private val indexFile get() = File(root, "index.json")
    private var current: String? = null

    /** Opening failed: no index is written this time, so the next start migrates or reads again. */
    private var unopened = false
    private val _headers = MutableStateFlow<List<ConversationHeader>>(emptyList())

    /** Listed conversations, newest first. */
    val headers: StateFlow<List<ConversationHeader>> = _headers.asStateFlow()

    fun dir(id: String): File {
        require(Conversations.validId(id)) { "bad conversation id" }
        return File(root, id)
    }

    fun chatFile(id: String) = ChatArchiveFile(File(dir(id), "chat.json"), io, onProblem)

    fun taskStore(id: String): TaskStore = FileTaskStore(File(dir(id), "task.json"), File(dir(id), "context.json"), io)

    /** Reads the index (migrating the earlier single conversation once); the one open last. */
    suspend fun open(): ConversationIndex = lock.withLock {
        val index = withContext(io) {
            try {
                readIndex() ?: migrate()
            } catch (e: IOException) {
                // The earlier files stay where they are (deleted only after the copies); tried again next start.
                onProblem("conversations not opened: ${e.javaClass.simpleName}")
                unopened = true
                ConversationIndex(null, emptyList())
            }
        }
        current = index.current
        _headers.value = index.conversations
        index
    }

    /** Adds or replaces [header]; [open]: it is also the one open (remembered for the next start). */
    suspend fun put(header: ConversationHeader, open: Boolean = false) = lock.withLock {
        _headers.value = Conversations.put(_headers.value, header)
        if (open) current = header.id
        writeIndex()
    }

    /** Remembers which conversation is open, for the next start. */
    suspend fun setCurrent(id: String?) = lock.withLock {
        if (current == id) return@withLock
        current = id
        writeIndex()
    }

    suspend fun delete(id: String) = lock.withLock {
        _headers.value = _headers.value.filterNot { it.id == id }
        if (current == id) current = null
        writeIndex()
        withContext(io) { dir(id).deleteRecursively() }
    }

    suspend fun deleteAll() = lock.withLock {
        _headers.value = emptyList()
        current = null
        withContext(io) {
            root.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    private suspend fun writeIndex() {
        if (unopened) return
        val text = Conversations.encode(ConversationIndex(current, _headers.value))
        withContext(io) {
            try {
                writeAtomically(indexFile, text)
            } catch (e: IOException) {
                onProblem("conversation list not saved: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun readIndex(): ConversationIndex? = try {
        if (indexFile.exists()) Conversations.decode(indexFile.readText()) ?: rebuild() else null
    } catch (e: IOException) {
        rebuild()
    }

    /** An unreadable index: the folders are still there, so list them again rather than lose them. */
    private fun rebuild(): ConversationIndex {
        val found = folders()
        onProblem("conversation list unreadable: rebuilt ${found.size}")
        return ConversationIndex(found.maxByOrNull { it.updatedAtMillis }?.id, Conversations.sorted(found))
    }

    /** The conversation folders on disk, read back into headers (counts of tasks are not kept there). */
    private fun folders(): List<ConversationHeader> =
        root.listFiles().orEmpty().filter { it.isDirectory && Conversations.validId(it.name) }.mapNotNull { d ->
            val chat = readOrNull(File(d, "chat.json"))?.let(ChatArchive::decode).orEmpty()
            val context = readOrNull(File(d, "context.json"))?.let(SavedConversation::decode).orEmpty()
            val task = readOrNull(File(d, "task.json"))?.let(TaskSnapshot::decode)
            val time = d.listFiles().orEmpty().maxOfOrNull { it.lastModified() } ?: d.lastModified()
            Conversations.migrated(d.name, chat, context, task, emptyList(), time, time)
        }

    /**
     * No index yet: the first start of this version (the earlier single conversation, or nothing).
     * Folders may exist already, from a session whose first start failed to migrate (it wrote no
     * index then, see [unopened]): they are listed too, next to the migrated one.
     */
    private fun migrate(): ConversationIndex {
        val existing = folders()
        fun indexOf(list: List<ConversationHeader>) =
            ConversationIndex(list.maxByOrNull { it.updatedAtMillis }?.id, Conversations.sorted(list))
        val old = legacy ?: return indexOf(existing).also { if (existing.isNotEmpty()) writeAtomically(indexFile, Conversations.encode(it)) }
        val chatText = readOrNull(old.chat)
        val contextText = readOrNull(old.context)
        val taskText = readOrNull(old.task)
        val chat = chatText?.let(ChatArchive::decode).orEmpty()
        val context = contextText?.let(SavedConversation::decode).orEmpty()
        val task = taskText?.let(TaskSnapshot::decode)
        val records = readOrNull(old.records)?.let(TaskRecord::decodeAll).orEmpty()
        val times = old.all.filter { it.exists() }.map { it.lastModified() }
        val id = Conversations.newId(times.minOrNull()?.takeIf { it > 0 } ?: clock(), existing.map { it.id })
        val header = Conversations.migrated(id, chat, context, task, records, times.minOrNull() ?: 0, times.maxOrNull() ?: clock())
        if (header == null) {
            val index = indexOf(existing)
            writeAtomically(indexFile, Conversations.encode(index))
            old.all.forEach(::deleteWithTmp)
            return index
        }
        val d = File(root, id)
        // Copied as they are (each format is unchanged), then listed, then the old files go.
        chatText?.let { writeAtomically(File(d, "chat.json"), it) }
        contextText?.let { writeAtomically(File(d, "context.json"), it) }
        taskText?.let { writeAtomically(File(d, "task.json"), it) }
        val index = if (existing.isEmpty()) ConversationIndex(id, listOf(header)) else indexOf(existing + header)
        writeAtomically(indexFile, Conversations.encode(index))
        old.all.forEach(::deleteWithTmp)
        return index
    }

    private fun readOrNull(f: File): String? = try {
        if (f.exists()) f.readText() else null
    } catch (e: IOException) {
        null
    }

    private fun deleteWithTmp(f: File) {
        f.delete()
        File(f.parentFile, f.name + ".tmp").delete()
    }
}
