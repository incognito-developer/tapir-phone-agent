package app.tapir.agent.chat

import app.tapir.agent.ui.chat.ChatItem
import app.tapir.agent.ui.chat.Choice
import app.tapir.agent.ui.chat.ConfirmAnswer
import app.tapir.agent.ui.chat.TaskStep
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChatArchiveTest {
    @Test
    fun keptItemsRoundTripAndPendingOnesAreWithdrawn() {
        val items = listOf(
            ChatItem.User("u0", "Find coffee \"nearby\"\nplease"),
            ChatItem.Thought("th1", "The map is open"),
            ChatItem.Task("t2", "Find coffee", listOf(TaskStep("Opened Maps", true), TaskStep("Searching", false)), running = true, footnote = "12k tokens"),
            ChatItem.Confirm("k3", "Tap Pay", "pays money", "Bank", target = null, answer = ConfirmAnswer.Denied),
            ChatItem.Confirm("k4", "Tap Send", null, null, target = null, answer = null),
            ChatItem.HandOver("h5", "Your turn", "Log in", waiting = false),
            ChatItem.HandOver("h6", "Your turn", "Log in", waiting = true),
            ChatItem.Choices("c7", listOf(Choice("sys:continue", "Continue", primary = true))),
            ChatItem.Agent("a8", "Done."),
        )
        val back = ChatArchive.decode(ChatArchive.encode(items))
        assertEquals(
            listOf(
                items[0],
                items[1],
                (items[2] as ChatItem.Task).copy(running = false),
                items[3],
                items[5],
                items[8],
            ),
            back,
        )
        assertEquals(9L, ChatArchive.nextId(back))
    }

    @Test
    fun anApprovalForTheTaskIsKeptAsSuch() {
        val item = ChatItem.Confirm("k1", "Tap Buy", null, "Shop", target = null, answer = ConfirmAnswer.ApprovedForTask, offerTask = true)
        assertEquals(listOf(item.copy(offerTask = false)), ChatArchive.decode(ChatArchive.encode(listOf(item))))
    }

    @Test
    fun anAgentLinesDetailIsKeptAndOldItemsWithoutOneStillLoad() {
        val items = listOf(ChatItem.Agent("a1", "Paused.", "Details from the service: BadRequest http=400: bad"), ChatItem.Agent("a2", "Hi"))
        assertEquals(items, ChatArchive.decode(ChatArchive.encode(items)))
        val old = ChatArchive.encode(listOf(ChatItem.Agent("a3", "Old"))).replace(",\"detail\":null", "")
        assertEquals(listOf(ChatItem.Agent("a3", "Old")), ChatArchive.decode(old))
    }

    @Test
    fun onlyTheNewest2000AreKept() {
        val items = List(2_100) { ChatItem.Agent("a$it", "m$it") }
        val back = ChatArchive.decode(ChatArchive.encode(items))
        assertEquals(2_000, back.size)
        assertEquals("a100", back.first().id)
        assertEquals("a2099", back.last().id)
    }

    @Test
    fun brokenTextIsAnEmptyChat() {
        assertTrue(ChatArchive.decode(null).isEmpty())
        assertTrue(ChatArchive.decode("{").isEmpty())
        assertTrue(ChatArchive.decode("{\"version\":5,\"items\":[]}").isEmpty())
        val mixed = "{\"version\":1,\"items\":[{\"type\":\"user\",\"id\":\"u1\",\"text\":\"hi\"},{\"type\":\"nope\",\"id\":\"x\"},3]}"
        assertEquals(listOf<ChatItem>(ChatItem.User("u1", "hi")), ChatArchive.decode(mixed))
        assertEquals(0L, ChatArchive.nextId(emptyList()))
    }

    @Test
    fun fileSavesLoadsAndClears() = runTest {
        val dir = Files.createTempDirectory(java.io.File("build/tmp").apply { mkdirs() }.toPath(), "chat").toFile() // in the module, not /tmp
        try {
            val file = dir.resolve("chat/conversation.json")
            val store = ChatArchiveFile(file, io = StandardTestDispatcher(testScheduler))
            assertTrue(store.load().isEmpty())
            store.save(listOf(ChatItem.User("u0", "hi")))
            assertEquals(listOf<ChatItem>(ChatItem.User("u0", "hi")), store.load())
            assertFalse(dir.resolve("chat/conversation.json.tmp").exists())
            store.clear()
            assertFalse(file.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
