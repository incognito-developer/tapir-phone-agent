package app.tapir.agent.adb.crypto

import java.math.BigInteger
import app.tapir.agent.adb.crypto.Field25519 as F

/**
 * The edwards25519 group (-x^2 + y^2 = 1 + d x^2 y^2 over GF(2^255 - 19)), as used by Ed25519 and
 * by BoringSSL's SPAKE2 ("spake25519").
 *
 * Points use extended coordinates (X : Y : Z : T) with x = X/Z, y = Y/Z, x*y = T/Z. Addition uses
 * the unified formula for a = -1 twisted Edwards curves, which is complete on edwards25519, so the
 * same code adds, doubles and handles the identity without special cases.
 */
internal class EdPoint private constructor(
    val x: LongArray,
    val y: LongArray,
    val z: LongArray,
    val t: LongArray,
) {
    operator fun plus(q: EdPoint): EdPoint {
        val a = F.zero(); val b = F.zero(); val c = F.zero(); val d = F.zero()
        val t1 = F.zero(); val t2 = F.zero()
        F.sub(t1, y, x); F.sub(t2, q.y, q.x); F.mul(a, t1, t2)          // A = (Y1-X1)(Y2-X2)
        F.add(t1, y, x); F.add(t2, q.y, q.x); F.mul(b, t1, t2)          // B = (Y1+X1)(Y2+X2)
        F.mul(c, t, Ed25519.D2); F.mul(c, c, q.t)                       // C = T1 * 2d * T2
        F.mul(d, z, q.z); F.add(d, d, d)                                // D = 2 * Z1 * Z2
        val e = F.zero(); val f = F.zero(); val g = F.zero(); val h = F.zero()
        F.sub(e, b, a); F.sub(f, d, c); F.add(g, d, c); F.add(h, b, a)
        val x3 = F.zero(); val y3 = F.zero(); val z3 = F.zero(); val t3 = F.zero()
        F.mul(x3, e, f); F.mul(y3, g, h); F.mul(t3, e, h); F.mul(z3, f, g)
        return EdPoint(x3, y3, z3, t3)
    }

    operator fun unaryMinus(): EdPoint {
        val nx = F.zero(); F.negate(nx, x); F.carry(nx)
        val nt = F.zero(); F.negate(nt, t); F.carry(nt)
        return EdPoint(nx, F.copy(y), F.copy(z), nt)
    }

    operator fun minus(q: EdPoint): EdPoint = this + (-q)

    /**
     * Scalar multiplication by a 256-bit little-endian scalar. Every one of the 256 bits is used
     * (no clamping, no reduction), so callers get exactly `scalar * P` for the integer encoded.
     * Double-and-add-always with a constant-time select; no branch depends on the scalar.
     */
    fun times(scalarLe: ByteArray): EdPoint {
        require(scalarLe.size == 32) { "scalar must be 32 bytes" }
        var r = IDENTITY
        for (i in 255 downTo 0) {
            r = r + r
            val s = r + this
            val bit = (scalarLe[i ushr 3].toInt() ushr (i and 7)) and 1
            r = select(r, s, bit)
        }
        return r
    }

    /** Standard 32-byte encoding: y little-endian, with the sign (low bit) of x in bit 255. */
    fun encode(): ByteArray {
        val zi = F.zero(); F.invert(zi, z)
        val ax = F.zero(); F.mul(ax, x, zi)
        val ay = F.zero(); F.mul(ay, y, zi)
        val out = F.toBytes(ay)
        out[31] = (out[31].toInt() or (F.isNegative(ax) shl 7)).toByte()
        return out
    }

    /** Canonical little-endian affine coordinates (x, y). */
    fun affine(): Pair<ByteArray, ByteArray> {
        val zi = F.zero(); F.invert(zi, z)
        val ax = F.zero(); F.mul(ax, x, zi)
        val ay = F.zero(); F.mul(ay, y, zi)
        return F.toBytes(ax) to F.toBytes(ay)
    }

    /** Constant-time equality of the points (projective comparison). */
    fun isEqual(q: EdPoint): Boolean {
        val a = F.zero(); val b = F.zero()
        F.mul(a, x, q.z); F.mul(b, q.x, z)
        val xEq = F.equal(a, b)
        F.mul(a, y, q.z); F.mul(b, q.y, z)
        val yEq = F.equal(a, b)
        return xEq and yEq
    }

    companion object {
        val IDENTITY: EdPoint = EdPoint(F.zero(), F.one(), F.one(), F.zero())

        fun fromAffine(ax: LongArray, ay: LongArray): EdPoint {
            val t = F.zero(); F.mul(t, ax, ay)
            return EdPoint(F.copy(ax), F.copy(ay), F.one(), t)
        }

        private fun select(a: EdPoint, b: EdPoint, bit: Int): EdPoint {
            val x = F.copy(a.x); F.cmov(x, b.x, bit)
            val y = F.copy(a.y); F.cmov(y, b.y, bit)
            val z = F.copy(a.z); F.cmov(z, b.z, bit)
            val t = F.copy(a.t); F.cmov(t, b.t, bit)
            return EdPoint(x, y, z, t)
        }

        /**
         * Decodes a 32-byte point encoding. Returns null if no curve point has that y coordinate.
         *
         * Matches the leniency of BoringSSL's x25519_ge_frombytes_vartime (used by SPAKE2 to parse
         * the peer's message): the y coordinate is not required to be < p, and x = 0 with the sign
         * bit set is accepted. Runs in variable time, which is fine because it only ever sees
         * public data.
         */
        fun decode(s: ByteArray): EdPoint? {
            if (s.size != 32) return null
            val y = F.fromBytes(s)
            val sign = (s[31].toInt() ushr 7) and 1
            val y2 = F.zero(); F.square(y2, y)
            val u = F.zero(); F.sub(u, y2, F.one()); F.carry(u)            // u = y^2 - 1
            val v = F.zero(); F.mul(v, y2, Ed25519.D); F.add(v, v, F.one()); F.carry(v) // v = d y^2 + 1

            // x = u v^3 (u v^7)^((p-5)/8)
            val v3 = F.zero(); F.square(v3, v); F.mul(v3, v3, v)
            val v7 = F.zero(); F.square(v7, v3); F.mul(v7, v7, v)
            val uv7 = F.zero(); F.mul(uv7, u, v7)
            val x = F.zero(); F.pow2523(x, uv7)
            F.mul(x, x, v3); F.mul(x, x, u)

            val vx2 = F.zero(); F.square(vx2, x); F.mul(vx2, vx2, v)
            val negU = F.zero(); F.negate(negU, u); F.carry(negU)
            if (!F.equal(vx2, u)) {
                if (F.equal(vx2, negU)) {
                    F.mul(x, x, Ed25519.SQRT_M1)
                } else {
                    return null
                }
            }
            if (F.isNegative(x) != sign) {
                F.negate(x, x); F.carry(x)
            }
            return fromAffine(x, y)
        }
    }
}

