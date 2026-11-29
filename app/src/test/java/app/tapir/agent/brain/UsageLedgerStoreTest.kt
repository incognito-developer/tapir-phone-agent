package app.tapir.agent.brain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class UsageLedgerStoreTest {
    @Test
    fun usageSurvivesARestartKeepsEarlyCallsAndResetsOnlyOnRequest() = runTest {
        val dir = Files.createTempDirectory(java.io.File("build/tmp").apply { mkdirs() }.toPath(), "usage").toFile()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        var today = LocalDate.parse("2026-11-23")
        try {
            val file = dir.resolve("usage/ledger.json")
            file.parentFile.mkdirs()
            file.writeText(UsageLedger().add(today, 100, 0.01).encode())
            val store = UsageLedgerStore(file, scope, io = dispatcher, today = { today })
            // A call before the file was read is kept on top of what the file holds.
            store.add(50, null)
            advanceUntilIdle()
            assertEquals(DayUsage(150, 0.01, 50), store.ledger.value.day(today))
            today = today.plusDays(1)
            store.add(10, 0.002)
            advanceUntilIdle()

            val again = UsageLedgerStore(file, scope, io = dispatcher, today = { today })
            advanceUntilIdle()
            assertEquals(store.ledger.value, again.ledger.value, "after process death")
            assertEquals(DayUsage(10, 0.002, 0), again.ledger.value.day(today))

            again.reset()
            advanceUntilIdle()
            assertEquals(UsageLedger(), again.ledger.value)
            assertFalse(file.exists())
            assertEquals(UsageLedger(), UsageLedgerStore(file, scope, io = dispatcher).also { advanceUntilIdle() }.ledger.value)
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }
}
