package app.tapir.agent.ui.chat

import kotlin.test.Test
import kotlin.test.assertEquals

/** Which steps a task card shows, in the conversation and in the floating panel. */
class TaskCardStepsTest {
    private val steps = (1..5).map { TaskStep("s$it", done = it < 5) }
    private fun task(running: Boolean) = ChatItem.Task("t", "Book", steps, running = running)
    private fun List<TaskStep>.texts() = map { it.text }

    @Test
    fun inTheConversationARunningTaskShowsItsLatestThreeAndAFinishedOneUnfolds() {
        assertEquals(listOf("s3", "s4", "s5"), shownSteps(task(running = true), unfolded = false, foldsToLatest = false).texts())
        assertEquals(emptyList(), shownSteps(task(running = false), unfolded = false, foldsToLatest = false).texts())
        assertEquals(steps, shownSteps(task(running = false), unfolded = true, foldsToLatest = false))
    }

    @Test
    fun inThePanelEveryTaskFoldsToItsLatestStepAndATapShowsThemAll() {
        for (running in listOf(true, false)) {
            assertEquals(listOf("s5"), shownSteps(task(running), unfolded = false, foldsToLatest = true).texts())
            assertEquals(steps, shownSteps(task(running), unfolded = true, foldsToLatest = true))
        }
        assertEquals(emptyList(), shownSteps(ChatItem.Task("t", "Book", emptyList(), running = true), unfolded = false, foldsToLatest = true))
    }
}
