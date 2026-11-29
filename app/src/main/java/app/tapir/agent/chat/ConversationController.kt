package app.tapir.agent.chat

import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.TaskStore
import app.tapir.agent.ui.chat.ChatItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What switching conversations needs of the pilot (and of the agent screen, for a stop). */
internal interface ConversationPilot {
    val state: StateFlow<PilotState>

    /** Stops the task as the chat's Stop does (its record is written) and closes the agent screen. */
    fun stopTask()

    /** See [app.tapir.agent.pilot.Pilot.switchConversation]. */
    fun switchConversation(store: TaskStore)
}

/**
 * Which conversation is open, and switching between them. [ChatSession] stays the one owner of
 * what is shown; this puts a saved conversation into it, and the matching store under the pilot.
 *
 * - A new conversation is empty and has an id, but is saved and listed only from its first message.
 * - Only one task exists at a time: switching (to another or a new conversation, or deleting the
 *   open one) stops a task that runs, waits or is paused first. The caller asks the user before.
 * - The chat is saved to the open conversation's folder at most every [saveDelayMillis].
 *
 * Main thread.
 */
internal class ConversationController(
    private val scope: CoroutineScope,
    private val store: ConversationStore,
    private val chat: ChatSession,
    private val pilot: ConversationPilot,
    private val clock: () -> Long = System::currentTimeMillis,
    private val saveDelayMillis: Long = 400,
) {
    private val _current = MutableStateFlow(Conversations.newId(clock(), emptyList()))

    /** The open conversation (listed once it has a message). */
    val current: StateFlow<String> = _current.asStateFlow()

    /** Listed conversations, newest first. */
    val headers: StateFlow<List<ConversationHeader>> get() = store.headers

    private val started = CompletableDeferred<Unit>()

    /** Suspends until [start] has opened the conversation open last (the list is read by then). */
    suspend fun awaitStarted() = started.await()

    /** Saves, switches and deletes one after the other, so a chat is never written to another's folder. */
    private val lock = Mutex()

    /** The pilot's store for the conversation open before [start] (the pilot is built first). */
    fun initialTaskStore(): TaskStore = store.taskStore(_current.value)

    /** A task runs, waits or is paused here: switching away asks the user first. */
    fun taskInProgress(): Boolean = Conversations.taskInProgress(pilot.state.value)

    /**
     * Opens the conversation that was open last (as after a restart before), migrating the single
     * conversation of earlier versions on the first start; then saves the chat as it changes.
     */
    suspend fun start() {
        val index = store.open()
        val last = index.current?.takeIf { id -> index.conversations.any { it.id == id } }
        lock.withLock {
            // Typed before the list was read: that stays the open (new) conversation.
            if (last != null && chat.items.value.isEmpty() && !taskInProgress()) {
                val items = store.chatFile(last).load()
                _current.value = last
                chat.load(items)
            }
            pilot.switchConversation(store.taskStore(_current.value))
        }
        started.complete(Unit)
        scope.launch {
            chat.items.collect { items -> // a StateFlow: a slow collector gets the newest state
                save(_current.value, items)
                delay(saveDelayMillis)
            }
        }
    }

    /**
     * Opens [id], or a new empty conversation for null. A task in progress is stopped first (the
     * caller asked). Nothing happens for the open conversation, an unknown id, or "new" while the
     * open one is new and empty already.
     */
    suspend fun open(id: String?) {
        if (id != null && (id == _current.value || headers.value.none { it.id == id })) return
        if (id == null && !listed(_current.value) && chat.items.value.isEmpty() && !taskInProgress()) return
        if (taskInProgress()) {
            pilot.stopTask()
            // The pilot reports the end (record, counts: tagged with the open conversation) and
            // writes the stop's lines before its state leaves "in progress" (pinned by :pilot's
            // TaskEndTest), so all of it is in the old conversation once this returns.
            pilot.state.first { !Conversations.taskInProgress(it) }
        }
        lock.withLock {
            val old = _current.value
            // The chat's own reaction to the end (stop button, spinner), not left to its collector's timing.
            chat.settle()
            saveLocked(old, chat.items.value)
            val target = id ?: Conversations.newId(clock(), headers.value.map { it.id } + old)
            val items = if (id != null) store.chatFile(id).load() else emptyList()
            _current.value = target
            chat.load(items)
            store.setCurrent(target)
            pilot.switchConversation(store.taskStore(target))
        }
    }

    /** Deletes [id]; the open one is replaced by a new empty conversation (its task stopped first). */
    suspend fun delete(id: String) {
        if (id == _current.value) open(null)
        lock.withLock { if (id != _current.value) store.delete(id) }
    }

    /** Deletes every conversation; false (nothing deleted) while a task is in progress. */
    suspend fun deleteAll(): Boolean {
        if (taskInProgress()) return false
        lock.withLock {
            chat.clear()
            store.deleteAll()
            val target = Conversations.newId(clock(), listOf(_current.value))
            _current.value = target
            store.setCurrent(target)
            pilot.switchConversation(store.taskStore(target))
        }
        return true
    }

    /** A task of the open conversation ended: its counts on the list. */
    fun taskEnded(tokens: Long, costUsd: Double?) {
        val id = _current.value
        scope.launch {
            lock.withLock {
                val header = headers.value.firstOrNull { it.id == id }
                    ?: Conversations.afterChange(null, id, chat.items.value, clock())?.takeIf { id == _current.value }
                    ?: return@withLock
                store.put(Conversations.withTask(header, tokens, costUsd, clock()))
            }
        }
    }

    private fun listed(id: String) = headers.value.any { it.id == id }

    private suspend fun save(id: String, items: List<ChatItem>) = lock.withLock {
        // Switched meanwhile: that conversation was saved with the switch.
        if (id == _current.value) saveLocked(id, items)
    }

    private suspend fun saveLocked(id: String, items: List<ChatItem>) {
        val header = headers.value.firstOrNull { it.id == id }
        // Listed with its first message: from then on it is also the one reopened after a restart.
        Conversations.afterChange(header, id, items, clock())?.let { store.put(it, open = id == _current.value) }
        // An empty new conversation leaves nothing behind.
        if (header != null || items.any { it is ChatItem.User }) store.chatFile(id).save(items)
    }
}
