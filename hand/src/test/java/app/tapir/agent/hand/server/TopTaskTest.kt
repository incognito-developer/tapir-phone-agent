package app.tapir.agent.hand.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TopTaskTest {
    @Test
    fun firstVisibleTaskWins() {
        val tasks = listOf(
            TopTask.Info(visible = false, top = "com.hidden", base = "com.hidden"),
            TopTask.Info(visible = true, top = "com.front", base = "com.base"),
            TopTask.Info(visible = true, top = "com.behind", base = null),
        )
        assertEquals("com.front", TopTask.pick(tasks))
    }

    @Test
    fun unknownVisibilityCountsAsVisibleAndBaseIsTheFallback() {
        assertEquals("com.base", TopTask.pick(listOf(TopTask.Info(visible = null, top = null, base = "com.base"))))
    }

    @Test
    fun nothingShownIsNull() {
        assertNull(TopTask.pick(emptyList()))
        assertNull(TopTask.pick(listOf(TopTask.Info(visible = false, top = "x", base = "x"))))
    }
}
