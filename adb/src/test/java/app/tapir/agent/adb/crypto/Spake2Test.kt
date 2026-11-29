package app.tapir.agent.adb.crypto

import app.tapir.agent.adb.pairing.PairingProtocol
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Spake2Test {

    /** BoringSSL's generator script: v = SHA256(seed); while decodepoint(v) fails: v = SHA256(v). */
    private fun genpoint(seed: String): EdPoint {
        var v = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.US_ASCII))
        while (true) {
            EdPoint.decode(v)?.let { return it }
            v = MessageDigest.getInstance("SHA-256").digest(v)
        }
    }

    private fun table(name: String): ByteArray {
        val text = javaClass.classLoader!!.getResource("spake25519_precomp.txt")!!.readText()
        val line = text.lines().first { it.startsWith("$name=") }
        return Hex.decode(line.substringAfter('='))
    }

    @Test
    fun maskPointsMatchBoringSslSeedsAndEncodings() {
        val n = genpoint("edwards25519 point generation seed (N)")
        val m = genpoint("edwards25519 point generation seed (M)")
        assertEquals(Spake2Constants.N_ENCODED, Hex.encode(n.encode()))
        assertEquals(Spake2Constants.M_ENCODED, Hex.encode(m.encode()))
        assertTrue(n.isEqual(Spake2Constants.N))
        assertTrue(m.isEqual(Spake2Constants.M))
        // Decimal coordinates from the comment in spake25519.cc
        val (nx, ny) = Spake2Constants.N.affine()
        assertEquals(BigInteger("49918732221787544735331783592030787422991506689877079631459872391322455579424"), BigInteger(1, nx.reversedArray()))
        assertEquals(BigInteger("54629554431565467720832445949441049581317094546788069926228343916274969994000"), BigInteger(1, ny.reversedArray()))
        val (mx, my) = Spake2Constants.M.affine()
        assertEquals(BigInteger("31406539342727633121250288103050113562375374900226415211311216773867585644232"), BigInteger(1, mx.reversedArray()))
        assertEquals(BigInteger("21177308356423958466833845032658859666296341766942662650232962324899758529114"), BigInteger(1, my.reversedArray()))
    }

    /** All 15 entries of BoringSSL's precomputation tables, recomputed with our group arithmetic. */
    @Test
    fun precomputationTablesMatchBoringSslByteForByte() {
        for ((name, point) in listOf("kSpakeNSmallPrecomp" to Spake2Constants.N, "kSpakeMSmallPrecomp" to Spake2Constants.M)) {
            val expected = table(name)
            assertEquals(960, expected.size)
            for (i in 1..15) {
                var k = BigInteger.ZERO
                if (i and 1 != 0) k = k.add(BigInteger.ONE)
                if (i and 2 != 0) k = k.add(BigInteger.ONE.shiftLeft(64))
                if (i and 4 != 0) k = k.add(BigInteger.ONE.shiftLeft(128))
                if (i and 8 != 0) k = k.add(BigInteger.ONE.shiftLeft(192))
                val (x, y) = point.times(Ed25519.littleEndian32(k)).affine()
                val off = (i - 1) * 64
                assertContentEquals(expected.copyOfRange(off, off + 32), x, "$name[$i].x")
                assertContentEquals(expected.copyOfRange(off + 32, off + 64), y, "$name[$i].y")
            }
        }
    }

    @Test
    fun passwordScalarHackKeepsResidueAndClearsLowBits() {
        val rnd = SecureRandom()
        repeat(64) {
            val hash = ByteArray(64).also { rnd.nextBytes(it) }
            val s = Ed25519.scalarToBigInteger(Spake2.passwordScalar(hash))
            val reduced = Ed25519.scalarToBigInteger(Ed25519.reduceScalar(hash))
            assertEquals(reduced, s.mod(Ed25519.L))
            assertEquals(0, s.mod(BigInteger.valueOf(8)).toInt())
            assertTrue(s < Ed25519.L.shiftLeft(3))
        }
    }

    @Test
    fun leftShift3() {
        val n = Ed25519.littleEndian32(BigInteger("123456789012345678901234567890"))
        assertEquals(BigInteger("123456789012345678901234567890").shiftLeft(3), Ed25519.scalarToBigInteger(Spake2.leftShift3(n)))
    }

    private fun pair(clientPw: ByteArray, serverPw: ByteArray): Pair<ByteArray, ByteArray> {
        val alice = Spake2(Spake2.Role.ALICE, PairingProtocol.CLIENT_NAME, PairingProtocol.SERVER_NAME)
        val bob = Spake2(Spake2.Role.BOB, PairingProtocol.SERVER_NAME, PairingProtocol.CLIENT_NAME)
        val ma = alice.generateMessage(clientPw)
        val mb = bob.generateMessage(serverPw)
        return alice.processMessage(mb) to bob.processMessage(ma)
    }

    @Test
    fun clientAndServerAgreeOnKey() {
        val pw = "123456".toByteArray() + ByteArray(64) { it.toByte() }
        repeat(5) {
            val (ka, kb) = pair(pw, pw)
            assertEquals(64, ka.size)
            assertContentEquals(ka, kb)
        }
    }

    @Test
    fun wrongPasswordGivesDifferentKeys() {
        val ekm = ByteArray(64) { 3 }
        val (ka, kb) = pair("123456".toByteArray() + ekm, "123457".toByteArray() + ekm)
        assertFalse(ka.contentEquals(kb))
        // Same code but different TLS exporter values (a relayed TLS session) also fails.
        val (kc, kd) = pair("123456".toByteArray() + ekm, "123456".toByteArray() + ByteArray(64) { 4 })
        assertFalse(kc.contentEquals(kd))
    }

    @Test
    fun deterministicTranscriptIsReproducible() {
        // Same seeds and password give the same messages and key on both sides: guards against
        // accidental use of randomness or state outside the documented inputs.
        val pw = "000000".toByteArray()
        fun run(): Triple<ByteArray, ByteArray, ByteArray> {
            val a = Spake2(Spake2.Role.ALICE, PairingProtocol.CLIENT_NAME, PairingProtocol.SERVER_NAME)
            val b = Spake2(Spake2.Role.BOB, PairingProtocol.SERVER_NAME, PairingProtocol.CLIENT_NAME)
            val ma = a.generateMessageWithSeed(pw, ByteArray(64) { 1 })
            val mb = b.generateMessageWithSeed(pw, ByteArray(64) { 2 })
            val k = a.processMessage(mb)
            assertContentEquals(k, b.processMessage(ma))
            return Triple(ma, mb, k)
        }
        val r1 = run(); val r2 = run()
        assertContentEquals(r1.first, r2.first)
        assertContentEquals(r1.third, r2.third)
        // Alice's message = 8*r*B + pw*M; recompute independently.
        val r = Ed25519.scalarToBigInteger(Ed25519.reduceScalar(ByteArray(64) { 1 })).shiftLeft(3)
        val pwS = Spake2.passwordScalar(MessageDigest.getInstance("SHA-512").digest(pw))
        val expected = Ed25519.BASE.times(Ed25519.littleEndian32(r)) + Spake2Constants.M.times(pwS)
        assertContentEquals(expected.encode(), r1.first)
    }

    @Test
    fun rejectsMalformedPeerMessage() {
        val a = Spake2(Spake2.Role.ALICE, PairingProtocol.CLIENT_NAME, PairingProtocol.SERVER_NAME)
        a.generateMessage("1".toByteArray())
        assertFailsWith<IllegalArgumentException> { a.processMessage(ByteArray(32).also { it[0] = 2 }) }
    }

    @Test
    fun namesIncludeNulTerminator() {
        assertEquals(16, PairingProtocol.CLIENT_NAME.size)
        assertEquals(0, PairingProtocol.CLIENT_NAME.last().toInt())
        assertEquals("adb pair server\u0000", String(PairingProtocol.SERVER_NAME, Charsets.US_ASCII))
        assertEquals(10, PairingProtocol.EXPORTER_LABEL.toByteArray(Charsets.US_ASCII).size)
    }
}
