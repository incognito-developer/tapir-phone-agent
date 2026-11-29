package app.tapir.agent.chat

import app.tapir.agent.pilot.HistoryEntry
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.TaskStore
import app.tapir.agent.ui.chat.ChatItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** New conversation, reopening, one task at a time, deleting: on real files in a temp folder. */
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationControllerTest {

    /** The pilot as the chat and the switch see it. */
    private class FakePilot : PilotControls, ConversationPilot {
        override val state = MutableStateFlow<PilotState>(PilotState.Idle)
        val sent = mutableListOf<String>()
        val stores = mutableListOf<TaskStore>()
        var stops = 0

        /** Replaces the instant stop (null: the state goes Idle at once). */
        var onStop: (() -> Unit)? = null
        override fun send(text: String) {
            sent += text
        }
        override fun continueTask() = Unit
        override fun stop() = stopTask()
        override fun stopTask() {
            stops++
            onStop?.invoke() ?: run { state.value = PilotState.Idle }
        }
        override fun switchConversation(store: TaskStore) {
            stores += store
        }
    }

    private class Env(val scope: CoroutineScope, val root: File, val chat: ChatSession, val pilot: FakePilot, val c: ConversationController, val store: ConversationStore)

    private var time = 1_000L

    private fun runTest(body: suspend TestScope.(Env) -> Unit) = kotlinx.coroutines.test.runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val dir = Files.createTempDirectory(File("build/tmp").apply { mkdirs() }.toPath(), "conv").toFile() // in the module, not /tmp
        try {
            val host = ChatSessionTest.Host(MutableSharedFlow(extraBufferCapacity = 8), MutableStateFlow(false))
            val chat = ChatSession(scope, ChatSessionTest.Texts, host)
            val pilot = FakePilot()
            chat.attach(pilot)
            val store = ConversationStore(File(dir, "conversations"), null, io = dispatcher, clock = { time })
            val c = ConversationController(scope, store, chat, pilot, clock = { time++ })
            scope.launch { c.start() }
            advanceUntilIdle()
            body(Env(scope, dir, chat, pilot, c, store))
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    private fun Env.userTexts() = chat.items.value.filterIsInstance<ChatItem.User>().map { it.text }

    @Test
    fun aNewConversationIsListedFromItsFirstMessage() = runTest { e ->
        assertTrue(e.c.headers.value.isEmpty())
        e.c.open(null)
        advanceUntilIdle()
        assertTrue(e.c.headers.value.isEmpty(), "empty: not saved, not listed")
        e.chat.send("Find a cafe near the station")
        advanceUntilIdle()
        val h = e.c.headers.value.single()
        assertEquals(e.c.current.value, h.id)
        assertEquals("Find a cafe near the station", h.title)
        assertTrue(File(e.root, "conversations/${h.id}/chat.json").exists())
    }

    @Test
    fun newThenReopenShowsTheOldConversationAndItContinuesThere() = runTest { e ->
        e.chat.send("First request")
        advanceUntilIdle()
        val first = e.c.current.value
        e.c.open(null)
        advanceUntilIdle()
        assertTrue(e.chat.items.value.isEmpty())
        val second = e.c.current.value
        assertNotEquals(first, second)
        e.chat.send("Second request")
        advanceUntilIdle()
        assertEquals(listOf(second, first), e.c.headers.value.map { it.id }, "newest first")

        e.c.open(first)
        advanceUntilIdle()
        assertEquals(first, e.c.current.value)
        assertEquals(listOf("First request"), e.userTexts())
        e.chat.send("And a follow-up")
        advanceUntilIdle()
        assertEquals(listOf(first, second), e.c.headers.value.map { it.id }, "a new message moves it up")
        assertEquals(2, e.c.headers.value.first().messages)

        // The pilot works with the store of the conversation shown: its context lands in that folder.
        e.pilot.stores.last().saveConversation(listOf(HistoryEntry(HistoryEntry.Kind.USER, "First request")))
        advanceUntilIdle()
        assertTrue(File(e.root, "conversations/$first/context.json").exists())
        assertFalse(File(e.root, "conversations/$second/context.json").exists())
    }

    @Test
    fun theConversationOpenLastComesBackAfterARestart() = runTest { e ->
        e.chat.send("Remember me")
        advanceUntilIdle()
        val id = e.c.current.value
        // A second process on the same folder.
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val host = ChatSessionTest.Host(MutableSharedFlow(extraBufferCapacity = 8), MutableStateFlow(false))
        val chat = ChatSession(scope, ChatSessionTest.Texts, host)
        val pilot = FakePilot()
        chat.attach(pilot)
        val c = ConversationController(scope, ConversationStore(File(e.root, "conversations"), null, io = StandardTestDispatcher(testScheduler)), chat, pilot)
        scope.launch { c.start() }
        advanceUntilIdle()
        c.awaitStarted()
        assertEquals(id, c.current.value)
        assertEquals(listOf("Remember me"), chat.items.value.filterIsInstance<ChatItem.User>().map { it.text })
        assertEquals(1, pilot.stores.size, "the pilot gets that conversation's store (and restores its task)")
        scope.cancel()
    }

    @Test
    fun switchingStopsATaskInProgressFirst() = runTest { e ->
        e.chat.send("Long task")
        advanceUntilIdle()
        e.pilot.state.value = PilotState.Paused(app.tapir.agent.pilot.PauseReason.Repeating)
        assertTrue(e.c.taskInProgress())
        e.c.open(null)
        advanceUntilIdle()
        assertEquals(1, e.pilot.stops)
        assertTrue(e.chat.items.value.isEmpty())
    }

    /**
     * A stop during a switch, the way the real pilot does it: later, from its own coroutine, the
     * end reported and the stop's line written before the state leaves "in progress".
     */
    @Test
    fun aTaskStoppedByASwitchEndsInTheOldConversation() = runTest { e ->
        e.chat.send("Long task")
        advanceUntilIdle()
        val old = e.c.current.value
        val card = e.chat.startTask("Long task")
        e.pilot.state.value = PilotState.Working(2, "x")
        advanceUntilIdle()
        var taggedWith: String? = null
        e.pilot.onStop = {
            e.scope.launch {
                kotlinx.coroutines.delay(50)
                card.finish(success = false)
                taggedWith = e.c.current.value // what TapirApp's onTaskEnded tags the record with
                e.c.taskEnded(tokens = 300, costUsd = 0.01)
                e.chat.say("Stopped after 2 steps")
                e.pilot.state.value = PilotState.Idle
            }
        }
        e.c.open(null)
        advanceUntilIdle()
        assertEquals(old, taggedWith)
        val h = e.c.headers.value.single { it.id == old }
        assertEquals(1, h.tasks)
        assertEquals(300, h.tokens)
        assertNotEquals(old, e.c.current.value)
        assertTrue(e.chat.items.value.isEmpty(), "no stray lines in the new conversation")
        val saved = ChatArchive.decode(File(e.root, "conversations/$old/chat.json").readText())
        assertTrue(saved.any { it is ChatItem.Agent && it.text == "Stopped after 2 steps" })
        assertTrue(saved.none { it is ChatItem.Task && it.running })
        assertTrue(saved.none { it is ChatItem.Choices }, "no stop button left behind")
    }

    @Test
    fun theOpenConversationIsNotOpenedAgainAndUnknownIdsAreIgnored() = runTest { e ->
        e.chat.send("Hello")
        advanceUntilIdle()
        val id = e.c.current.value
        val switches = e.pilot.stores.size
        e.c.open(id)
        e.c.open("c404")
        advanceUntilIdle()
        assertEquals(id, e.c.current.value)
        assertEquals(switches, e.pilot.stores.size)
        e.c.open(null)
        advanceUntilIdle()
        val fresh = e.c.current.value
        e.c.open(null)
        advanceUntilIdle()
        assertEquals(fresh, e.c.current.value, "already a new, empty conversation")
    }

    @Test
    fun aTaskEndedAddsToTheOpenConversationsCounts() = runTest { e ->
        e.chat.send("Order")
        advanceUntilIdle()
        e.c.taskEnded(tokens = 1_200, costUsd = 0.05)
        advanceUntilIdle()
        val h = e.c.headers.value.single()
        assertEquals(1, h.tasks)
        assertEquals(1_200, h.tokens)
        assertEquals(0.05, h.costUsd)
    }

    @Test
    fun deletingOneLeavesTheOthersAndDeletingTheOpenOneLeavesANewEmptyOne() = runTest { e ->
        e.chat.send("Keep")
        advanceUntilIdle()
        val keep = e.c.current.value
        e.c.open(null)
        e.chat.send("Drop")
        advanceUntilIdle()
        val drop = e.c.current.value
        e.c.delete(drop)
        advanceUntilIdle()
        assertEquals(listOf(keep), e.c.headers.value.map { it.id })
        assertFalse(File(e.root, "conversations/$drop").exists())
        assertNotEquals(drop, e.c.current.value)
        assertTrue(e.chat.items.value.isEmpty())
        e.c.delete(keep)
        advanceUntilIdle()
        assertTrue(e.c.headers.value.isEmpty())
    }

    @Test
    fun deletingTheOpenConversationWithATaskInProgressStopsTheTaskFirst() = runTest { e ->
        e.chat.send("Busy")
        advanceUntilIdle()
        val busy = e.c.current.value
        e.pilot.state.value = PilotState.Working(3, "x")
        e.c.delete(busy)
        advanceUntilIdle()
        assertEquals(1, e.pilot.stops)
        assertTrue(e.c.headers.value.isEmpty())
        assertNotEquals(busy, e.c.current.value)
        assertTrue(e.chat.items.value.isEmpty())
        assertFalse(File(e.root, "conversations/$busy").exists())
    }

    @Test
    fun deletingAllIsRefusedWhileATaskIsInProgressAndOtherwiseLeavesNothing() = runTest { e ->
        e.chat.send("One")
        advanceUntilIdle()
        e.c.open(null)
        e.chat.send("Two")
        advanceUntilIdle()
        e.pilot.state.value = PilotState.Working(1, "x")
        assertFalse(e.c.deleteAll())
        assertEquals(2, e.c.headers.value.size)
        e.pilot.state.value = PilotState.Idle
        assertTrue(e.c.deleteAll())
        advanceUntilIdle()
        assertTrue(e.c.headers.value.isEmpty())
        assertTrue(e.chat.items.value.isEmpty())
        assertEquals(listOf("index.json"), File(e.root, "conversations").list()?.toList())
        runCurrent()
    }
}
