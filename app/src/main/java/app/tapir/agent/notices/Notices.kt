package app.tapir.agent.notices

import app.tapir.agent.records.writeAtomically
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException

/** What an inbox entry is about. */
internal enum class NoticeKind {
    QUESTION,
    CONFIRM,
    APP_ACCESS,
    HAND_OVER,
    PAUSED,
    DONE,
    NOT_DONE;

    /** The agent waits for the user (as opposed to a task that finished). */
    val waitsForUser: Boolean get() = this != DONE && this != NOT_DONE
}

/** A system notification's own title and text, where they differ from the inbox entry's. */
internal data class AlertText(val title: String, val text: String)

/** Where the conversation reports something that needs or deserves the user's attention. */
internal fun interface NoticeSink {
    fun notice(kind: NoticeKind, text: String)

    /** As [notice]; a system notification for it says [alert] (null: the kind's title and [text]). */
    fun notice(kind: NoticeKind, text: String, alert: AlertText?) = notice(kind, text)

    companion object {
        val NONE = NoticeSink { _, _ -> }
    }
}

/**
 * One inbox entry. [text] is what the chat showed for it (the question, the action to approve,
 * why the task paused, the task's title); never a screenshot.
 */
internal data class NoticeEvent(
    val id: Long,
    val timeMillis: Long,
    val kind: NoticeKind,
    val text: String,
    val read: Boolean,
    /** The conversation it came from (where its task is); null for events from before there were several. */
    val conversation: String? = null,
) {
    override fun toString(): String = "NoticeEvent(id=$id, kind=$kind, read=$read)" // no text in logs

    companion object {
        private const val VERSION = 1
        const val MAX_EVENTS = 200

        /** The file's text for [events] (newest first), the newest [MAX_EVENTS] kept. Pure. */
        fun encodeAll(events: List<NoticeEvent>): String = buildJsonObject {
            put("v", VERSION)
            put(
                "events",
                buildJsonArray {
                    events.take(MAX_EVENTS).forEach { e ->
                        add(
                            buildJsonObject {
                                put("id", e.id)
                                put("time", e.timeMillis)
                                put("kind", e.kind.name.lowercase())
                                put("text", e.text)
                                put("read", e.read)
                                e.conversation?.let { put("conversation", it) }
                            },
                        )
                    }
                },
            )
        }.toString()

        /** Parses [encodeAll]'s text; unreadable entries are skipped, unreadable text gives none. Pure. */
        fun decodeAll(text: String): List<NoticeEvent> {
            val o = try {
                Json.parseToJsonElement(text) as? JsonObject ?: return emptyList()
            } catch (e: IllegalArgumentException) {
                return emptyList()
            }
            if ((o["v"] as? JsonPrimitive)?.intOrNull != VERSION) return emptyList()
            val list = o["events"] as? JsonArray ?: return emptyList()
            return list.mapNotNull { el ->
                val e = el as? JsonObject ?: return@mapNotNull null
                fun p(key: String) = e[key] as? JsonPrimitive
                val kindName = p("kind")?.takeIf { it.isString }?.content ?: return@mapNotNull null
                NoticeEvent(
                    id = p("id")?.takeIf { !it.isString }?.longOrNull ?: return@mapNotNull null,
                    timeMillis = p("time")?.takeIf { !it.isString }?.longOrNull ?: return@mapNotNull null,
                    kind = NoticeKind.entries.firstOrNull { it.name.lowercase() == kindName } ?: return@mapNotNull null,
                    text = p("text")?.takeIf { it.isString }?.content ?: return@mapNotNull null,
                    read = p("read")?.takeIf { !it.isString }?.booleanOrNull ?: false,
                    conversation = p("conversation")?.takeIf { it.isString }?.content,
                )
            }.take(MAX_EVENTS)
        }

        /** [event] put first, the newest [MAX_EVENTS] kept. Pure. */
        fun added(events: List<NoticeEvent>, event: NoticeEvent): List<NoticeEvent> = (listOf(event) + events).take(MAX_EVENTS)

        /** Everything marked read; the same list if nothing changes. Pure. */
        fun allRead(events: List<NoticeEvent>): List<NoticeEvent> =
            if (events.none { !it.read }) events else events.map { if (it.read) it else it.copy(read = true) }
    }
}

/**
 * The inbox: JSON in app-private storage (excluded from backup), newest [NoticeEvent.MAX_EVENTS]
 * kept, newest first. Changes show at once; the file is written atomically on [io].
 */
internal class NoticeStore(
    private val file: File,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onProblem: (String) -> Unit = {},
) {
    private val lock = Mutex()
    private val _events = MutableStateFlow<List<NoticeEvent>>(emptyList())
    val events: StateFlow<List<NoticeEvent>> = _events.asStateFlow()
    private val _unread = MutableStateFlow(0)
    val unreadCount: StateFlow<Int> = _unread.asStateFlow()
    private var lastId = 0L

    init {
        scope.launch {
            lock.withLock {
                val saved = withContext(io) { read() }
                // Anything added while the file was read is newer.
                set((_events.value + saved).distinctBy { it.id }.take(NoticeEvent.MAX_EVENTS))
                lastId = maxOf(lastId, saved.maxOfOrNull { it.id } ?: 0L)
            }
        }
    }

    fun add(kind: NoticeKind, text: String, read: Boolean = false, conversation: String? = null): NoticeEvent {
        val now = clock()
        val id = maxOf(now, lastId + 1).also { lastId = it }
        val e = NoticeEvent(id, now, kind, text, read, conversation)
        set(NoticeEvent.added(_events.value, e))
        save()
        return e
    }

    fun markAllRead() {
        val now = NoticeEvent.allRead(_events.value)
        if (now === _events.value) return
        set(now)
        save()
    }

    /** Removes the events of conversation [id] (the user deleted it). */
    fun removeConversation(id: String) {
        val kept = _events.value.filterNot { it.conversation == id }
        if (kept.size == _events.value.size) return
        set(kept)
        save()
    }

    suspend fun clear() {
        lock.withLock {
            set(emptyList())
            withContext(io) {
                file.delete()
                File(file.parentFile, file.name + ".tmp").delete()
            }
        }
    }

    private fun set(events: List<NoticeEvent>) {
        _events.value = events
        _unread.value = events.count { !it.read }
    }

    /** Writes the newest state (taken under the lock, so writes never go backwards). */
    private fun save() {
        scope.launch {
            lock.withLock {
                val snapshot = _events.value
                withContext(io) {
                    try {
                        writeAtomically(file, NoticeEvent.encodeAll(snapshot))
                    } catch (e: IOException) {
                        onProblem("notices not saved: ${e.javaClass.simpleName}")
                    }
                }
            }
        }
    }

    private fun read(): List<NoticeEvent> = try {
        if (file.exists()) NoticeEvent.decodeAll(file.readText()) else emptyList()
    } catch (e: IOException) {
        emptyList()
    }
}
