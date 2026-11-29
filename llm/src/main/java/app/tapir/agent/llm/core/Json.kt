package app.tapir.agent.llm.core

/**
 * A small, strict JSON reader and writer (no dependency, JVM-testable; Android's org.json is not
 * available in local unit tests). Input is untrusted: size and nesting depth are capped, numbers
 * are parsed without precision tricks, and malformed input is a [JsonException], never a crash.
 *
 * Values: Map<String, Any?> (insertion order kept), List<Any?>, String, Long, Double, Boolean, null.
 */
object Json {
    const val DEFAULT_MAX_CHARS = 4 * 1024 * 1024
    const val DEFAULT_MAX_DEPTH = 64

    fun parse(text: String, maxChars: Int = DEFAULT_MAX_CHARS, maxDepth: Int = DEFAULT_MAX_DEPTH): Any? {
        if (text.length > maxChars) throw JsonException("input too large")
        val p = Parser(text, maxDepth)
        p.skipWs()
        val v = p.value(0)
        p.skipWs()
        if (!p.atEnd()) throw JsonException("trailing data at ${p.pos}")
        return v
    }

    fun write(value: Any?): String = StringBuilder().also { writeTo(it, value) }.toString()

    private fun writeTo(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is String -> quote(sb, v)
            is Boolean -> sb.append(v)
            is Int, is Long, is Short, is Byte -> sb.append(v.toString())
            is Double -> { require(v.isFinite()) { "non-finite number" }; sb.append(v.toString()) }
            is Float -> { require(v.isFinite()) { "non-finite number" }; sb.append(v.toDouble().toString()) }
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, value) in v) {
                    if (!first) sb.append(',')
                    first = false
                    quote(sb, k as? String ?: throw IllegalArgumentException("non-string key"))
                    sb.append(':')
                    writeTo(sb, value)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (e in v) {
                    if (!first) sb.append(',')
                    first = false
                    writeTo(sb, e)
                }
                sb.append(']')
            }
            else -> throw IllegalArgumentException("unsupported type ${v.javaClass.simpleName}")
        }
    }

    private fun quote(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c < ' ' || c == ' ' || c == ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }

    private class Parser(val s: String, val maxDepth: Int) {
        var pos = 0

        fun atEnd() = pos >= s.length

        fun skipWs() {
            while (pos < s.length && (s[pos] == ' ' || s[pos] == '\n' || s[pos] == '\r' || s[pos] == '\t')) pos++
        }

        fun value(depth: Int): Any? {
            if (depth > maxDepth) throw JsonException("nesting too deep")
            if (atEnd()) throw JsonException("unexpected end")
            return when (val c = s[pos]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c in '0'..'9') num() else throw JsonException("unexpected '${printable(c)}' at $pos")
            }
        }

        private fun literal(word: String, v: Any?): Any? {
            if (!s.startsWith(word, pos)) throw JsonException("bad literal at $pos")
            pos += word.length
            return v
        }

        private fun obj(depth: Int): Map<String, Any?> {
            pos++ // {
            val m = LinkedHashMap<String, Any?>()
            skipWs()
            if (peek() == '}') { pos++; return m }
            while (true) {
                skipWs()
                if (peek() != '"') throw JsonException("expected key at $pos")
                val k = str()
                skipWs()
                expect(':')
                skipWs()
                m[k] = value(depth + 1)
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    '}' -> { pos++; return m }
                    else -> throw JsonException("expected , or } at $pos")
                }
            }
        }

        private fun arr(depth: Int): List<Any?> {
            pos++ // [
            val l = ArrayList<Any?>()
            skipWs()
            if (peek() == ']') { pos++; return l }
            while (true) {
                skipWs()
                l.add(value(depth + 1))
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    ']' -> { pos++; return l }
                    else -> throw JsonException("expected , or ] at $pos")
                }
            }
        }

        private fun str(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (atEnd()) throw JsonException("unterminated string")
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (atEnd()) throw JsonException("bad escape")
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw JsonException("bad unicode escape")
                                val hex = s.substring(pos, pos + 4)
                                if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) throw JsonException("bad unicode escape")
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw JsonException("bad escape '${printable(e)}'")
                        }
                    }
                    c < ' ' -> throw JsonException("control character in string")
                    else -> sb.append(c)
                }
            }
        }

        private fun num(): Any {
            val start = pos
            if (peek() == '-') pos++
            if (peek() == '0') pos++ else digits(required = true)
            var isDouble = false
            if (peek() == '.') { pos++; digits(required = true); isDouble = true }
            if (peek() == 'e' || peek() == 'E') {
                pos++
                if (peek() == '+' || peek() == '-') pos++
                digits(required = true)
                isDouble = true
            }
            val t = s.substring(start, pos)
            if (t.length > 40) throw JsonException("number too long")
            return if (isDouble) {
                t.toDouble().also { if (!it.isFinite()) throw JsonException("number out of range") }
            } else {
                t.toLongOrNull() ?: throw JsonException("integer out of range")
            }
        }

        private fun digits(required: Boolean) {
            val start = pos
            while (pos < s.length && s[pos] in '0'..'9') pos++
            if (required && pos == start) throw JsonException("expected digit at $pos")
        }

        private fun peek(): Char? = if (pos < s.length) s[pos] else null

        private fun expect(c: Char) {
            if (peek() != c) throw JsonException("expected '$c' at $pos")
            pos++
        }

        private fun printable(c: Char) = if (c in ' '..'~') c.toString() else "\\u%04x".format(c.code)
    }
}

class JsonException(message: String) : Exception(message)

// Typed accessors for parsed values. Wrong types read as null: callers validate.
@Suppress("UNCHECKED_CAST")
internal fun Any?.asObject(): Map<String, Any?>? = this as? Map<String, Any?>
internal fun Any?.asArray(): List<Any?>? = this as? List<Any?>
internal fun Map<String, Any?>.str(key: String): String? = this[key] as? String
internal fun Map<String, Any?>.long(key: String): Long? = when (val v = this[key]) {
    is Long -> v
    is Double -> if (v % 1.0 == 0.0 && v >= Long.MIN_VALUE.toDouble() && v <= Long.MAX_VALUE.toDouble()) v.toLong() else null
    else -> null
}
internal fun Map<String, Any?>.bool(key: String): Boolean? = this[key] as? Boolean
internal fun Map<String, Any?>.obj(key: String): Map<String, Any?>? = this[key].asObject()
internal fun Map<String, Any?>.arr(key: String): List<Any?>? = this[key].asArray()
