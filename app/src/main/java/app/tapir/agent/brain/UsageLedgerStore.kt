package app.tapir.agent.brain

import app.tapir.agent.records.writeAtomically
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.LocalDate

/**
 * [UsageLedger] in one app-private file, kept apart from the conversation and the task records
 * (deleting those leaves it; only [reset] clears it). Changes show at once; the file is read and
 * written atomically on [io]. Calls added before the file was read are kept on top of it.
 */
internal class UsageLedgerStore(
    private val file: File,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val today: () -> LocalDate = LocalDate::now,
    private val onProblem: (String) -> Unit = {},
) {
    private val lock = Mutex()
    private val _ledger = MutableStateFlow(UsageLedger())
    val ledger: StateFlow<UsageLedger> = _ledger.asStateFlow()

    /** Calls added before the file was read (null once it has been). */
    private var early: MutableList<Triple<LocalDate, Long, Double?>>? = mutableListOf()

    init {
        scope.launch {
            lock.withLock {
                val saved = withContext(io) { read() }
                synchronized(this@UsageLedgerStore) {
                    val pending = early.orEmpty()
                    early = null
                    _ledger.value = pending.fold(saved) { l, (d, t, usd) -> l.add(d, t, usd) }
                }
                if (pending()) write()
            }
        }
    }

    private var dirty = false

    private fun pending() = synchronized(this) { dirty.also { dirty = false } }

    /** One call's tokens and estimated cost (null: no price) on today's date. */
    fun add(tokens: Long, usd: Double?) {
        if (tokens <= 0 && (usd == null || usd <= 0.0)) return
        val date = today()
        val loaded = synchronized(this) {
            early?.add(Triple(date, tokens, usd))
            _ledger.value = _ledger.value.add(date, tokens, usd)
            dirty = true
            early == null
        }
        if (loaded) save()
    }

    /** Forgets all usage (the user's "Reset usage"). */
    suspend fun reset() {
        lock.withLock {
            synchronized(this) {
                early?.clear()
                _ledger.value = UsageLedger()
                dirty = false
            }
            withContext(io) {
                file.delete()
                File(file.parentFile, file.name + ".tmp").delete()
            }
        }
    }

    private fun save() {
        scope.launch { lock.withLock { if (pending()) write() } }
    }

    /** Writes the newest state (taken under the lock, so writes never go backwards). */
    private suspend fun write() {
        val text = _ledger.value.encode()
        withContext(io) {
            try {
                writeAtomically(file, text)
            } catch (e: IOException) {
                onProblem("usage not saved: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun read(): UsageLedger = try {
        if (file.exists()) UsageLedger.decode(file.readText()) else UsageLedger()
    } catch (e: IOException) {
        UsageLedger()
    }
}
