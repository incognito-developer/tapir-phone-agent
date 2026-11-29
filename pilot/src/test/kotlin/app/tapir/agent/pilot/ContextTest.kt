package app.tapir.agent.pilot

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ContextTest {

    @Test
    fun stablePrefixIsByteIdenticalBetweenStepsUntilTheLogIsSummarised() = runTest {
        val h = Harness(this, PilotConfig(Harness.OWN, logBudgetChars = 400, keepRecentLogLines = 2))
        h.brain.thenActions(openApp("Maps"))
        repeat(8) { h.brain.thenActions(waitCall(1, "Wait for the list ${"x".repeat(20)}")) }
        h.brain.thenActions(finishCall())
        h.brain.thenActions(replyCall("first")) // keeps history non-empty for nothing; unused
        h.pilot.send("find coffee")
        h.settle()

        val steps = h.brain.steps
        val summarisedAt = steps.indexOfFirst { "# Summary of earlier steps" in it.text }
        assertTrue(summarisedAt > 2, "summarised once the log outgrew its budget")
        for (i in 0 until summarisedAt - 1) {
            val a = steps[i]
            val b = steps[i + 1]
            assertEquals(a.system, b.system)
            assertEquals(a.tools, b.tools)
            assertEquals(a.stablePrefix, b.stablePrefix.take(a.stablePrefix.size), "step ${i + 1} -> ${i + 2}")
            assertTrue(b.stablePrefix.size > a.stablePrefix.size)
            assertTrue("<image>" !in b.stablePrefix, "screenshots are never in the stable prefix")
        }
        val before = steps[summarisedAt - 1].stablePrefix
        val after = steps[summarisedAt].stablePrefix
        assertNotEquals(before, after.take(before.size))
    }

    @Test
    fun summaryReplacesTheOlderLinesAndKeepsTheNewestVerbatim() = runTest {
        val h = Harness(this, PilotConfig(Harness.OWN, logBudgetChars = 300, keepRecentLogLines = 2))
        h.brain.thenActions(openApp("Maps"))
        repeat(6) { h.brain.thenActions(waitCall(1, "Wait number $it for the slow list to load")) }
        h.brain.thenActions(finishCall())
        h.pilot.send("go")
        h.settle()

        val summaryCall = h.brain.requests.first { it.tools.isEmpty() }
        assertEquals(SystemPrompt.SUMMARY_RULES, summaryCall.system)
        assertTrue("1. Open the app | open_app(\"Maps\") → done" in summaryCall.text)
        val after = h.brain.requests[h.brain.requests.indexOf(summaryCall) + 1].text
        assertTrue("# Summary of earlier steps\nSUMMARY of the older steps" in after)
        assertTrue("1. Open the app" !in after, "summarised lines left the log")
        val logLines = after.lines().filter { Regex("^\\d+\\. ").containsMatchIn(it) }
        assertEquals(2, logLines.size, "the newest lines stay verbatim")
    }

    @Test
    fun failedSummaryDropsNothing() = runTest {
        val h = Harness(this, PilotConfig(Harness.OWN, logBudgetChars = 100, keepRecentLogLines = 1))
        h.brain.summarise = { BrainResult.Failed(BrainFailure.NETWORK) }
        h.brain.thenActions(openApp("Maps"))
        repeat(4) { h.brain.thenActions(waitCall(1, "Wait for the screen to load fully")) }
        h.brain.thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        val last = h.brain.steps.last().text
        assertTrue("1. Open the app" in last && "5. Wait" in last)
        assertEquals(PilotState.Finished("All done", true), h.pilot.state.value)
    }

    @Test
    fun taskResumesFromTheStore() = runTest {
        val h = Harness(this)
        h.store.saved = TaskSnapshot(
            request = "find coffee",
            title = "find coffee",
            conversation = listOf(HistoryEntry(HistoryEntry.Kind.USER, "hi"), HistoryEntry(HistoryEntry.Kind.AGENT, "Hello")),
            summary = null,
            log = listOf("1. Open Maps | open_app(\"Maps\") → done"),
            memo = listOf("Cafe Blue is 200 m away"),
            additions = emptyList(),
            step = 1,
            stepsSinceContinue = 1,
            activeMillis = 3_000,
            consecutiveFailures = 0,
            budgetTokens = 110,
            usage = TokenUsage(input = 100, output = 10),
            allowedOnce = setOf("com.example.maps"),
            deniedApps = emptySet(),
            handOverOffered = emptySet(),
        )
        h.pilot.restore()
        h.settle()
        assertEquals(PilotState.Paused(PauseReason.Interrupted), h.pilot.state.value)
        assertEquals(TokenUsage(input = 100, output = 10), h.pilot.usage.value)

        h.brain.thenActions(finishCall("Found it"))
        h.pilot.continueTask()
        h.settle()
        val r = h.brain.steps.single()
        assertTrue("User: hi\nTapir: Hello" in r.text)
        assertTrue("1. Open Maps | open_app(\"Maps\") → done" in r.text)
        assertTrue("- Cafe Blue is 200 m away" in r.text)
        assertTrue("This is step 2. Choose the next action." in r.text)
        assertEquals(1, r.images.size, "a fresh screenshot; none was persisted")
        assertEquals("find coffee", h.card.title)
        assertEquals(PilotState.Finished("Found it", true), h.pilot.state.value)
        assertNull(h.store.saved)
    }

    @Test
    fun stateIsPersistedAfterEveryStepWithoutScreenshots() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).then(BrainResult.Failed(BrainFailure.NETWORK))
        h.pilot.send("go")
        h.settle()
        val s = h.store.saved!!
        assertEquals(1, s.step)
        assertEquals(listOf("1. Open the app | open_app(\"Maps\") → done"), s.log)
        assertEquals(TaskSnapshot.decode(s.encode()), s)
        assertTrue("frame-" !in s.encode())
    }

    @Test
    fun snapshotRoundTripsAndRejectsGarbage() {
        val s = TaskSnapshot(
            "req \"quoted\"\nline", null, emptyList(), "sum", listOf("a"), listOf("m"), listOf("x"),
            3, 2, 10, 1, 99, TokenUsage(1, 2, 3, 4), setOf("p"), setOf("q"), setOf("r"),
        )
        assertEquals(s, TaskSnapshot.decode(s.encode()))
        assertNull(TaskSnapshot.decode("not json"))
        assertNull(TaskSnapshot.decode("{\"version\": 99}"))
        assertNull(TaskSnapshot.decode("{\"version\": 1}"))
    }
}
