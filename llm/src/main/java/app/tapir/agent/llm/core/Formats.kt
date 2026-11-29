package app.tapir.agent.llm.core

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/** Model file formats. Only LITERTLM has an engine today; new formats get an engine first. */
enum class ModelFormat(val extension: String, private val magic: ByteArray) {
    /** LiteRT-LM bundle: starts with the ASCII bytes "LITERTLM". */
    LITERTLM(".litertlm", "LITERTLM".toByteArray(Charsets.US_ASCII));

    val magicLength: Int get() = magic.size

    fun matchesHeader(header: ByteArray, length: Int = header.size): Boolean =
        length >= magic.size && (magic.indices).all { header[it] == magic[it] }

    companion object {
        fun fromFileName(name: String): ModelFormat? = entries.firstOrNull { name.lowercase().endsWith(it.extension) }

        /** Detects the format from the first bytes; null if no engine here could run it. */
        fun sniff(header: ByteArray, length: Int = header.size): ModelFormat? = entries.firstOrNull { it.matchesHeader(header, length) }

        fun sniff(file: File): ModelFormat? {
            if (!file.isFile) return null
            val buf = ByteArray(16)
            val n = file.inputStream().use { readFully(it, buf) }
            return sniff(buf, n)
        }

        val MAX_MAGIC: Int get() = entries.maxOf { it.magicLength }
    }
}

internal fun readFully(input: InputStream, buf: ByteArray): Int {
    var off = 0
    while (off < buf.size) {
        val n = input.read(buf, off, buf.size - off)
        if (n < 0) break
        off += n
    }
    return off
}

object Checksums {
    private val HEX = Regex("^[0-9a-f]{64}$")

    fun isSha256Hex(s: String?): Boolean = s != null && HEX.matches(s)

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    /**
     * Streams [file] through SHA-256. [isCancelled] is polled per buffer; returns null if cancelled.
     * [progress] receives bytes hashed so far.
     */
    fun sha256(file: File, isCancelled: () -> Boolean = { false }, progress: (Long) -> Unit = {}): String? {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 20)
        var done = 0L
        var lastReport = 0L
        file.inputStream().use { input ->
            while (true) {
                if (isCancelled()) return null
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
                done += n
                if (done - lastReport >= 32L shl 20) { progress(done); lastReport = done }
            }
        }
        progress(done)
        return hex(md.digest())
    }
}
