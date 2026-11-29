package app.tapir.agent.llm.core

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress

/** A canned HTTP response. [body] may throw part-way to simulate a dropped connection. */
class FakeResponse(
    override val code: Int,
    private val headers: Map<String, String> = emptyMap(),
    override val body: InputStream = ByteArrayInputStream(ByteArray(0)),
) : HttpResponse {
    var closed = false
    override fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    override fun close() { closed = true }
}

/** Records requests; answers with [handler]. */
class FakeTransport(private val handler: (url: String, headers: Map<String, String>) -> FakeResponse) : HttpTransport {
    val requests = ArrayList<Pair<String, Map<String, String>>>()
    override fun get(url: SafeUrl, headers: Map<String, String>): HttpResponse {
        requests += url.toUrlString() to headers
        return handler(url.toUrlString(), headers)
    }
}

/** Every name resolves to a public documentation-free address unless listed in [privateHosts]. */
class FakeResolver(private val map: Map<String, String> = emptyMap()) : HostResolver {
    override fun resolve(host: String): List<InetAddress> {
        val ip = map[host] ?: "93.184.216.34"
        return listOf(InetAddress.getByName(ip))
    }
}

/** Serves [data] with Range support; [cutAfter] bytes into a response the body fails. */
class RangeServer(
    var data: ByteArray,
    var etag: String? = "\"v1\"",
    var cutAfter: Int? = null,
    var supportsRange: Boolean = true,
    var status: Int? = null,
    var errorCode: String? = null,
) {
    var hits = 0

    fun respond(headers: Map<String, String>): FakeResponse {
        hits++
        status?.let { code -> return FakeResponse(code, listOfNotNull(errorCode?.let { "X-Error-Code" to it }).toMap()) }
        val range = headers["Range"]
        val ifRange = headers["If-Range"]
        val honour = supportsRange && range != null && (ifRange == null || ifRange == etag)
        val h = LinkedHashMap<String, String>()
        etag?.let { h["ETag"] = it }
        if (honour) {
            val start = range.removePrefix("bytes=").removeSuffix("-").toLong()
            if (start >= data.size) return FakeResponse(416, mapOf("Content-Range" to "bytes */${data.size}"))
            val slice = data.copyOfRange(start.toInt(), data.size)
            h["Content-Range"] = "bytes $start-${data.size - 1}/${data.size}"
            h["Content-Length"] = slice.size.toString()
            return FakeResponse(206, h, body(slice))
        }
        h["Content-Length"] = data.size.toString()
        return FakeResponse(200, h, body(data))
    }

    private fun body(bytes: ByteArray): InputStream {
        val cut = cutAfter ?: return ByteArrayInputStream(bytes)
        cutAfter = null // only the first response is cut
        return object : InputStream() {
            var pos = 0
            override fun read(): Int {
                if (pos >= cut) throw IOException("connection reset")
                return if (pos < bytes.size) bytes[pos++].toInt() and 0xff else -1
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= bytes.size) return -1
                if (pos >= cut) throw IOException("connection reset")
                val n = minOf(len, bytes.size - pos, cut - pos)
                System.arraycopy(bytes, pos, b, off, n)
                pos += n
                return n
            }
        }
    }
}

/** A fake model file: the LiteRT-LM magic followed by deterministic bytes. */
fun fakeModelBytes(size: Int, seed: Int = 1): ByteArray {
    val b = ByteArray(size)
    "LITERTLM".toByteArray().copyInto(b)
    var x = seed
    for (i in 8 until size) { x = x * 1103515245 + 12345; b[i] = (x ushr 16).toByte() }
    return b
}

fun resourceText(path: String): String =
    requireNotNull(object {}.javaClass.classLoader?.getResourceAsStream(path)) { path }.use { it.readBytes().toString(Charsets.UTF_8) }

fun resourceBytes(path: String): ByteArray =
    requireNotNull(object {}.javaClass.classLoader?.getResourceAsStream(path)) { path }.use { it.readBytes() }

/** A fresh directory under build/ (the sandbox's /tmp is read-only). */
fun tempDir(prefix: String): java.io.File {
    val base = java.io.File("build/tmp/unit-test-files").absoluteFile.also { it.mkdirs() }
    return java.nio.file.Files.createTempDirectory(base.toPath(), prefix).toFile()
}

fun url(s: String): SafeUrl = (SafeUrl.parse(s) as LlmResult.Ok).value
