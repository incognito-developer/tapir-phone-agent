package app.tapir.agent.adb.testing

import app.tapir.agent.adb.AdbStage
import app.tapir.agent.adb.AdbTrace
import app.tapir.agent.adb.crypto.SelfSignedCertificate
import app.tapir.agent.adb.pairing.TlsExporter
import app.tapir.agent.adb.tls.TlsIdentity
import java.io.ByteArrayInputStream
import java.security.KeyPairGenerator
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.Date
import javax.net.ssl.SSLSession

/** JDK 25's RFC 8446 exporter (ExtendedSSLSession.exportKeyingMaterialData), called reflectively
 *  because unit tests compile against android.jar, which lacks it. */
internal val JvmTlsExporter = TlsExporter { socket, label, length ->
    exportFromSession(socket.session, label, length)
}

fun exportFromSession(session: SSLSession, label: String, length: Int): ByteArray {
    val m = Class.forName("javax.net.ssl.ExtendedSSLSession")
        .getMethod("exportKeyingMaterialData", String::class.java, ByteArray::class.java, Int::class.javaPrimitiveType)
    return m.invoke(session, label, null, length) as ByteArray
}

internal object TestKeys {
    /** A fresh software RSA-2048 identity with our self-signed certificate. */
    fun rsaIdentity(): TlsIdentity {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val now = System.currentTimeMillis()
        val der = SelfSignedCertificate.build(kp.public, kp.private, Date(now - 3_600_000), Date(now + 86_400_000))
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        return TlsIdentity(kp.private, cert)
    }

    val shared: TlsIdentity by lazy { rsaIdentity() }
}

class RecordingTrace : AdbTrace {
    val events: MutableList<Pair<AdbStage, String>> = Collections.synchronizedList(ArrayList())
    override fun event(stage: AdbStage, message: String) {
        events.add(stage to message)
        if (System.getProperty("tapir.verbose") != null) println("[$stage] $message")
    }

    fun stages(): List<AdbStage> = synchronized(events) { events.map { it.first } }
}
