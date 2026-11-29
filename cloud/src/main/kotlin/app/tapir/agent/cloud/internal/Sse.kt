package app.tapir.agent.cloud.internal

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** One server-sent event: the `event:` name (null if absent) and the joined `data:` lines. */
internal class SseEvent(val event: String?, val data: String)

/**
 * A minimal, strict-enough Server-Sent Events reader (WHATWG framing): `event:` and `data:`
 * fields, `:` comments, LF / CRLF / CR line ends, blank line dispatches. An event still pending at
 * end of stream is dispatched too (some servers omit the final blank line). Lines longer than
 * [maxLineBytes] fail with [MalformedStreamException].
 */
internal class SseReader(private val input: InputStream, private val maxLineBytes: Int = 1 shl 20) {
    private val line = ByteArrayOutputStream()
    private var pendingCr = false
    private var eof = false

    /** The next event, or null at end of stream. */
    fun next(): SseEvent? {
        var event: String? = null
        val data = StringBuilder()
        var hasData = false
        while (true) {
            val text = readLine()
            if (text == null) {
                return if (hasData) SseEvent(event, data.toString()) else null
            }
            if (text.isEmpty()) {
                if (hasData) return SseEvent(event, data.toString())
                event = null
                continue
            }
            if (text.startsWith(":")) continue
            val colon = text.indexOf(':')
            val field = if (colon < 0) text else text.substring(0, colon)
            var value = if (colon < 0) "" else text.substring(colon + 1)
            if (value.startsWith(" ")) value = value.substring(1)
            when (field) {
                "event" -> event = value
                "data" -> {
                    if (hasData) data.append('\n')
                    data.append(value)
                    hasData = true
                }
                else -> Unit // id, retry and unknown fields are ignored
            }
        }
    }

    private fun readLine(): String? {
        if (eof) return null
        line.reset()
        while (true) {
            val b = input.read()
            if (b < 0) {
                eof = true
                return if (line.size() > 0) line.toString(Charsets.UTF_8) else null
            }
            if (pendingCr) {
                pendingCr = false
                if (b == '\n'.code) continue
            }
            when (b) {
                '\n'.code -> return line.toString(Charsets.UTF_8)
                '\r'.code -> {
                    pendingCr = true
                    return line.toString(Charsets.UTF_8)
                }
                else -> {
                    if (line.size() >= maxLineBytes) throw MalformedStreamException("Stream line too long")
                    line.write(b)
                }
            }
        }
    }
}
