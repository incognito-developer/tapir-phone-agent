package app.tapir.agent.pilot

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/**
 * Tool-call markup that leaked into a string argument: a model wrote another tool-call syntax
 * inside the JSON string of one argument, so what was meant for the next arguments ended up in
 * it (e.g. `question` = `"Use the website. </question><parameter name="choices">…"`).
 *
 * Only tool-call markers count, never other angle brackets (HTML the user asked about, "a < b"):
 * - the closing tag of the argument's own name (`</question>` in `question`);
 * - an opening or closing `parameter`, `invoke` or `function_calls` tag, with or without a
 *   namespace prefix (`antml:invoke`), and with any spacing or quotes around `name=`.
 *
 * Pure (unit-tested).
 */
internal object LeakedMarkup {
    private const val NS = "(?:[A-Za-z_][\\w.-]*:)?"
    private val GENERIC = Regex("<\\s*/?\\s*$NS(?:parameter|invoke|function_calls)\\b[^<>]*>?", RegexOption.IGNORE_CASE)
    private val PARAM_OPEN = Regex("<\\s*${NS}parameter\\s+name\\s*=\\s*[\"']([^\"'<>]+)[\"']\\s*>", RegexOption.IGNORE_CASE)
    private val PARAM_CLOSE = Regex("<\\s*/\\s*${NS}parameter\\s*>", RegexOption.IGNORE_CASE)

    /** A closing `invoke` or `function_calls` tag, or an opening one: framing around the parameters. */
    private val FRAME = Regex("<\\s*/?\\s*$NS(?:invoke|function_calls)\\b[^<>]*>", RegexOption.IGNORE_CASE)
    private val CHOICE_TAG = Regex("<\\s*(choice|item|option)\\s*>(.*?)<\\s*/\\s*\\1\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val BULLET = Regex("^(?:[-*•]|\\d+[.)])\\s+")

    private fun ownClose(name: String) = Regex("<\\s*/\\s*${NS}${Regex.escape(name)}\\s*>", RegexOption.IGNORE_CASE)

    /** Where the first marker in [text] starts ([name]: the argument's own name), or null. */
    fun firstMarker(text: String, name: String): Int? =
        listOfNotNull(GENERIC.find(text)?.range?.first, ownClose(name).find(text)?.range?.first).minOrNull()

    fun has(text: String, name: String): Boolean = firstMarker(text, name) != null

    /** [text] split at its first marker: what came before it, and the rest from the marker on. */
    data class Split(val before: String, val rest: String)

    fun split(text: String, name: String): Split? = firstMarker(text, name)?.let { Split(text.substring(0, it), text.substring(it)) }

    /** For text the user reads: cut at the first marker and trimmed ("" when nothing is left). */
    fun cut(text: String, name: String): String = (firstMarker(text, name)?.let { text.substring(0, it) } ?: text).trim()

    /**
     * The parameters written in [rest] (a [Split.rest] of the argument [name]): `name → value`,
     * trimmed. Null when anything in it is not such a parameter or framing around them.
     */
    fun parameters(rest: String, name: String): Map<String, String>? {
        val out = linkedMapOf<String, String>()
        val own = ownClose(name)
        var pos = 0
        fun skipSpace() {
            while (pos < rest.length && rest[pos].isWhitespace()) pos++
        }
        skipSpace()
        own.matchAt(rest, pos)?.let { pos = it.range.last + 1 }
        while (true) {
            skipSpace()
            if (pos >= rest.length) break
            val open = PARAM_OPEN.matchAt(rest, pos)
            if (open != null) {
                val key = open.groupValues[1].trim()
                pos = open.range.last + 1
                val ends = listOfNotNull(
                    PARAM_CLOSE.find(rest, pos)?.let { it.range.first to it.range.last + 1 },
                    ownClose(key).find(rest, pos)?.let { it.range.first to it.range.last + 1 },
                    PARAM_OPEN.find(rest, pos)?.let { it.range.first to it.range.first },
                    FRAME.find(rest, pos)?.let { it.range.first to it.range.first },
                )
                val end = ends.minByOrNull { it.first }
                if (end == null) {
                    out[key] = rest.substring(pos).trim()
                    pos = rest.length
                } else {
                    out[key] = rest.substring(pos, end.first).trim()
                    pos = end.second
                }
                continue
            }
            val frame = FRAME.matchAt(rest, pos) ?: PARAM_CLOSE.matchAt(rest, pos) ?: return null
            pos = frame.range.last + 1
        }
        return out
    }

    /**
     * Choices written as text: a JSON array of strings, one per `<choice>` (or `<item>`,
     * `<option>`) tag, or one per line (bullets and numbers dropped). Null unless that gives 1 to
     * [max] non-empty strings with nothing else left over, none with markup in it.
     */
    fun choices(value: String, max: Int): List<String>? {
        val v = value.trim()
        if (v.isEmpty()) return null
        val list: List<String> = when {
            v.startsWith("{") -> return null // JSON, but not a list of strings
            v.startsWith("[") -> {
                val arr = try {
                    Json.parseToJsonElement(v) as? JsonArray
                } catch (_: Exception) {
                    null
                } ?: return null
                arr.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: return null }
            }
            CHOICE_TAG.containsMatchIn(v) -> {
                if (CHOICE_TAG.replace(v, "").isNotBlank()) return null
                CHOICE_TAG.findAll(v).map { it.groupValues[2] }.toList()
            }
            else -> v.lines().map { BULLET.replace(it.trim(), "") }.filter { it.isNotBlank() }
        }.map(String::trim)
        if (list.isEmpty() || list.size > max || list.any { it.isEmpty() || has(it, "choices") }) return null
        return list
    }
}
