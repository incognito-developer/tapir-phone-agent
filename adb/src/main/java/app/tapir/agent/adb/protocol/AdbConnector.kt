package app.tapir.agent.adb.protocol

import app.tapir.agent.adb.AdbException
import app.tapir.agent.adb.AdbStage
import app.tapir.agent.adb.AdbTrace
import app.tapir.agent.adb.tls.AdbTls
import app.tapir.agent.adb.tls.TlsIdentity
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.Socket
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket

/** TCP + CNXN/STLS + TLS 1.3 + CNXN, producing a running [AdbConnection]. Blocking. */
internal object AdbConnector {
    const val CONNECT_TIMEOUT_MILLIS = 5_000
    const val HANDSHAKE_TIMEOUT_MILLIS = 15_000

    fun connect(host: String, port: Int, identity: TlsIdentity, trace: AdbTrace): AdbConnection {
        val plain = Socket()
        var tlsSocket: SSLSocket? = null
        try {
            try {
                plain.tcpNoDelay = true
                plain.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MILLIS)
            } catch (e: ConnectException) {
                throw AdbException.ConnectServiceNotFound("nothing listens on $host:$port (wireless debugging off or port changed): ${e.message}")
            } catch (e: SocketTimeoutException) {
                throw AdbException.Timeout("TCP connect to $host:$port timed out", e)
            }
            plain.soTimeout = HANDSHAKE_TIMEOUT_MILLIS
            trace.event(AdbStage.CONNECT_TCP_CONNECTED, "TCP connected to $host:$port")

            val context = AdbTls.context(identity)
            val result = AdbHandshake.run(plain.getInputStream(), plain.getOutputStream(), {
                val tls = try {
                    AdbTls.clientHandshake(context, plain, host, port, HANDSHAKE_TIMEOUT_MILLIS)
                } catch (e: SocketTimeoutException) {
                    throw AdbException.Timeout("TLS handshake with adbd timed out", e)
                } catch (e: IOException) {
                    // adbd runs the TLS server and verifies our certificate against its paired keys.
                    // Depending on the TLS stack the rejection shows up here (alert, reset, broken
                    // pipe) or on the first read after the handshake; either way, after a clean
                    // CNXN/STLS exchange the overwhelmingly likely cause is an unknown key.
                    if (e is SSLHandshakeException || e is SocketException || e is SSLException) {
                        throw AdbException.NotPaired("adbd aborted the TLS handshake (${e.javaClass.simpleName}: ${e.message}); key probably not paired", e)
                    }
                    throw AdbException.ConnectionLost("TLS handshake with adbd failed: ${e.message}", e)
                }
                tlsSocket = tls
                TransportStreams(tls.inputStream, tls.outputStream, tls)
            }, trace)
            // From here on reads may legitimately idle (long-lived processes); per-operation
            // timeouts live in AdbStream / ShellExec.
            tlsSocket?.soTimeout = 0
            return AdbConnection(result, trace)
        } catch (e: Throwable) {
            try {
                tlsSocket?.close()
            } catch (_: IOException) {
            }
            try {
                plain.close()
            } catch (_: IOException) {
            }
            throw e
        }
    }
}
