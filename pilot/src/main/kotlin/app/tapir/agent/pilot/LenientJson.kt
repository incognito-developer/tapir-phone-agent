package app.tapir.agent.pilot

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A forgiving JSON reader for what small models write: single- or double-quoted strings, unquoted
 * keys and bare words, trailing commas, Python's True/False/None, and raw line breaks in strings.
 * Reads one value starting at an index and reports where it ended; anything else is a failure.
 */
internal object LenientJson {
    /** The value starting at [start] (after spaces) and the index just past it, or null. */
    fun read(text: String, start: Int): Pair<JsonElement, Int>? = try {
        val r = Reader(text, start)
        r.value() to r.pos
    } catch (e: Bad) {
        null
    }

    private class Bad : Exception()

    private class Reader(val s: String, var pos: Int) {
        private val maxDepth = 32
        private var depth = 0

        fun value(): JsonElement {
            skip()
            if (pos >= s.length) throw Bad()
            return when (val c = s[pos]) {
                '{' -> nested { obj() }
                '[' -> nested { arr() }
                '"', '\'' -> JsonPrimitive(string(c))
                else -> if (c == '-' || c.isDigit()) number() else word()
            }
        }

        private fun <T> nested(block: () -> T): T {
            if (++depth > maxDepth) throw Bad()
            return block().also { depth-- }
        }

        private fun obj(): JsonObject {
            pos++ // {
            val map = LinkedHashMap<String, JsonElement>()
            while (true) {
                skip()
                if (peek() == '}') { pos++; return JsonObject(map) }
                val key = when (val c = peek()) {
                    '"', '\'' -> string(c)
                    else -> bare().ifEmpty { throw Bad() }
                }
                skip()
                if (peek() != ':') throw Bad()
                pos++
                map[key] = value()
                skip()
                when (peek()) {
                    ',' -> pos++
                    '}' -> Unit
                    else -> throw Bad()
                }
            }
        }

        private fun arr(): JsonArray {
            pos++ // [
            val list = mutableListOf<JsonElement>()
            while (true) {
                skip()
                if (peek() == ']') { pos++; return JsonArray(list) }
                list += value()
                skip()
                when (peek()) {
                    ',' -> pos++
                    ']' -> Unit
                    else -> throw Bad()
                }
            }
        }

        private fun string(quote: Char): String {
            pos++
            val b = StringBuilder()
            while (true) {
                if (pos >= s.length) throw Bad()
                val c = s[pos++]
                when {
                    c == quote -> return b.toString()
                    c == '\\' -> {
                        if (pos >= s.length) throw Bad()
                        when (val e = s[pos++]) {
                            'n' -> b.append('\n')
                            't' -> b.append('\t')
                            'r' -> b.append('\r')
                            'b' -> b.append('\b')
                            'f' -> b.append('\u000C')
                            'u' -> {
                                if (pos + 4 > s.length) throw Bad()
                                b.append(s.substring(pos, pos + 4).toIntOrNull(16)?.toChar() ?: throw Bad())
                                pos += 4
                            }
                            else -> b.append(e) // \" \' \\ \/ and anything else literally
                        }
                    }
                    else -> b.append(c)
                }
            }
        }

        private fun number(): JsonPrimitive {
            val m = NUMBER.matchAt(s, pos) ?: throw Bad()
            pos = m.range.last + 1
            val t = m.value
            return t.toLongOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(t.toDouble())
        }

        private fun word(): JsonElement = when (val w = bare()) {
            "true", "True" -> JsonPrimitive(true)
            "false", "False" -> JsonPrimitive(false)
            "null", "None" -> JsonNull
            "" -> throw Bad()
            else -> JsonPrimitive(w)
        }

        private fun bare(): String {
            val start = pos
            while (pos < s.length && (s[pos].isLetterOrDigit() || s[pos] == '_' || s[pos] == '-')) pos++
            return s.substring(start, pos)
        }

        private fun peek(): Char = if (pos < s.length) s[pos] else throw Bad()

        private fun skip() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }
    }

    private val NUMBER = Regex("-?\\d+(\\.\\d+)?([eE][+-]?\\d+)?")
}
