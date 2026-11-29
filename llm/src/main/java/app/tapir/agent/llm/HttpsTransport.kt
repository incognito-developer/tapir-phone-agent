package app.tapir.agent.llm

import app.tapir.agent.llm.core.HttpResponse
import app.tapir.agent.llm.core.HttpTransport
import app.tapir.agent.llm.core.SafeUrl
import java.io.InputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * The platform's HttpsURLConnection with redirects off (SafeHttp follows them after checking),
 * no caches, no cookies, no credentials, and fixed timeouts. Default TLS trust (system CAs).
 */
internal class HttpsTransport(
    private val connectTimeoutMillis: Int = 15_000,
    private val readTimeoutMillis: Int = 30_000,
) : HttpTransport {

    override fun get(url: SafeUrl, headers: Map<String, String>): HttpResponse {
        val conn = URL(url.toUrlString()).openConnection() as? HttpsURLConnection
            ?: throw java.io.IOException("not https")
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        conn.allowUserInteraction = false
        conn.doInput = true
        conn.connectTimeout = connectTimeoutMillis
        conn.readTimeout = readTimeoutMillis
        conn.requestMethod = "GET"
        for ((k, v) in headers) conn.setRequestProperty(k, v)
        try {
            conn.connect()
            val code = conn.responseCode
            return Response(conn, code)
        } catch (e: Exception) {
            conn.disconnect()
            throw e
        }
    }

    private class Response(private val conn: HttpsURLConnection, override val code: Int) : HttpResponse {
        override fun header(name: String): String? = conn.getHeaderField(name)

        override val body: InputStream by lazy {
            if (code >= 400) conn.errorStream ?: InputStream.nullInputStream() else conn.inputStream
        }

        override fun close() {
            try {
                if (code >= 400) conn.errorStream?.close() else conn.inputStream.close()
            } catch (_: Exception) {
            }
            conn.disconnect()
        }
    }
}
