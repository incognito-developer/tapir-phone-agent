package app.tapir.agent.adb.tls

import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/** A private key and its certificate, as presented in TLS. The key may be an opaque Keystore key. */
internal class TlsIdentity(val privateKey: PrivateKey, val certificate: X509Certificate)

internal object AdbTls {
    const val PROTOCOL = "TLSv1.3"
    private const val ALIAS = "adb"

    /** Always presents [identity], whatever CA names the peer lists (adbd lists key fingerprints). */
    class FixedKeyManager(private val identity: TlsIdentity) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
        override fun getCertificateChain(alias: String?) = arrayOf(identity.certificate)
        override fun getPrivateKey(alias: String?) = identity.privateKey
    }

    /**
     * Accepts the peer's self-signed certificate, as adb itself does: ADB does not authenticate
     * adbd through PKI. Pairing is authenticated by SPAKE2 (bound to this TLS session through the
     * exporter), and on connect adbd authenticates *us* by our paired key. The peer still has to
     * present a certificate, and the last one seen is kept for diagnostics.
     */
    class PeerCertificateRecorder : X509ExtendedTrustManager() {
        @Volatile
        var lastPeerCertificate: X509Certificate? = null
            private set

        private fun record(chain: Array<out X509Certificate>?) {
            if (chain.isNullOrEmpty()) throw CertificateException("peer presented no certificate")
            lastPeerCertificate = chain[0]
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = record(chain)
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = record(chain)
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = record(chain)
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = record(chain)
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = record(chain)
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = record(chain)
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    fun context(identity: TlsIdentity, trust: TrustManager = PeerCertificateRecorder()): SSLContext =
        SSLContext.getInstance("TLS").apply {
            init(arrayOf<KeyManager>(FixedKeyManager(identity)), arrayOf(trust), null)
        }

    /**
     * Layers TLS 1.3 (client mode) over an already connected [plain] socket and completes the
     * handshake. Closing the returned socket closes [plain].
     */
    fun clientHandshake(context: SSLContext, plain: Socket, host: String, port: Int, timeoutMillis: Int): SSLSocket {
        val tls = context.socketFactory.createSocket(plain, host, port, true) as SSLSocket
        tls.enabledProtocols = arrayOf(PROTOCOL)
        tls.useClientMode = true
        tls.soTimeout = timeoutMillis
        tls.startHandshake()
        return tls
    }
}
