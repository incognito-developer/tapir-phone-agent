package app.tapir.agent.adb.pairing

import app.tapir.agent.adb.AdbException
import app.tapir.agent.adb.AdbStage
import app.tapir.agent.adb.AdbTrace
import app.tapir.agent.adb.tls.AdbTls
import app.tapir.agent.adb.tls.TlsIdentity
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

/** TLS exporter for a handshaken socket: `android.net.ssl.SSLSockets` on Android, JSSE in tests. */
internal fun interface TlsExporter {
    fun export(socket: SSLSocket, label: String, length: Int): ByteArray
}

internal object PairingClient {
    const val CONNECT_TIMEOUT_MILLIS = 5_000
    const val IO_TIMEOUT_MILLIS = 15_000

    /** Normalizes what the user typed: drops spaces/dashes; must leave ASCII letters/digits. */
    fun normalizeCode(code: CharSequence): ByteArray {
        val cleaned = code.filterNot { it.isWhitespace() || it == '-' }
        if (cleaned.isEmpty() || cleaned.any { it.code > 0x7f || !it.isLetterOrDigit() }) {
            throw AdbException.WrongPairingCode("pairing code must be the digits shown on screen")
        }
        return cleaned.toString().toByteArray(Charsets.US_ASCII)
    }

    /**
     * Connects to the pairing server at [host]:[port], runs TLS 1.3 and the pairing exchange, and
     * returns the device's GUID. [code] is zeroed afterwards.
     */
    fun pair(
        host: String,
        port: Int,
        code: ByteArray,
        identity: TlsIdentity,
        adbPublicKey: String,
        exporter: TlsExporter,
        trace: AdbTrace,
    ): String {
        val ourInfo = PeerInfo.forPublicKey(adbPublicKey)
        val plain = Socket()
        try {
            try {
                plain.tcpNoDelay = true
                plain.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MILLIS)
            } catch (e: ConnectException) {
                throw AdbException.PairingServiceNotFound("nothing listens on pairing port $port (dialog closed?): ${e.message}")
            } catch (e: SocketTimeoutException) {
                throw AdbException.Timeout("connecting to the pairing port timed out", e)
            }
            trace.event(AdbStage.PAIRING_TCP_CONNECTED, "TCP connected to $host:$port")

            val tls: SSLSocket = try {
                AdbTls.clientHandshake(AdbTls.context(identity), plain, host, port, IO_TIMEOUT_MILLIS)
            } catch (e: SocketTimeoutException) {
                throw AdbException.Timeout("pairing TLS handshake timed out", e)
            } catch (e: SSLException) {
                throw AdbException.ConnectionLost("pairing TLS handshake failed: ${e.message}", e)
            } catch (e: IOException) {
                throw AdbException.ConnectionLost("pairing TLS handshake failed: ${e.message}", e)
            }
            trace.event(AdbStage.PAIRING_TLS_UP, "TLS up (${tls.session.protocol}, ${tls.session.cipherSuite})")
            tls.use {
                val channel = object : PairingChannel {
                    override val input: InputStream = tls.inputStream
                    override val output: OutputStream = tls.outputStream
                    override fun exportKeyingMaterial(label: String, length: Int): ByteArray = try {
                        exporter.export(tls, label, length)
                    } catch (e: Exception) {
                        throw AdbException.ProtocolError("TLS keying material export failed: ${e.message}", e)
                    }
                }
                val peer = PairingProtocol.exchange(channel, PairingProtocol.Role.CLIENT, code, ourInfo, trace)
                if (peer.type != PeerInfo.TYPE_DEVICE_GUID) {
                    throw AdbException.ProtocolError("paired, but device answered with PeerInfo type ${peer.type}")
                }
                val guid = peer.dataAsString()
                trace.event(AdbStage.PAIRED, "paired with device \"$guid\"")
                return guid
            }
        } finally {
            code.fill(0)
            try {
                plain.close()
            } catch (_: IOException) {
            }
        }
    }
}
