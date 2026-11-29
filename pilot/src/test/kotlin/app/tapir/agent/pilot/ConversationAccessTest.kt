package app.tapir.agent.pilot

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [AppAccess.CONVERSATION]: an app allowed for the rest of the conversation, in memory only. */
class ConversationAccessTest {

    private val chat = AppRef("com.example.chat", "Chat")

    private fun Harness.askLevel() = apply { policy.default = null }

    private fun Harness.task(text: String = "go") {
        brain.thenActions(openApp("Chat")).thenActions(tap(1, 1)).thenActions(finishCall())
        pilot.send(text)
        settle()
    }

    @Test
    fun thisChatCoversTheLaterTasksOfTheConversation() = runTest {
        val h = Harness(this).askLevel()
        h.ui.access = { AppAccess.CONVERSATION }
        h.task()
        h.task("and again")
        h.task("once more")
        assertEquals(listOf(chat), h.ui.accessAsks, "asked once in the conversation")
        assertEquals(List(3) { listOf("open com.example.chat", "tap 1,1") }.flatten(), h.device.actions)
        assertNull(h.policy.levels["com.example.chat"], "not an app level: the settings still say ask every time")
    }

    @Test
    fun anotherConversationAsksAgain() = runTest {
        val h = Harness(this).askLevel()
        h.ui.access = { AppAccess.CONVERSATION }
        h.task()
        h.pilot.switchConversation(FakeStore())
        h.settle()
        h.task()
        assertEquals(listOf(chat, chat), h.ui.accessAsks)
    }

    @Test
    fun aClearedConversationAsksAgain() = runTest {
        val h = Harness(this).askLevel()
        h.ui.access = { AppAccess.CONVERSATION }
        h.task()
        assertTrue(h.pilot.clearConversation())
        h.settle()
        h.task()
        assertEquals(2, h.ui.accessAsks.size)
    }

    @Test
    fun aNoLaterInTheConversationStaysPerTask() = runTest {
        val h = Harness(this).askLevel()
        val answers = ArrayDeque(listOf(AppAccess.NO, AppAccess.CONVERSATION))
        h.ui.access = { answers.removeFirst() }
        h.brain.thenActions(openApp("Chat")).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(emptyList(), h.device.actions)
        h.task("try again")
        assertEquals(2, h.ui.accessAsks.size, "a refusal is for its task only")
        assertEquals(listOf("open com.example.chat", "tap 1,1"), h.device.actions)
    }

    @Test
    fun aForbiddenOrExtraConfirmAppIsNotChangedByIt() = runTest {
        val h = Harness(this).askLevel()
        h.ui.access = { AppAccess.CONVERSATION }
        h.task()
        // The user then sets the app's level in the settings: that level applies, not the chat's allowance.
        h.policy.levels["com.example.chat"] = AppLevel.EXTRA_CONFIRM
        h.task("again")
        assertEquals(1, h.ui.accessAsks.size)
        assertEquals(1, h.ui.confirms.size, "the tap is confirmed in an extra-confirm app")
        h.policy.levels["com.example.chat"] = AppLevel.FORBIDDEN
        h.brain.thenActions(openApp("Chat")).thenActions(finishCall())
        h.pilot.send("once more")
        h.settle()
        assertEquals(4, h.device.actions.size, "not opened")
    }
}
