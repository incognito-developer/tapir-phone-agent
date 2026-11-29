package app.tapir.agent.adb.crypto

import java.math.BigInteger
import java.security.MessageDigest
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import app.tapir.agent.adb.crypto.Field25519 as F

class Ed25519Test {
    private val p = F.P
    private val rnd = Random(1234)

    private fun randomBig(): BigInteger = BigInteger(260, rnd).mod(p)

    @Test
    fun fieldOperationsMatchBigInteger() {
        repeat(300) {
            val a = randomBig(); val b = randomBig()
            val fa = F.fromBigInteger(a); val fb = F.fromBigInteger(b)
            val o = F.zero()
            F.mul(o, fa, fb); assertEquals(a.multiply(b).mod(p), F.toBigInteger(o))
            F.add(o, fa, fb); assertEquals(a.add(b).mod(p), F.toBigInteger(o))
            F.sub(o, fa, fb); assertEquals(a.subtract(b).mod(p), F.toBigInteger(o))
            // sub result fed straight into mul (unreduced, possibly negative limbs)
            val d = F.zero(); F.sub(d, fa, fb); F.mul(o, d, d)
            assertEquals(a.subtract(b).pow(2).mod(p), F.toBigInteger(o))
            F.negate(o, fa); assertEquals(a.negate().mod(p), F.toBigInteger(o))
            if (a.signum() != 0) {
                F.invert(o, fa); assertEquals(a.modInverse(p), F.toBigInteger(o))
            }
        }
    }

    @Test
    fun canonicalEncodingOfEdgeValues() {
        for (v in listOf(BigInteger.ZERO, BigInteger.ONE, p.subtract(BigInteger.ONE), p.subtract(BigInteger.valueOf(19)))) {
            assertEquals(v, F.toBigInteger(F.fromBigInteger(v)))
        }
        // p itself and p+1 loaded raw (non-canonical) must reduce to 0 and 1.
        val raw = Ed25519.littleEndian32(p)
        assertEquals(BigInteger.ZERO, F.toBigInteger(F.fromBytes(raw)))
        val raw1 = Ed25519.littleEndian32(p.add(BigInteger.ONE))
        assertEquals(BigInteger.ONE, F.toBigInteger(F.fromBytes(raw1)))
    }

    @Test
    fun basePointIsStandard() {
        // RFC 8032 5.1: B = (15112221349535400772501151409588531511454012693041857206046113283949847762202, 4/5)
        val (x, y) = Ed25519.BASE.affine()
        assertEquals(
            BigInteger("15112221349535400772501151409588531511454012693041857206046113283949847762202"),
            BigInteger(1, x.reversedArray()),
        )
        assertEquals(BigInteger("46316835694926478169428394003475163141307993866256225615783033603165251855960"), BigInteger(1, y.reversedArray()))
        assertEquals("5866666666666666666666666666666666666666666666666666666666666666", Hex.encode(Ed25519.BASE.encode()))
        // l * B = identity
        assertTrue(Ed25519.BASE.times(Ed25519.littleEndian32(Ed25519.L)).isEqual(EdPoint.IDENTITY))
    }

    @Test
    fun groupLaws() {
        val a = Ed25519.BASE.times(Ed25519.reduceScalar(ByteArray(32) { 7 }))
        val b = Ed25519.BASE.times(Ed25519.reduceScalar(ByteArray(32) { 9 }))
        assertTrue((a + b).isEqual(b + a))
        assertTrue((a + a).isEqual(a.times(Ed25519.littleEndian32(BigInteger.TWO))))
        assertTrue((a - a).isEqual(EdPoint.IDENTITY))
        assertTrue((a + EdPoint.IDENTITY).isEqual(a))
        val decoded = assertNotNull(EdPoint.decode(a.encode()))
        assertTrue(decoded.isEqual(a))
        // (s1 + s2) * B = s1*B + s2*B, with scalars using all 256 bits
        val s1 = BigInteger(256, rnd); val s2 = BigInteger(255, rnd)
        val lhs = Ed25519.BASE.times(Ed25519.littleEndian32(s1.add(s2).mod(BigInteger.ONE.shiftLeft(256)).mod(Ed25519.L)))
        val rhs = Ed25519.BASE.times(Ed25519.littleEndian32(s1)) + Ed25519.BASE.times(Ed25519.littleEndian32(s2))
        assertTrue(lhs.isEqual(rhs))
    }

    @Test
    fun decodeRejectsNonPoints() {
        // y = 2 is not on the curve (x^2 = 3/(4d+1) is a non-square).
        val enc = ByteArray(32).also { it[0] = 2 }
        assertNull(EdPoint.decode(enc))
    }

    private class Vector(val secret: String, val public: String, val message: String, val signature: String)

    // RFC 8032 section 7.1, TEST 1, 2, 3 and SHA(abc).
    private val vectors = listOf(
        Vector(
            "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
            "",
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
        ),
        Vector(
            "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb",
            "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c",
            "72",
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
        ),
        Vector(
            "c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7",
            "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025",
            "af82",
            "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a",
        ),
        Vector(
            "833fe62409237b9d62ec77587520911e9a759cec1d19755b7da901b96dca3d42",
            "ec172b93ad5e563bf4932c70e1245034c35467ef2efd4d64ebf819683467e2bf",
            "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f",
            "dc2a4459e7369633a52b1bf277839a00201009a3efbf3ecb69bea2186c26b58909351fc9ac90b3ecfdfbc7c66431e0303dca179c138ac17ad9bef1177331a704",
        ),
    )

    private fun sha512(vararg parts: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-512").run { parts.forEach { update(it) }; digest() }

    @Test
    fun rfc8032Vectors() {
        for (v in vectors) {
            val h = sha512(Hex.decode(v.secret))
            val a = h.copyOfRange(0, 32)
            a[0] = (a[0].toInt() and 248).toByte()
            a[31] = ((a[31].toInt() and 127) or 64).toByte()
            val pub = Ed25519.BASE.times(a).encode()
            assertEquals(v.public, Hex.encode(pub))

            // Sign
            val msg = Hex.decode(v.message)
            val r = Ed25519.reduceScalar(sha512(h.copyOfRange(32, 64), msg))
            val rEnc = Ed25519.BASE.times(r).encode()
            val k = Ed25519.scalarToBigInteger(Ed25519.reduceScalar(sha512(rEnc, pub, msg)))
            val s = Ed25519.scalarToBigInteger(r).add(k.multiply(Ed25519.scalarToBigInteger(a))).mod(Ed25519.L)
            val sig = rEnc + Ed25519.littleEndian32(s)
            assertEquals(v.signature, Hex.encode(sig))

            // Verify: S*B == R + k*A, with R and A decoded from bytes
            val sigBytes = Hex.decode(v.signature)
            val rPoint = assertNotNull(EdPoint.decode(sigBytes.copyOfRange(0, 32)))
            val aPoint = assertNotNull(EdPoint.decode(Hex.decode(v.public)))
            val sB = Ed25519.BASE.times(sigBytes.copyOfRange(32, 64))
            assertTrue(sB.isEqual(rPoint + aPoint.times(Ed25519.littleEndian32(k))))
            assertContentEquals(Hex.decode(v.public), aPoint.encode())
        }
    }
}
