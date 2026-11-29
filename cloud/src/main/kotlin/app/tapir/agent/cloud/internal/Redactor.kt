package app.tapir.agent.cloud.internal

/**
 * Removes any echo of the API key from text that came from a server (error bodies, headers)
 * before it reaches an error object. Covers the exact key, partial echoes such as
 * `sk-abc12****wxyz`, and any long run of characters that is a substring of the key.
 */
internal class Redactor(private val key: String) {

    fun redact(text: String): String {
        var out = text
        if (key.length >= MIN_SECRET) out = out.replace(key, MASK)
        out = KEY_LIKE.replace(out, MASK)
        if (key.length >= MIN_SECRET) {
            out = TOKEN.replace(out) { m -> if (key.contains(m.value)) MASK else m.value }
        }
        return out
    }

    companion object {
        const val MASK = "[redacted]"
        private const val MIN_SECRET = 8

        /** Common key shapes, including masked echoes (`sk-ant-...`, `sk-proj-...`, `AIza...`). */
        private val KEY_LIKE = Regex("""(?i)\b(sk-[A-Za-z0-9_\-*.]{4,}|AIza[A-Za-z0-9_\-]{10,}|Bearer\s+\S{6,})""")

        /** Candidate fragments of the real key. */
        private val TOKEN = Regex("""[A-Za-z0-9_\-]{10,}""")
    }
}
