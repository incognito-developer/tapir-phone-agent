package app.tapir.agent.adb.crypto

import java.math.BigInteger

/**
 * Arithmetic in GF(2^255 - 19).
 *
 * An element is a [LongArray] of 16 limbs in radix 2^16, least significant limb first. Limbs may
 * temporarily hold values outside [0, 2^16) (including negative values) between operations;
 * [carry] brings them back near that range and [toBytes] produces the canonical encoding.
 *
 * No operation branches on or indexes memory by element values, so the code has no data-dependent
 * control flow. (The JVM gives no hard constant-time guarantee, but nothing here invites a
 * timing difference either.)
 */
internal object Field25519 {
    const val LIMBS = 16

    /** p = 2^255 - 19 */
    val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))

    fun zero(): LongArray = LongArray(LIMBS)

    fun one(): LongArray = LongArray(LIMBS).also { it[0] = 1 }

    fun copy(a: LongArray): LongArray = a.copyOf()

    fun set(out: LongArray, a: LongArray) {
        System.arraycopy(a, 0, out, 0, LIMBS)
    }

    /**
     * One carry pass: every limb is moved into [0, 2^16) and its excess pushed into the next
     * limb. The excess of the top limb represents multiples of 2^256, and 2^256 = 38 (mod p).
     */
    fun carry(o: LongArray) {
        for (i in 0 until LIMBS) {
            val c = o[i] shr 16 // arithmetic shift: floor division, correct for negative limbs
            o[i] -= c shl 16
            if (i < LIMBS - 1) o[i + 1] += c else o[0] += 38 * c
        }
    }

    fun add(out: LongArray, a: LongArray, b: LongArray) {
        for (i in 0 until LIMBS) out[i] = a[i] + b[i]
    }

    fun sub(out: LongArray, a: LongArray, b: LongArray) {
        for (i in 0 until LIMBS) out[i] = a[i] - b[i]
    }

    fun mul(out: LongArray, a: LongArray, b: LongArray) {
        val t = LongArray(2 * LIMBS - 1)
        for (i in 0 until LIMBS) {
            val ai = a[i]
            for (j in 0 until LIMBS) t[i + j] += ai * b[j]
        }
        // Fold limbs 16..30 (weights 2^256..2^480) down: 2^256 = 38 (mod p).
        for (i in 0 until LIMBS - 1) t[i] += 38 * t[i + LIMBS]
        for (i in 0 until LIMBS) out[i] = t[i]
        carry(out)
        carry(out)
    }

    fun square(out: LongArray, a: LongArray) = mul(out, a, a)

    /** Constant-time conditional swap of [a] and [b] when [bit] is 1 (bit must be 0 or 1). */
    fun cswap(a: LongArray, b: LongArray, bit: Int) {
        val mask = -bit.toLong()
        for (i in 0 until LIMBS) {
            val t = mask and (a[i] xor b[i])
            a[i] = a[i] xor t
            b[i] = b[i] xor t
        }
    }

    /** Constant-time: out = bit ? b : out. */
    fun cmov(out: LongArray, b: LongArray, bit: Int) {
        val mask = -bit.toLong()
        for (i in 0 until LIMBS) out[i] = out[i] xor (mask and (out[i] xor b[i]))
    }

    /** Canonical little-endian 32-byte encoding (fully reduced mod p). */
    fun toBytes(a: LongArray): ByteArray {
        val t = a.copyOf()
        carry(t)
        carry(t)
        carry(t)
        // Now 0 <= t < 2^256 < 3p. Subtract p up to twice, in constant time.
        val m = LongArray(LIMBS)
        repeat(2) {
            m[0] = t[0] - 0xffed
            for (i in 1 until LIMBS - 1) {
                m[i] = t[i] - 0xffff - ((m[i - 1] shr 16) and 1)
                m[i - 1] = m[i - 1] and 0xffff
            }
            m[LIMBS - 1] = t[LIMBS - 1] - 0x7fff - ((m[LIMBS - 2] shr 16) and 1)
            val borrow = ((m[LIMBS - 1] shr 16) and 1).toInt()
            m[LIMBS - 2] = m[LIMBS - 2] and 0xffff
            // borrow == 1 means t < p: keep t. Otherwise take m = t - p.
            cswap(t, m, 1 - borrow)
        }
        val out = ByteArray(32)
        for (i in 0 until LIMBS) {
            out[2 * i] = (t[i] and 0xff).toByte()
            out[2 * i + 1] = ((t[i] shr 8) and 0xff).toByte()
        }
        return out
    }

    /** Loads 32 little-endian bytes, ignoring the top bit (bit 255). Does not require y < p. */
    fun fromBytes(s: ByteArray): LongArray {
        require(s.size == 32)
        val o = LongArray(LIMBS)
        for (i in 0 until LIMBS) {
            o[i] = (s[2 * i].toLong() and 0xff) or ((s[2 * i + 1].toLong() and 0xff) shl 8)
        }
        o[LIMBS - 1] = o[LIMBS - 1] and 0x7fff
        return o
    }

    fun fromBigInteger(v: BigInteger): LongArray {
        val r = v.mod(P)
        val be = r.toByteArray()
        val le = ByteArray(32)
        for (i in be.indices) {
            val pos = be.size - 1 - i
            if (pos < 32) le[pos] = be[i]
        }
        return fromBytes(le)
    }

    fun toBigInteger(a: LongArray): BigInteger {
        val le = toBytes(a)
        return BigInteger(1, le.reversedArray())
    }

    /** Low bit of the canonical encoding ("negative" in Ed25519 terms). */
    fun isNegative(a: LongArray): Int = toBytes(a)[0].toInt() and 1

    /** Constant-time equality of two field elements. */
    fun equal(a: LongArray, b: LongArray): Boolean =
        java.security.MessageDigest.isEqual(toBytes(a), toBytes(b))

    fun isZero(a: LongArray): Boolean = equal(a, zero())

    fun negate(out: LongArray, a: LongArray) {
        for (i in 0 until LIMBS) out[i] = -a[i]
    }

    /** a^(p-2) = a^-1. p - 2 = 2^255 - 21: every exponent bit set except bits 2 and 4. */
    fun invert(out: LongArray, a: LongArray) {
        val c = a.copyOf()
        for (bit in 253 downTo 0) {
            square(c, c)
            if (bit != 2 && bit != 4) mul(c, c, a)
        }
        set(out, c)
    }

    /** a^((p-5)/8). (p-5)/8 = 2^252 - 3: bits 251..0 set except bit 1. */
    fun pow2523(out: LongArray, a: LongArray) {
        val c = a.copyOf()
        for (bit in 250 downTo 0) {
            square(c, c)
            if (bit != 1) mul(c, c, a)
        }
        set(out, c)
    }
}
