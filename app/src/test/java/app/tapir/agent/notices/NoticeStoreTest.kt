package app.tapir.agent.notices

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class NoticeStoreTest {
    private fun event(id: Long, read: Boolean = false, kind: NoticeKind = NoticeKind.QUESTION) =
        NoticeEvent(id, 1_700_000_000_000 + id, kind, "Which one? \"A\" or B\nor 다른 것", read)

    @Test
    fun roundTripAndUnreadableEntries() {
        val list = listOf(event(3), event(2, read = true, kind = NoticeKind.DONE), event(1, kind = NoticeKind.PAUSED))
        assertEquals(list, NoticeEvent.decodeAll(NoticeEvent.encodeAll(list)))
        assertTrue(NoticeEvent.decodeAll("not json").isEmpty())
        assertTrue(NoticeEvent.decodeAll("{\"v\":99,\"events\":[]}").isEmpty())
        val mixed = "{\"v\":1,\"events\":[{\"id\":1,\"time\":5,\"kind\":\"martian\",\"text\":\"x\",\"read\":false}," +
            "{\"id\":\"2\",\"time\":5,\"kind\":\"done\",\"text\":\"x\"},{\"id\":3,\"time\":5,\"kind\":\"not_done\",\"text\":\"Book\"}]}"
        assertEquals(listOf(NoticeEvent(3, 5, NoticeKind.NOT_DONE, "Book", read = false)), NoticeEvent.decodeAll(mixed))
    }

    @Test
    fun theNewest200AreKept() {
        var list = emptyList<NoticeEvent>()
        for (i in 1L..205L) list = NoticeEvent.added(list, event(i))
        assertEquals(200, list.size)
        assertEquals(205L, list.first().id, "newest first")
        assertEquals(6L, list.last().id)
        val many = (1L..250L).map { event(it) }
        assertEquals(200, NoticeEvent.decodeAll(NoticeEvent.encodeAll(many)).size)
    }

    @Test
    fun markingAllRead() {
        val list = listOf(event(2), event(1, read = true))
        assertTrue(NoticeEvent.allRead(list).all { it.read })
        val read = NoticeEvent.allRead(list)
        assertSame(read, NoticeEvent.allRead(read), "nothing to change")
    }

    @Test
    fun noTextInToString() {
        assertFalse("Which" in event(1).toString())
    }

    @Test
    fun storeAddsReadsBackMarksReadAndClears() = runTest {
        val dir = Files.createTempDirectory(java.io.File("build/tmp").apply { mkdirs() }.toPath(), "notices").toFile()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        var now = 1_000L
        try {
            val file = dir.resolve("records/notices.json")
            val store = NoticeStore(file, scope, io = dispatcher, clock = { now })
            advanceUntilIdle()
            assertTrue(store.events.value.isEmpty())
            val a = store.add(NoticeKind.QUESTION, "Which one?")
            val b = store.add(NoticeKind.DONE, "Book a table") // same millisecond: still a new id
            store.add(NoticeKind.PAUSED, "Paused", read = true)
            assertTrue(b.id > a.id)
            assertEquals(2, store.unreadCount.value)
            assertEquals(listOf(NoticeKind.PAUSED, NoticeKind.DONE, NoticeKind.QUESTION), store.events.value.map { it.kind })
            advanceUntilIdle()

            now = 2_000L
            val again = NoticeStore(file, scope, io = dispatcher, clock = { now })
            advanceUntilIdle()
            assertEquals(store.events.value, again.events.value)
            assertEquals(2, again.unreadCount.value)
            assertTrue(again.add(NoticeKind.CONFIRM, "Pay").id > store.events.value.maxOf { it.id })

            again.markAllRead()
            assertEquals(0, again.unreadCount.value)
            advanceUntilIdle()
            assertTrue(NoticeEvent.decodeAll(file.readText()).all { it.read })

            again.clear()
            advanceUntilIdle()
            assertTrue(again.events.value.isEmpty())
            assertEquals(0, again.unreadCount.value)
            assertTrue(NoticeEvent.decodeAll(if (file.exists()) file.readText() else "").isEmpty())
            assertFalse(java.io.File(file.parentFile, file.name + ".tmp").exists())
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun noticesKeepTheirConversationAndGoWithIt() = runTest {
        val dir = Files.createTempDirectory(java.io.File("build/tmp").apply { mkdirs() }.toPath(), "notices").toFile()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val file = dir.resolve("records/notices.json")
            val store = NoticeStore(file, scope, io = dispatcher, clock = { 1_000L })
            advanceUntilIdle()
            store.add(NoticeKind.DONE, "One", conversation = "c1")
            store.add(NoticeKind.DONE, "Two", conversation = "c2")
            store.add(NoticeKind.DONE, "Old")
            advanceUntilIdle()
            assertEquals(listOf(null, "c2", "c1"), NoticeEvent.decodeAll(file.readText()).map { it.conversation })
            store.removeConversation("c1")
            advanceUntilIdle()
            assertEquals(listOf(null, "c2"), store.events.value.map { it.conversation })
            assertEquals(listOf(null, "c2"), NoticeEvent.decodeAll(file.readText()).map { it.conversation })
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }
}
