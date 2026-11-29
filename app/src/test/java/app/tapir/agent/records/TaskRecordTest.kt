package app.tapir.agent.records

import app.tapir.agent.pilot.BrainFailure
import app.tapir.agent.pilot.PauseReason
import app.tapir.agent.pilot.TaskEnd
import app.tapir.agent.pilot.TaskOutcome
import app.tapir.agent.pilot.TokenUsage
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TaskRecordTest {
    private fun end(outcome: TaskOutcome, pause: PauseReason? = null, title: String? = null) =
        TaskEnd(1_700_000_000_000, 42_000, 7, TokenUsage(1_000, 200, 3_000, 400), outcome, pause, title)

    @Test
    fun theTitleRoundTripsAndOlderRecordsWithoutItStillLoad() {
        val r = TaskRecord.of(end(TaskOutcome.SUCCESS, title = " Book a table for two "), "Claude", "m", "virtual", null)
        assertEquals("Book a table for two", r.title)
        assertTrue("\"title\":\"Book a table for two\"" in r.encode())
        assertEquals(r, TaskRecord.decode(r.encode()))
        // A line written before titles were kept.
        val old = r.copy(title = null).encode()
        assertFalse("title" in old)
        val decoded = TaskRecord.decode(old)!!
        assertNull(decoded.title)
        assertEquals(r.copy(title = null), decoded)
        // Quotes, new lines and non-Latin text stay one JSON line.
        val tricky = r.copy(title = "\"예약\" 해 줘\nnow")
        assertFalse('\n' in tricky.encode())
        assertEquals(tricky, TaskRecord.decode(tricky.encode()))
        // No card, no title; a blank one reads as none.
        assertNull(TaskRecord.of(end(TaskOutcome.STOPPED, title = "  "), "Claude", "m", "virtual", null).title)
        assertNull(TaskRecord.decode(r.encode().replace("Book a table for two", " "))!!.title)
    }

    @Test
    fun recordRoundTripsAsOneJsonLine() {
        val r = TaskRecord.of(end(TaskOutcome.SUCCESS), "Claude", "claude-opus-5-5", "virtual", 0.125)
        val line = r.encode()
        assertFalse('\n' in line)
        assertEquals(r, TaskRecord.decode(line))
        assertEquals("success", r.outcome)
        assertNull(r.reason)
        val local = TaskRecord.of(end(TaskOutcome.STOPPED), "Local", null, "direct", null)
        assertEquals(local, TaskRecord.decode(local.encode()))
        assertFalse("costUsd" in local.encode() || "model" in local.encode())
    }

    @Test
    fun outcomesAndReasonCodes() {
        assertEquals("failed", TaskRecord.of(end(TaskOutcome.FAILED), "OpenAi", "m", "virtual", null).outcome)
        val error = TaskRecord.of(end(TaskOutcome.ERROR), "OpenAi", "m", "virtual", null)
        assertEquals("failed" to "internal_error", error.outcome to error.reason)
        val paused = TaskRecord.of(end(TaskOutcome.PAUSED, PauseReason.BrainFailed(BrainFailure.RATE_LIMITED)), "Claude", "m", "virtual", null)
        assertEquals("paused" to "brain_rate_limited", paused.outcome to paused.reason)
        // The model's own words never reach a record.
        assertEquals("no_action", TaskRecord.pauseCode(PauseReason.NoAction("open my bank app")))
        assertEquals("refused", TaskRecord.pauseCode(PauseReason.Refused("secret text")))
        assertEquals("token_budget", TaskRecord.pauseCode(PauseReason.TokenBudget))
        assertEquals("secret_step", TaskRecord.pauseCode(PauseReason.SecretStep))
        assertEquals("left_waiting", TaskRecord.pauseCode(PauseReason.LeftWaiting))
        assertEquals("spend_cycle_money", TaskRecord.pauseCode(PauseReason.SpendingLimit(app.tapir.agent.pilot.SpendLimit.CYCLE_MONEY)))
    }

    @Test
    fun garbageLinesAreSkippedAndOnlyTheNewest500Kept() {
        val r = TaskRecord.of(end(TaskOutcome.SUCCESS), "Claude", "m", "virtual", null)
        val text = "not json\n{\"v\":99}\n\n" + r.encode() + "\n{\"v\":1,\"steps\":\"x\"}\n"
        assertEquals(listOf(r), TaskRecord.decodeAll(text))
        val many = List(510) { r.copy(steps = it) }
        val kept = TaskRecord.decodeAll(TaskRecord.encodeAll(many))
        assertEquals(500, kept.size)
        assertEquals(10, kept.first().steps)
        assertEquals(509, kept.last().steps)
    }

    @Test
    fun storeAppendsCountsAndClears() = runTest {
        val dir = Files.createTempDirectory(java.io.File("build/tmp").apply { mkdirs() }.toPath(), "records").toFile() // in the module, not /tmp
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val file = dir.resolve("records/tasks.jsonl")
            val store = TaskRecordStore(file, scope, io = dispatcher)
            advanceUntilIdle()
            assertEquals(0, store.count.value)
            val r = TaskRecord.of(end(TaskOutcome.SUCCESS), "Claude", "m", "virtual", null)
            store.add(r)
            store.add(r.copy(steps = 1))
            advanceUntilIdle()
            assertEquals(2, store.count.value)
            assertEquals(listOf(7, 1), store.records.value.map { it.steps }, "oldest first")
            assertEquals(2, TaskRecord.decodeAll(file.readText()).size)
            assertEquals(2, TaskRecordStore(file, scope, io = dispatcher).also { advanceUntilIdle() }.count.value)
            store.clear()
            assertEquals(0, store.count.value)
            assertTrue(store.records.value.isEmpty())
            assertFalse(file.exists())
            assertTrue(dir.resolve("records").listFiles().orEmpty().isEmpty(), "no temporary file left")
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun aDeletedConversationTakesItsRecordsAlongAndTheIdRoundTrips() = runTest {
        val dir = Files.createTempDirectory(java.io.File("build/tmp").apply { mkdirs() }.toPath(), "records").toFile() // in the module, not /tmp
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val file = dir.resolve("records/tasks.jsonl")
            val store = TaskRecordStore(file, scope, io = dispatcher)
            advanceUntilIdle()
            val r = TaskRecord.of(end(TaskOutcome.SUCCESS), "Claude", "m", "virtual", null, conversation = "c1")
            assertEquals("c1", TaskRecord.decode(r.encode())?.conversation)
            store.add(r)
            store.add(r.copy(conversation = "c2"))
            store.add(r.copy(conversation = null)) // from before there were several
            advanceUntilIdle()
            store.removeConversation("c1")
            advanceUntilIdle()
            assertEquals(listOf("c2", null), store.records.value.map { it.conversation })
            assertEquals(listOf("c2", null), TaskRecord.decodeAll(file.readText()).map { it.conversation })
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }
}