internal object Ed25519 {
    private val P = F.P

    /** Group order of the prime-order subgroup: l = 2^252 + 27742317777372353535851937790883648493. */
    val L: BigInteger = BigInteger.ONE.shiftLeft(252)
        .add(BigInteger("27742317777372353535851937790883648493"))

    private val dBig: BigInteger =
        BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)

    /** d = -121665/121666 */
    val D: LongArray = F.fromBigInteger(dBig)

    /** 2d */
    val D2: LongArray = F.fromBigInteger(dBig.shiftLeft(1))

    /** sqrt(-1) = 2^((p-1)/4) */
    val SQRT_M1: LongArray =
        F.fromBigInteger(BigInteger.valueOf(2).modPow(P.subtract(BigInteger.ONE).shiftRight(2), P))

    /** Base point B: y = 4/5, x positive (even). */
    val BASE: EdPoint = run {
        val y = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
        EdPoint.decode(littleEndian32(y)) ?: error("base point")
    }

    /** Reduces a little-endian integer of any length modulo l, returning 32 little-endian bytes. */
    fun reduceScalar(le: ByteArray): ByteArray = littleEndian32(BigInteger(1, le.reversedArray()).mod(L))

    fun littleEndian32(v: BigInteger): ByteArray {
        require(v.signum() >= 0 && v.bitLength() <= 256) { "value does not fit in 256 bits" }
        val be = v.toByteArray()
        val out = ByteArray(32)
        for (i in be.indices) {
            val pos = be.size - 1 - i
            if (pos < 32) out[pos] = be[i]
        }
        return out
    }

    fun scalarToBigInteger(le: ByteArray): BigInteger = BigInteger(1, le.reversedArray())
}
