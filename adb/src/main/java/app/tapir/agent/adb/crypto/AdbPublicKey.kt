package app.tapir.agent.adb.crypto

import java.math.BigInteger
import java.security.interfaces.RSAPublicKey
import java.util.Base64

/**
 * ADB's own RSA public key format (system/core/libcrypto_utils/android_pubkey.cpp), 524 bytes of
 * little-endian 32-bit words:
 *
 *     uint32 modulus_size_words   (= 64 for RSA-2048)
 *     uint32 n0inv                (= -1 / n mod 2^32)
 *     uint8  modulus[256]         (n, little-endian)
 *     uint8  rr[256]              ((2^2048)^2 mod n, little-endian)
 *     uint32 exponent
 *
 * The string form, as in `~/.android/adbkey.pub` and in the pairing PeerInfo, is
 * `base64(encoded) + " " + comment` (adbd and the framework split on whitespace and decode the
 * first token; the framework shows the comment as the paired device's name).
 */
internal object AdbPublicKey {
    const val MODULUS_BYTES = 256
    const val ENCODED_SIZE = 4 + 4 + MODULUS_BYTES + MODULUS_BYTES + 4

    fun encode(key: RSAPublicKey): ByteArray = encode(key.modulus, key.publicExponent)

    fun encode(n: BigInteger, e: BigInteger): ByteArray {
        require(n.bitLength() in (MODULUS_BYTES * 8 - 7)..(MODULUS_BYTES * 8)) {
            "ADB requires a 2048-bit RSA modulus"
        }
        require(e.bitLength() <= 32)
        val out = ByteArray(ENCODED_SIZE)
        putLe32(out, 0, MODULUS_BYTES / 4L)

        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = r32.subtract(n.mod(r32).modInverse(r32)).mod(r32)
        putLe32(out, 4, n0inv.toLong())

        putLe(out, 8, n, MODULUS_BYTES)
        val rr = BigInteger.ONE.shiftLeft(MODULUS_BYTES * 8 * 2).mod(n)
        putLe(out, 8 + MODULUS_BYTES, rr, MODULUS_BYTES)
        putLe32(out, 8 + 2 * MODULUS_BYTES, e.toLong())
        return out
    }

    /** Parses the binary form back to (n, e). Used for validation and tests. */
    fun decode(encoded: ByteArray): Pair<BigInteger, BigInteger> {
        require(encoded.size >= ENCODED_SIZE) { "encoded ADB key too short" }
        val words = getLe32(encoded, 0)
        require(words == MODULUS_BYTES / 4L) { "unexpected modulus size $words words" }
        val n = BigInteger(1, encoded.copyOfRange(8, 8 + MODULUS_BYTES).reversedArray())
        val e = BigInteger.valueOf(getLe32(encoded, 8 + 2 * MODULUS_BYTES))
        return n to e
    }

    /** `base64(encode(key)) + " " + comment`, the format adbd stores and the pairing PeerInfo carries. */
    fun toAdbString(key: RSAPublicKey, comment: String): String {
        val c = sanitizeComment(comment)
        return Base64.getEncoder().encodeToString(encode(key)) + " " + c
    }

    /** The comment must be a single whitespace-free token (the framework splits on `\s+`). */
    fun sanitizeComment(comment: String): String {
        val cleaned = comment.map { ch ->
            if (ch.isLetterOrDigit() || ch in "@._-") ch else '_'
        }.joinToString("").take(64)
        return cleaned.ifEmpty { "tapir@android" }
    }

    private fun putLe32(out: ByteArray, off: Int, v: Long) {
        for (i in 0 until 4) out[off + i] = ((v ushr (8 * i)) and 0xff).toByte()
    }

    private fun getLe32(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 4) v = v or ((b[off + i].toLong() and 0xff) shl (8 * i))
        return v
    }

    private fun putLe(out: ByteArray, off: Int, v: BigInteger, len: Int) {
        val be = v.toByteArray()
        for (i in be.indices) {
            val pos = be.size - 1 - i
            if (pos < len) out[off + pos] = be[i]
        }
    }
}
