package app.tapir.agent.adb.crypto

import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** HKDF (RFC 5869) with HMAC-SHA256, composed from the platform's HMAC. */
internal object Hkdf {
    private const val HASH_LEN = 32

    fun extract(salt: ByteArray?, ikm: ByteArray): ByteArray {
        // RFC 5869: an absent salt is HashLen zero bytes. (BoringSSL's HKDF with salt_len == 0 uses
        // an empty HMAC key, which HMAC zero-pads to the same block.) The JCA rejects empty keys.
        val key = if (salt == null || salt.isEmpty()) ByteArray(HASH_LEN) else salt
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(ikm)
    }

    fun expand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..255 * HASH_LEN)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(length)
        var t = ByteArray(0)
        var pos = 0
        var counter = 1
        while (pos < length) {
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val n = minOf(t.size, length - pos)
            System.arraycopy(t, 0, out, pos, n)
            pos += n
            counter++
        }
        return out
    }

    fun derive(ikm: ByteArray, salt: ByteArray?, info: ByteArray, length: Int): ByteArray {
        val prk = extract(salt, ikm)
        try {
            return expand(prk, info, length)
        } finally {
            prk.fill(0)
        }
    }
}

/**
 * The AES-128-GCM channel ADB pairing runs inside TLS after SPAKE2
 * (pairing_auth/aes_128_gcm.cpp):
 *  - key = HKDF-SHA256(ikm = 64-byte SPAKE2 key, no salt, info = "adb pairing_auth aes-128-gcm key"), 16 bytes
 *  - 12-byte nonce: a 64-bit message counter in little-endian byte order, then four zero bytes;
 *    independent counters for each direction, both starting at 0
 *  - 16-byte tag appended, no associated data.
 */
internal class PairingCipher(spake2Key: ByteArray) {
    private val key = SecretKeySpec(Hkdf.derive(spake2Key, null, INFO, 16), "AES")
    private var encryptCounter = 0L
    private var decryptCounter = 0L

    fun encrypt(plaintext: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce(encryptCounter)))
        val out = c.doFinal(plaintext)
        encryptCounter++
        return out
    }

    /** Throws [GeneralSecurityException] (AEADBadTagException) if the tag does not verify. */
    @Throws(GeneralSecurityException::class)
    fun decrypt(ciphertext: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce(decryptCounter)))
        val out = c.doFinal(ciphertext)
        decryptCounter++
        return out
    }

    companion object {
        val INFO: ByteArray = "adb pairing_auth aes-128-gcm key".toByteArray(Charsets.US_ASCII)
        const val TAG_SIZE = 16

        internal fun nonce(counter: Long): ByteArray {
            val n = ByteArray(12)
            var v = counter
            for (i in 0 until 8) {
                n[i] = (v and 0xff).toByte()
                v = v ushr 8
            }
            return n
        }
    }
}
