package app.tapir.agent.adb.crypto

import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class AdbPublicKeyTest {
    private fun resource(name: String) = javaClass.classLoader!!.getResource(name)!!.readText()

    /**
     * Test vectors from `adb keygen` (platform-tools 37.0.1): adbkey.pub as it wrote it (only the
     * comment was replaced) and adbkey.public.pem, the public key of the adbkey it wrote alongside,
     * taken out as an X.509 SubjectPublicKeyInfo. The private half is deliberately not kept. Our
     * encoding of that public key must reproduce adbkey.pub byte for byte.
     */
    @Test
    fun matchesAdbKeygenOutput() {
        val pem = resource("adbkey/adbkey.public.pem").trim().lines()
        assertEquals("-----BEGIN PUBLIC KEY-----", pem.first())
        assertEquals("-----END PUBLIC KEY-----", pem.last())
        val der = Base64.getMimeDecoder().decode(pem.drop(1).dropLast(1).joinToString(""))
        val pub = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der)) as RSAPublicKey
        assertEquals(2048, pub.modulus.bitLength())

        val file = javaClass.classLoader!!.getResource("adbkey/adbkey.pub")!!.readBytes()
        assertContentEquals(file, AdbPublicKey.toAdbString(pub, "test@adb-keygen").toByteArray(Charsets.UTF_8))

        val expected = String(file, Charsets.UTF_8).substringBefore(' ')
        val ours = Base64.getEncoder().encodeToString(AdbPublicKey.encode(pub.modulus, pub.publicExponent))
        assertEquals(expected, ours)
        assertEquals(700, ours.length)

        val (n, e) = AdbPublicKey.decode(Base64.getDecoder().decode(expected))
        assertEquals(pub.modulus, n)
        assertEquals(pub.publicExponent, e)
    }

    @Test
    fun fieldLayout() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pub = kp.public as java.security.interfaces.RSAPublicKey
        val enc = AdbPublicKey.encode(pub)
        assertEquals(524, enc.size)
        fun le32(off: Int) = (0 until 4).fold(0L) { acc, i -> acc or ((enc[off + i].toLong() and 0xff) shl (8 * i)) }
        assertEquals(64, le32(0))
        // n0inv * n[0] == -1 mod 2^32
        val n0 = le32(8)
        assertEquals(0xffffffffL, (le32(4) * n0) and 0xffffffffL)
        assertEquals(65537, le32(520))
        val rr = BigInteger(1, enc.copyOfRange(264, 520).reversedArray())
        assertEquals(BigInteger.ONE.shiftLeft(4096).mod(pub.modulus), rr)
    }

    @Test
    fun adbStringFormat() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val s = AdbPublicKey.toAdbString(kp.public as java.security.interfaces.RSAPublicKey, "tapir@Galaxy S24 Ultra")
        val parts = s.split(Regex("\\s+"))
        assertEquals(2, parts.size)
        assertEquals("tapir@Galaxy_S24_Ultra", parts[1])
    }

    @Test
    fun selfSignedCertificateParsesAndVerifies() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val now = System.currentTimeMillis()
        // Dates on both sides of 2050 exercise UTCTime and GeneralizedTime.
        val der = SelfSignedCertificate.build(kp.public, kp.private, Date(now), Date(now + 40L * 365 * 86_400_000))
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        cert.verify(kp.public)
        cert.checkValidity()
        assertEquals(3, cert.version)
        assertEquals("CN=Adb, O=Android, C=US", cert.subjectX500Principal.name.replace(",", ", "))
        assertEquals(kp.public, cert.publicKey)
        assertEquals("SHA256withRSA", cert.sigAlgName)

        val ec = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val ecCert = CertificateFactory.getInstance("X.509").generateCertificate(
            ByteArrayInputStream(SelfSignedCertificate.build(ec.public, ec.private, Date(now), Date(now + 86_400_000))),
        ) as X509Certificate
        ecCert.verify(ec.public)
    }
}
