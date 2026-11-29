package app.tapir.agent.records

import app.tapir.agent.pilot.PauseReason
import app.tapir.agent.pilot.TaskEnd
import app.tapir.agent.pilot.TaskOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException

/**
 * One task's measurements, kept only on this phone. Of the request only [title] (the task card's
 * title, the owner's decision); no screen content and no app names.
 *
 * @param provider [app.tapir.agent.ui.settings.BrainProvider] name; [model] its model id (null if unknown).
 * @param mode "virtual" or "direct".
 * @param costUsd the estimated cost from the price table; null when a call had no price (or on-device).
 * @param outcome "success", "failed", "stopped" or "paused"; [reason] a code for why it paused
 *   (or "internal_error" for a failure by an internal error), else null.
 */
internal data class TaskRecord(
    val startedAtMillis: Long,
    val workedMillis: Long,
    val provider: String,
    val model: String?,
    val mode: String,
    val steps: Int,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
    val costUsd: Double?,
    val outcome: String,
    val reason: String?,
    /** The task card's title; null for records written before titles were kept, or without a card. */
    val title: String? = null,
    /** The conversation the task belonged to; null for records written before there were several. */
    val conversation: String? = null,
) {
    /** One JSON line. */
    fun encode(): String = buildJsonObject {
        put("v", VERSION)
        put("startedAt", startedAtMillis)
        put("workedMillis", workedMillis)
        put("provider", provider)
        model?.let { put("model", it) }
        put("mode", mode)
        put("steps", steps)
        put("input", inputTokens)
        put("output", outputTokens)
        put("cacheRead", cacheReadTokens)
        put("cacheWrite", cacheWriteTokens)
        costUsd?.let { put("costUsd", it) }
        put("outcome", outcome)
        reason?.let { put("reason", it) }
        title?.let { put("title", it) }
        conversation?.let { put("conversation", it) }
    }.toString()

    companion object {
        private const val VERSION = 1

        /** Null for a line that is not a record of this version. */
        fun decode(line: String): TaskRecord? {
            val o = try {
                Json.parseToJsonElement(line) as? JsonObject ?: return null
            } catch (e: IllegalArgumentException) {
                return null
            }
            fun p(key: String) = o[key] as? JsonPrimitive
            fun str(key: String) = p(key)?.takeIf { it.isString }?.content
            fun long(key: String) = p(key)?.takeIf { !it.isString }?.longOrNull
            if (p("v")?.intOrNull != VERSION) return null
            return TaskRecord(
                startedAtMillis = long("startedAt") ?: return null,
                workedMillis = long("workedMillis") ?: return null,
                provider = str("provider") ?: return null,
                model = str("model"),
                mode = str("mode") ?: return null,
                steps = p("steps")?.takeIf { !it.isString }?.intOrNull ?: return null,
                inputTokens = long("input") ?: return null,
                outputTokens = long("output") ?: return null,
                cacheReadTokens = long("cacheRead") ?: return null,
                cacheWriteTokens = long("cacheWrite") ?: return null,
                costUsd = p("costUsd")?.takeIf { !it.isString }?.doubleOrNull,
                outcome = str("outcome") ?: return null,
                reason = str("reason"),
                title = str("title")?.takeIf { it.isNotBlank() },
                conversation = str("conversation"),
            )
        }

        /** The record of [end]. Pure. */
        fun of(end: TaskEnd, provider: String, model: String?, mode: String, costUsd: Double?, conversation: String? = null): TaskRecord = TaskRecord(
            startedAtMillis = end.startedAtMillis,
            workedMillis = end.workedMillis,
            provider = provider,
            model = model,
            mode = mode,
            steps = end.steps,
            inputTokens = end.usage.input,
            outputTokens = end.usage.output,
            cacheReadTokens = end.usage.cacheRead,
            cacheWriteTokens = end.usage.cacheWrite,
            costUsd = costUsd,
            outcome = when (end.outcome) {
                TaskOutcome.SUCCESS -> "success"
                TaskOutcome.FAILED, TaskOutcome.ERROR -> "failed"
                TaskOutcome.STOPPED -> "stopped"
                TaskOutcome.PAUSED -> "paused"
            },
            reason = when (end.outcome) {
                TaskOutcome.ERROR -> "internal_error"
                TaskOutcome.PAUSED -> end.pauseReason?.let(::pauseCode)
                else -> null
            },
            title = end.title?.trim()?.takeIf { it.isNotEmpty() },
            conversation = conversation,
        )

        /** A stable code for why a task paused (never the model's own text). Pure. */
        fun pauseCode(reason: PauseReason): String = when (reason) {
            is PauseReason.BrainFailed -> "brain_" + reason.failure.name.lowercase()
            PauseReason.StepLimit -> "step_limit"
            PauseReason.TimeLimit -> "time_limit"
            PauseReason.FailureLimit -> "failure_limit"
            PauseReason.TokenBudget -> "token_budget"
            is PauseReason.SpendingLimit -> "spend_" + reason.limit.name.lowercase()
            PauseReason.Repeating -> "repeating"
            PauseReason.ScreenTurning -> "screen_turning"
            is PauseReason.NoAction -> "no_action"
            is PauseReason.Refused -> "refused"
            PauseReason.ScreenGone -> "screen_gone"
            PauseReason.Interrupted -> "interrupted"
            PauseReason.SecretStep -> "secret_step"
            PauseReason.LeftWaiting -> "left_waiting"
        }

        /** Parses a JSON-lines file's text, skipping unreadable lines, newest last. Pure. */
        fun decodeAll(text: String): List<TaskRecord> = text.lineSequence().filter { it.isNotBlank() }.mapNotNull(::decode).toList()

        /** The JSON-lines text of the newest [keep] of [records]. Pure. */
        fun encodeAll(records: List<TaskRecord>, keep: Int = MAX_RECORDS): String =
            records.takeLast(keep).joinToString("") { it.encode() + "\n" }

        const val MAX_RECORDS = 500
    }
}

