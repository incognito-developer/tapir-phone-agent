package app.tapir.agent.pilot

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Keeps the current task across process death and network loss. [save] is called after every
 * step, [clear] when the task ends. Store [TaskSnapshot.encode] as is.
 *
 * Separately, it keeps the conversation the model gets as context, so a chat continues after a
 * restart: [saveConversation] whenever it changes, [loadConversation] at start-up. Store
 * [SavedConversation.encode] as is; an empty list leaves nothing stored. [clear] does not touch it.
 */
interface TaskStore {
    suspend fun save(snapshot: TaskSnapshot)
    suspend fun load(): TaskSnapshot?
    suspend fun clear()

    suspend fun saveConversation(entries: List<HistoryEntry>)

    /** Empty if nothing (readable) was saved. */
    suspend fun loadConversation(): List<HistoryEntry>
}

/** The conversation kept for context as a JSON document (text only, like [TaskSnapshot]). */
object SavedConversation {
    private const val VERSION = 1

    fun encode(entries: List<HistoryEntry>): String = buildJsonObject {
        put("version", VERSION)
        put("conversation", encodeEntries(entries))
    }.toString()

    /** Empty if [text] is not a conversation of this version (a broken file is not an error). */
    fun decode(text: String): List<HistoryEntry> = try {
        val o = Json.parseToJsonElement(text).jsonObject
        if (o.getValue("version").jsonPrimitive.int != VERSION) emptyList()
        else decodeEntries(o.getValue("conversation").jsonArray)
    } catch (e: IllegalArgumentException) {
        // JSON syntax errors, wrong element types, bad enums.
        emptyList()
    } catch (e: NoSuchElementException) {
        emptyList()
    }
}

private fun encodeEntries(entries: List<HistoryEntry>) =
    JsonArray(entries.map { e -> buildJsonObject { put("kind", e.kind.name); put("text", e.text) } })

private fun decodeEntries(array: JsonArray) = array.map {
    val e = it.jsonObject
    HistoryEntry(HistoryEntry.Kind.valueOf(e.getValue("kind").jsonPrimitive.content), e.getValue("text").jsonPrimitive.content)
}

/** One line of the conversation kept for context. */
data class HistoryEntry(val kind: Kind, val text: String) {
    enum class Kind { USER, AGENT, TASK }
}

/**
 * Everything needed to continue a task; never screenshots.
 *
 * @param request the user's message that started the task.
 * @param title the task card's title; null until the first screen action.
 * @param conversation the conversation before the task.
 * @param summary the summarised older part of the progress log.
 * @param log the newer progress-log lines, verbatim.
 * @param memo facts the model noted from the screen.
 * @param additions the user's messages and answers during the task.
 * @param step steps taken so far.
 * @param stepsSinceContinue, activeMillis, consecutiveFailures, budgetTokens: counters of the
 *   limits since the task started or was last continued.
 * @param usage all tokens the task used.
 * @param startedAtMillis when the task started ([Clock] time); 0 if unknown (older snapshots).
 * @param workedMillis all working time of the task, across continues (time waiting for the user
 *   does not count).
 * @param allowedOnce apps the user allowed "once" in this task; [deniedApps] answered "no" or
 *   forbidden; [handOverOffered] forbidden apps the user was already offered a hand-over for.
 * @param approvedForTask apps whose coverable confirmations the user approved for the rest of
 *   this task ([TaskApproval]); empty in snapshots written before it existed.
 */
data class TaskSnapshot(
    val request: String,
    val title: String?,
    val conversation: List<HistoryEntry>,
    val summary: String?,
    val log: List<String>,
    val memo: List<String>,
    val additions: List<String>,
    val step: Int,
    val stepsSinceContinue: Int,
    val activeMillis: Long,
    val consecutiveFailures: Int,
    val budgetTokens: Long,
    val usage: TokenUsage,
    val allowedOnce: Set<String>,
    val deniedApps: Set<String>,
    val handOverOffered: Set<String>,
    val startedAtMillis: Long = 0,
    val workedMillis: Long = 0,
    val approvedForTask: Set<String> = emptySet(),
) {
    /** A JSON document; [decode] reads it back. */
    fun encode(): String = buildJsonObject {
        put("version", VERSION)
        put("request", request)
        title?.let { put("title", it) }
        put("conversation", encodeEntries(conversation))
        summary?.let { put("summary", it) }
        put("log", strings(log))
        put("memo", strings(memo))
        put("additions", strings(additions))
        put("step", step)
        put("stepsSinceContinue", stepsSinceContinue)
        put("activeMillis", activeMillis)
        put("consecutiveFailures", consecutiveFailures)
        put("budgetTokens", budgetTokens)
        put("usage", buildJsonObject {
            put("input", usage.input)
            put("output", usage.output)
            put("cacheRead", usage.cacheRead)
            put("cacheWrite", usage.cacheWrite)
        })
        put("allowedOnce", strings(allowedOnce.sorted()))
        put("deniedApps", strings(deniedApps.sorted()))
        put("handOverOffered", strings(handOverOffered.sorted()))
        put("approvedForTask", strings(approvedForTask.sorted()))
        put("startedAtMillis", startedAtMillis)
        put("workedMillis", workedMillis)
    }.toString()

    companion object {
        private const val VERSION = 1

        /** Null if [text] is not a snapshot of this version (a broken file is not an error). */
        fun decode(text: String): TaskSnapshot? = try {
            val o = Json.parseToJsonElement(text).jsonObject
            if (o.int("version") != VERSION) null
            else {
                val u = o.getValue("usage").jsonObject
                TaskSnapshot(
                    request = o.str("request"),
                    title = o.optStr("title"),
                    conversation = decodeEntries(o.getValue("conversation").jsonArray),
                    summary = o.optStr("summary"),
                    log = o.strs("log"),
                    memo = o.strs("memo"),
                    additions = o.strs("additions"),
                    step = o.int("step"),
                    stepsSinceContinue = o.int("stepsSinceContinue"),
                    activeMillis = o.long("activeMillis"),
                    consecutiveFailures = o.int("consecutiveFailures"),
                    budgetTokens = o.long("budgetTokens"),
                    usage = TokenUsage(u.long("input"), u.long("output"), u.long("cacheRead"), u.long("cacheWrite")),
                    allowedOnce = o.strs("allowedOnce").toSet(),
                    deniedApps = o.strs("deniedApps").toSet(),
                    handOverOffered = o.strs("handOverOffered").toSet(),
                    // Optional: absent in snapshots written before task records existed.
                    startedAtMillis = (o["startedAtMillis"] as? JsonPrimitive)?.longOrNull ?: 0,
                    workedMillis = (o["workedMillis"] as? JsonPrimitive)?.longOrNull ?: 0,
                    approvedForTask = if ("approvedForTask" in o) o.strs("approvedForTask").toSet() else emptySet(),
                )
            }
        } catch (e: IllegalArgumentException) {
            // Covers JSON syntax errors, missing keys (NoSuchElementException is not one), bad enums.
            null
        } catch (e: NoSuchElementException) {
            null
        }

        private fun strings(values: Collection<String>) = JsonArray(values.map(::JsonPrimitive))
        private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content
        private fun JsonObject.optStr(key: String) = (get(key) as? JsonPrimitive)?.content
        private fun JsonObject.int(key: String) = getValue(key).jsonPrimitive.int
        private fun JsonObject.long(key: String) = getValue(key).jsonPrimitive.long
        private fun JsonObject.strs(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.content }
    }
}
