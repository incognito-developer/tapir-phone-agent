package app.tapir.agent.adb.crypto

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.util.Calendar
import java.util.Date
import java.util.TimeZone

/** Minimal DER (ITU-T X.690) encoder: only what a self-signed certificate needs. */
internal object Der {
    fun tlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        writeLength(out, content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun writeLength(out: ByteArrayOutputStream, len: Int) {
        when {
            len < 0x80 -> out.write(len)
            len <= 0xff -> { out.write(0x81); out.write(len) }
            len <= 0xffff -> { out.write(0x82); out.write(len ushr 8); out.write(len and 0xff) }
            else -> { out.write(0x83); out.write(len ushr 16); out.write((len ushr 8) and 0xff); out.write(len and 0xff) }
        }
    }

    fun sequence(vararg items: ByteArray): ByteArray = tlv(0x30, concat(*items))
    fun set(vararg items: ByteArray): ByteArray = tlv(0x31, concat(*items))
    fun integer(v: BigInteger): ByteArray = tlv(0x02, v.toByteArray())
    fun integer(v: Long): ByteArray = integer(BigInteger.valueOf(v))
    fun nul(): ByteArray = byteArrayOf(0x05, 0x00)
    fun bitString(bytes: ByteArray): ByteArray = tlv(0x03, byteArrayOf(0) + bytes)
    fun printableString(s: String): ByteArray = tlv(0x13, s.toByteArray(Charsets.US_ASCII))
    fun utf8String(s: String): ByteArray = tlv(0x0c, s.toByteArray(Charsets.UTF_8))
    fun explicit(tagNumber: Int, content: ByteArray): ByteArray = tlv(0xa0 or tagNumber, content)

    fun oid(dotted: String): ByteArray {
        val parts = dotted.split('.').map { it.toLong() }
        val out = ByteArrayOutputStream()
        out.write((parts[0] * 40 + parts[1]).toInt())
        for (p in parts.drop(2)) {
            val stack = ArrayList<Int>()
            var v = p
            stack.add((v and 0x7f).toInt())
            v = v ushr 7
            while (v > 0) {
                stack.add(((v and 0x7f) or 0x80).toInt())
                v = v ushr 7
            }
            for (b in stack.asReversed()) out.write(b)
        }
        return tlv(0x06, out.toByteArray())
    }

    /** UTCTime before 2050, GeneralizedTime from 2050 on (RFC 5280 4.1.2.5). */
    fun time(date: Date): ByteArray {
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { time = date }
        val y = c.get(Calendar.YEAR)
        val rest = "%02d%02d%02d%02d%02dZ".format(
            c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH),
            c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), c.get(Calendar.SECOND),
        )
        return if (y < 2050) {
            tlv(0x17, ("%02d".format(y % 100) + rest).toByteArray(Charsets.US_ASCII))
        } else {
            tlv(0x18, ("%04d".format(y) + rest).toByteArray(Charsets.US_ASCII))
        }
    }

    fun concat(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (i in items) out.write(i)
        return out.toByteArray()
    }
}

/**
 * Builds a self-signed X.509 v3 certificate (sha256WithRSAEncryption) for an RSA key, in DER.
 * Mirrors the fields of the certificate ADB generates (subject = issuer = C=US, O=Android, CN=Adb),
 * without extensions. adbd only compares the certificate's public key with its list of paired
 * keys; nothing else in the certificate is checked.
 */
internal object SelfSignedCertificate {
    private const val SHA256_WITH_RSA = "1.2.840.113549.1.1.11"
    private const val ECDSA_WITH_SHA256 = "1.2.840.10045.4.3.2"

    /** Signs with SHA256withRSA for RSA keys, SHA256withECDSA for EC keys (used by the TLS self-test). */
    fun build(
        publicKey: PublicKey,
        privateKey: PrivateKey,
        notBefore: Date,
        notAfter: Date,
        serial: BigInteger = BigInteger.ONE,
    ): ByteArray {
        val ec = privateKey.algorithm == "EC"
        // RFC 5758: ecdsa-with-SHA256 has absent parameters; RFC 4055: RSA has NULL parameters.
        val algorithm = if (ec) Der.sequence(Der.oid(ECDSA_WITH_SHA256)) else Der.sequence(Der.oid(SHA256_WITH_RSA), Der.nul())
        val name = Der.sequence(
            Der.set(Der.sequence(Der.oid("2.5.4.6"), Der.printableString("US"))),
            Der.set(Der.sequence(Der.oid("2.5.4.10"), Der.utf8String("Android"))),
            Der.set(Der.sequence(Der.oid("2.5.4.3"), Der.utf8String("Adb"))),
        )
        val tbs = Der.sequence(
            Der.explicit(0, Der.integer(2)), // v3
            Der.integer(serial),
            algorithm,
            name,
            Der.sequence(Der.time(notBefore), Der.time(notAfter)),
            name,
            publicKey.encoded, // X.509 SubjectPublicKeyInfo, already DER
        )
        val sig = Signature.getInstance(if (ec) "SHA256withECDSA" else "SHA256withRSA").run {
            initSign(privateKey)
            update(tbs)
            sign()
        }
        return Der.sequence(tbs, algorithm, Der.bitString(sig))
    }
}
