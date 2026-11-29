package app.tapir.agent.pilot

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The action set as a text protocol, for models without native tool calling: [render] turns tool
 * specs into a compact instruction (one JSON object per reply, or an array for a batch) and
 * [parse] reads the model's text back into tool calls. Both are deterministic.
 */
internal object ToolText {
    /** Fields every action has; described once instead of per tool. */
    private val COMMON = setOf("intent", "expected", "previous_outcome", "previous_note", "risky", "risk_reason", "memo")
    private val NAME_KEYS = listOf("action", "tool", "name", "function")
    private val ARG_KEYS = listOf("arguments", "args", "parameters", "input")
    private val FENCE = Regex("```[A-Za-z]*")
    private const val MAX_ATTEMPTS = 20

    fun render(tools: List<ToolSpec>): String {
        val lines = mutableListOf(
            "# Reply format",
            "Reply with one JSON object and nothing else: {\"action\": \"<name>\", <fields>}. " +
                "For up to 3 actions on the same screen, reply with a JSON array of such objects.",
            "Every action except reply also has \"intent\" (one short sentence in the user's language), " +
                "\"previous_outcome\" (\"success\", \"failed\", \"unclear\" or \"none\") and \"memo\" (list of facts to keep, may be []). " +
                "Screen actions also have \"risky\" (true or false).",
            "Actions:",
        )
        for (t in tools) {
            val own = t.properties().filterKeys { it !in COMMON }
            val fields = own.entries.joinToString(", ") { (k, v) -> "\"$k\": ${placeholder(k, v)}" }
            lines += "- ${t.name} {$fields}: ${firstSentence(t.description)}"
        }
        tools.firstOrNull { it.name == ToolNames.TAP }?.let { lines += "Example: " + example(it) }
        return lines.joinToString("\n")
    }

    /**
     * The tool calls in [text]: the first JSON object or array (after code fences and prose are
     * skipped) whose entries all name one of [known]. Empty when there is none.
     */
    fun parse(text: String, known: Set<String>): List<ToolCall> {
        val clean = FENCE.replace(text, " ")
        var from = 0
        repeat(MAX_ATTEMPTS) {
            val start = clean.indexOfAny(charArrayOf('{', '['), from)
            if (start < 0) return emptyList()
            val read = LenientJson.read(clean, start)
            if (read != null) {
                val calls = calls(read.first, known)
                if (calls.isNotEmpty()) return calls
            }
            // A complete value that is not an action is skipped whole, never searched inside.
            from = read?.second ?: (start + 1)
        }
        return emptyList()
    }

    private fun calls(e: JsonElement, known: Set<String>): List<ToolCall> {
        val items: List<JsonElement> = when (e) {
            is JsonArray -> e
            is JsonObject -> (e["actions"] as? JsonArray) ?: listOf(e)
            else -> emptyList()
        }
        val found = items.mapNotNull { (it as? JsonObject)?.let { o -> call(o, known) } }
        // A batch with an entry that is not an action is not trusted at all.
        if (found.size != items.size) return emptyList()
        return found.mapIndexed { i, (name, args) -> ToolCall("text-${i + 1}", name, args) }
    }

    private fun call(o: JsonObject, known: Set<String>): Pair<String, JsonObject>? {
        val nameKey = NAME_KEYS.firstOrNull { (o[it] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() in known }
        if (nameKey == null) {
            // {"tap": {...}}
            val only = o.entries.singleOrNull() ?: return null
            val args = only.value as? JsonObject ?: return null
            return only.key.lowercase().takeIf { it in known }?.let { it to args }
        }
        val name = o.getValue(nameKey).jsonPrimitive.content.trim().lowercase()
        val argKey = ARG_KEYS.firstOrNull { o[it] is JsonObject }
        val rest = o.filterKeys { it != nameKey && it != argKey }
        val args = if (argKey == null) rest else o.getValue(argKey).jsonObject + rest
        return name to JsonObject(args)
    }

    private fun ToolSpec.properties(): Map<String, JsonObject> =
        (inputSchema["properties"] as? JsonObject)?.mapValues { it.value.jsonObject }.orEmpty()

    private fun placeholder(key: String, schema: JsonObject): String {
        (schema["enum"] as? JsonArray)?.let { values -> return values.joinToString("|") { "\"${it.jsonPrimitive.content}\"" } }
        return when (schema.type()) {
            "array" -> if (key == "box") "[ymin, xmin, ymax, xmax]" else "[${(schema["items"] as? JsonObject)?.type() ?: "string"}]"
            else -> schema.type() ?: "string"
        }
    }

    private fun example(tap: ToolSpec): String {
        val own = tap.properties().filterKeys { it !in COMMON }.map { (k, v) ->
            "\"$k\": " + when {
                k == "box" -> "[400, 80, 470, 920]"
                v.type() == "number" || v.type() == "integer" -> "500"
                else -> "\"...\""
            }
        }
        val common = listOf(
            "\"intent\": \"Open the search field\"",
            "\"previous_outcome\": \"none\"",
            "\"risky\": false",
            "\"memo\": []",
        )
        return "{\"action\": \"${tap.name}\", " + (own + common).joinToString(", ") + "}"
    }

    private fun JsonObject.type(): String? = (this["type"] as? JsonPrimitive)?.contentOrNull

    /** Up to the first ". " or ": ", so each tool takes one short line. */
    private fun firstSentence(d: String): String {
        val cut = listOf(d.indexOf(". "), d.indexOf(": ")).filter { it >= 0 }.minOrNull() ?: return d
        return d.substring(0, cut) + "."
    }
}