/** Writes [text] to a temporary file and renames it over [file], so a crash leaves the old file. */
internal fun writeAtomically(file: File, text: String) {
    file.parentFile?.mkdirs()
    val tmp = File(file.parentFile, file.name + ".tmp")
    tmp.writeText(text)
    if (!tmp.renameTo(file)) {
        file.delete()
        if (!tmp.renameTo(file)) throw IOException("rename failed")
    }
}

/**
 * The task records as JSON lines in app-private storage (excluded from backup), newest
 * [TaskRecord.MAX_RECORDS] kept. File work runs on [io]; [records] (oldest first) and [count]
 * follow the file.
 */
internal class TaskRecordStore(
    private val file: File,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val onProblem: (String) -> Unit = {},
) {
    private val lock = Mutex()
    private val _records = MutableStateFlow<List<TaskRecord>>(emptyList())
    val records: StateFlow<List<TaskRecord>> = _records.asStateFlow()
    private val _count = MutableStateFlow(0)
    val count: StateFlow<Int> = _count.asStateFlow()

    init {
        scope.launch { lock.withLock { publish(withContext(io) { read() }) } }
    }

    fun add(record: TaskRecord) {
        scope.launch {
            lock.withLock {
                publish(
                    withContext(io) {
                        val all = (read() + record).takeLast(TaskRecord.MAX_RECORDS)
                        try {
                            writeAtomically(file, TaskRecord.encodeAll(all))
                        } catch (e: IOException) {
                            onProblem("task record not saved: ${e.javaClass.simpleName}")
                        }
                        all
                    },
                )
            }
        }
    }

    /** Removes the records of conversation [id] (the user deleted it). */
    suspend fun removeConversation(id: String) {
        lock.withLock {
            publish(
                withContext(io) {
                    val old = read()
                    val kept = old.filterNot { it.conversation == id }
                    if (kept.size != old.size) {
                        try {
                            writeAtomically(file, TaskRecord.encodeAll(kept))
                        } catch (e: IOException) {
                            onProblem("task records not saved: ${e.javaClass.simpleName}")
                        }
                    }
                    kept
                },
            )
        }
    }

    private fun publish(all: List<TaskRecord>) {
        _records.value = all
        _count.value = all.size
    }

    suspend fun clear() {
        lock.withLock {
            withContext(io) {
                file.delete()
                File(file.parentFile, file.name + ".tmp").delete()
            }
            publish(emptyList())
        }
    }

    private fun read(): List<TaskRecord> = try {
        if (file.exists()) TaskRecord.decodeAll(file.readText()) else emptyList()
    } catch (e: IOException) {
        emptyList()
    }
}
