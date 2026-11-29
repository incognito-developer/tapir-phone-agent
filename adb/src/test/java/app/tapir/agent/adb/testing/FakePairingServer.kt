package app.tapir.agent.adb.testing

import app.tapir.agent.adb.pairing.PairingChannel
import app.tapir.agent.adb.pairing.PairingProtocol
import app.tapir.agent.adb.pairing.PeerInfo
import app.tapir.agent.adb.tls.AdbTls
import app.tapir.agent.adb.tls.TlsIdentity
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import javax.net.ssl.SSLSocket

/**
 * The device side of pairing (like the framework's pairing server: TLS 1.3 server requiring a
 * client certificate, any certificate accepted, SPAKE2 role Bob), built from our protocol code in
 * the SERVER role. Each accepted connection is one attempt; results are recorded.
 */
internal class FakePairingServer(
    private val identity: TlsIdentity,
    private val code: String,
    private val guid: String = "adb-FAKE0001-abc123",
) : Closeable {
    private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort
    /** Public-key strings received from successfully paired clients. */
    val pairedKeys: MutableList<String> = Collections.synchronizedList(ArrayList())
    val failures: MutableList<String> = Collections.synchronizedList(ArrayList())

    private val thread = Thread({
        while (!server.isClosed) {
            val s = try { server.accept() } catch (_: Exception) { break }
            try {
                s.soTimeout = 20_000
                val tls = AdbTls.context(identity).socketFactory.createSocket(s, "127.0.0.1", port, true) as SSLSocket
                tls.useClientMode = false
                tls.needClientAuth = true
                tls.enabledProtocols = arrayOf("TLSv1.3")
                tls.startHandshake()
                val ch = object : PairingChannel {
                    override val input: InputStream = tls.inputStream
                    override val output: OutputStream = tls.outputStream
                    override fun exportKeyingMaterial(label: String, length: Int) = exportFromSession(tls.session, label, length)
                }
                val peer = PairingProtocol.exchange(
                    ch, PairingProtocol.Role.SERVER, code.toByteArray(Charsets.US_ASCII),
                    PeerInfo(PeerInfo.TYPE_DEVICE_GUID, guid.toByteArray()),
                )
                if (peer.type != PeerInfo.TYPE_RSA_PUB_KEY) failures.add("peer type ${peer.type}") else pairedKeys.add(peer.dataAsString())
                tls.close()
            } catch (e: Exception) {
                failures.add("${e.javaClass.simpleName}: ${e.message}")
                try { s.close() } catch (_: Exception) {}
            }
        }
    }, "fake-pairing").apply { isDaemon = true; start() }

    override fun close() {
        server.close()
        thread.join(2000)
    }
}
