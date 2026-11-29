package app.tapir.agent.adb.tls

import app.tapir.agent.adb.crypto.SelfSignedCertificate
import app.tapir.agent.adb.pairing.TlsExporter
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

/**
 * On-device check that an identity can do what adbd needs: a TLS 1.3 handshake in which it is the
 * *client* and authenticates with its certificate (for an AndroidKeyStore key this exercises
 * Conscrypt's delegation of the RSA-PSS CertificateVerify signature to Keystore), plus a matching
 * RFC 8446 exporter value on both ends. Runs entirely on 127.0.0.1 against an in-process server.
 */
internal object TlsSelfTest {
    class Result(val ok: Boolean, val detail: String)

    fun run(client: TlsIdentity, exporter: TlsExporter, timeoutMillis: Int = 15_000): Result {
        val serverIdentity = ephemeralServerIdentity()
        val serverTrust = AdbTls.PeerCertificateRecorder()
        val serverContext = AdbTls.context(serverIdentity, serverTrust)
        val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "tapir-adb-selftest").apply { isDaemon = true } }
        val loopback = InetAddress.getByName("127.0.0.1")
        try {
            ServerSocket(0, 1, loopback).use { listener ->
                listener.soTimeout = timeoutMillis
                val port = listener.localPort
                val serverSide = pool.submit(Callable {
                    listener.accept().use { raw ->
                        raw.soTimeout = timeoutMillis
                        val tls = serverContext.socketFactory.createSocket(raw, "127.0.0.1", port, true) as SSLSocket
                        tls.use {
                            tls.useClientMode = false
                            tls.needClientAuth = true
                            tls.enabledProtocols = arrayOf(AdbTls.PROTOCOL)
                            tls.startHandshake()
                            val ekm = exporter.export(tls, "adb-label\u0000", 64)
                            tls.outputStream.write(ekm)
                            tls.outputStream.flush()
                            tls.inputStream.read() // wait for the client to finish reading
                            ekm
                        }
                    }
                })

                val plain = Socket()
                plain.connect(InetSocketAddress(loopback, port), timeoutMillis)
                val tls = AdbTls.clientHandshake(AdbTls.context(client), plain, "127.0.0.1", port, timeoutMillis)
                val protocol: String
                val suite: String
                val ours: ByteArray
                val theirs = ByteArray(64)
                tls.use {
                    protocol = tls.session.protocol
                    suite = tls.session.cipherSuite
                    ours = exporter.export(tls, "adb-label\u0000", 64)
                    var off = 0
                    while (off < 64) {
                        val r = tls.inputStream.read(theirs, off, 64 - off)
                        if (r < 0) return Result(false, "server closed before sending its exporter value")
                        off += r
                    }
                    tls.outputStream.write(1)
                    tls.outputStream.flush()
                }
                val serverEkm = serverSide.get(timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
                val seen = serverTrust.lastPeerCertificate
                    ?: return Result(false, "server saw no client certificate")
                if (!MessageDigest.isEqual(seen.publicKey.encoded, client.certificate.publicKey.encoded)) {
                    return Result(false, "server saw a different client key")
                }
                if (protocol != AdbTls.PROTOCOL) return Result(false, "negotiated $protocol instead of TLSv1.3")
                if (!MessageDigest.isEqual(ours, theirs) || !MessageDigest.isEqual(ours, serverEkm)) {
                    return Result(false, "exporter values differ between client and server")
                }
                return Result(true, "TLS 1.3 client auth OK ($suite), exporter OK")
            }
        } catch (e: Exception) {
            return Result(false, "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            pool.shutdownNow()
        }
    }

    private fun ephemeralServerIdentity(): TlsIdentity {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val now = System.currentTimeMillis()
        val der = SelfSignedCertificate.build(kp.public, kp.private, Date(now - 3_600_000), Date(now + 86_400_000))
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        return TlsIdentity(kp.private, cert)
    }
}
