package app.tapir.agent.llm.core

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** One HTTP exchange, no redirects followed. Implementations must not cache or add credentials. */
interface HttpTransport {
    /** Blocking. Throws IOException for connection problems; any status code is a response. */
    @Throws(IOException::class)
    fun get(url: SafeUrl, headers: Map<String, String>): HttpResponse
}

interface HttpResponse : Closeable {
    val code: Int
    /** Header value (first), case-insensitive name; untrusted. */
    fun header(name: String): String?
    val body: InputStream
}

fun interface HostResolver {
    @Throws(UnknownHostException::class)
    fun resolve(host: String): List<InetAddress>

    companion object {
        val SYSTEM = HostResolver { InetAddress.getAllByName(it).toList() }
    }
}

/**
 * GET with redirects followed by hand: every hop must be HTTPS and every address the host resolves
 * to must be public (checked before connecting). The platform resolves again when it connects; a
 * DNS answer that changes in between (rebinding) would also need a valid certificate for the name,
 * which HTTPS still checks.
 */
class SafeHttp(
    private val transport: HttpTransport,
    private val resolver: HostResolver = HostResolver.SYSTEM,
    private val maxRedirects: Int = 5,
) {
    class Exchange(val response: HttpResponse, val finalUrl: SafeUrl) : Closeable {
        override fun close() = response.close()
    }

    /** Returns the final non-redirect response (caller closes it) or a typed failure. */
    fun get(url: SafeUrl, headers: Map<String, String> = emptyMap()): LlmResult<Exchange> {
        var current = url
        var hops = 0
        while (true) {
            checkHost(current)?.let { return err(it) }
            val response = try {
                transport.get(current, headers + BASE_HEADERS)
            } catch (_: SocketTimeoutException) {
                return err(FailureKind.TIMEOUT)
            } catch (_: UnknownHostException) {
                return err(FailureKind.NO_NETWORK)
            } catch (_: IOException) {
                return err(FailureKind.NETWORK_LOST)
            }
            if (response.code !in REDIRECTS) return ok(Exchange(response, current))
            val location = response.header("Location")
            response.close()
            if (++hops > maxRedirects) return err(FailureKind.TOO_MANY_REDIRECTS)
            if (location == null) return err(FailureKind.SERVER_ERROR, response.code)
            current = when (val next = current.resolveRedirect(location.trim())) {
                is LlmResult.Ok -> next.value
                is LlmResult.Err -> return next
            }
        }
    }

    /** Reads a small response body fully (metadata requests), capped at [maxBytes]. */
    fun getSmall(url: SafeUrl, maxBytes: Int, headers: Map<String, String> = emptyMap()): LlmResult<Pair<Int, ByteArray>> {
        val ex = when (val r = get(url, headers)) {
            is LlmResult.Ok -> r.value
            is LlmResult.Err -> return r
        }
        ex.use {
            val code = it.response.code
            if (code !in 200..299) return ok(code to ByteArray(0))
            val declared = it.response.header("Content-Length")?.trim()?.toLongOrNull()
            if (declared != null && declared > maxBytes) return err(FailureKind.TOO_LARGE)
            return try {
                ok(code to readCapped(it.response.body, maxBytes))
            } catch (e: LlmFailureException) {
                err(e.failure)
            } catch (_: SocketTimeoutException) {
                err(FailureKind.TIMEOUT)
            } catch (_: IOException) {
                err(FailureKind.NETWORK_LOST)
            }
        }
    }

    private fun checkHost(url: SafeUrl): FailureKind? {
        if (url.isIpLiteral) return null // checked by SafeUrl.parse
        val addresses = try {
            resolver.resolve(url.host)
        } catch (_: UnknownHostException) {
            return FailureKind.NO_NETWORK
        } catch (_: SecurityException) {
            return FailureKind.NO_NETWORK
        }
        if (addresses.isEmpty()) return FailureKind.NO_NETWORK
        // Every answer must be public: a name that also points inside the network is refused.
        if (addresses.any { !AddressPolicy.isPublic(it) }) return FailureKind.PRIVATE_ADDRESS
        return null
    }

    companion object {
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)

        /** Identity encoding keeps Content-Length and byte ranges meaningful. Generic agent name. */
        val BASE_HEADERS = mapOf(
            "Accept-Encoding" to "identity",
            "User-Agent" to "Tapir-llm/1",
        )

        fun readCapped(input: InputStream, maxBytes: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (out.size() + n > maxBytes) throw LlmFailureException(FailureKind.TOO_LARGE)
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }
}
