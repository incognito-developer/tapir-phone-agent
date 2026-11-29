package app.tapir.agent.adb.crypto

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * SPAKE2 over edwards25519, wire-compatible with BoringSSL's `SPAKE2_*` API
 * (crypto/curve25519/spake25519.cc), which ADB pairing uses.
 *
 * Protocol, as BoringSSL implements it:
 *  - Ephemeral scalar `x`: 64 random bytes reduced mod l, then multiplied by 8 (the cofactor).
 *  - `pw` = SHA-512(password) reduced mod l, then (BoringSSL's "password scalar hack") l, 2l and
 *    4l are conditionally added so that `pw` becomes a multiple of 8 without changing it mod l.
 *  - Message = x*B + pw*M for Alice, x*B + pw*N for Bob (32-byte point encoding).
 *  - On receipt: K = x * (peerMsg - pw*N) for Alice (pw*M for Bob).
 *  - Key = SHA-512 over length-prefixed (8-byte little-endian length) fields, in this order:
 *    alice name, bob name, alice msg, bob msg, encoded K, and the full 64-byte SHA-512(password).
 *
 * This object is single-use, like the BoringSSL context.
 */
internal class Spake2(
    private val role: Role,
    myName: ByteArray,
    theirName: ByteArray,
    private val random: SecureRandom = SecureRandom(),
) {
    enum class Role { ALICE, BOB }

    private val myName = myName.copyOf()
    private val theirName = theirName.copyOf()
    private var privateScalar: ByteArray? = null
    private var passwordScalar: ByteArray? = null
    private var passwordHash: ByteArray? = null
    private var myMsg: ByteArray? = null
    private var done = false

    /** Generates this side's 32-byte message. */
    fun generateMessage(password: ByteArray): ByteArray {
        val seed = ByteArray(64).also { random.nextBytes(it) }
        try {
            return generateMessageWithSeed(password, seed)
        } finally {
            seed.fill(0)
        }
    }

    /** Deterministic variant for tests: [seed] stands in for BoringSSL's 64 random bytes. */
    internal fun generateMessageWithSeed(password: ByteArray, seed: ByteArray): ByteArray {
        check(myMsg == null) { "SPAKE2 message already generated" }
        require(seed.size == 64)

        val priv = leftShift3(Ed25519.reduceScalar(seed))
        val p = Ed25519.BASE.times(priv)

        val hash = sha512(password)
        val pwScalar = passwordScalar(hash)

        val mask = (if (role == Role.ALICE) Spake2Constants.M else Spake2Constants.N).times(pwScalar)
        val msg = (p + mask).encode()

        privateScalar = priv
        passwordScalar = pwScalar
        passwordHash = hash
        myMsg = msg
        return msg.copyOf()
    }

    /**
     * Processes the peer's message and returns the 64-byte shared key.
     * Throws [IllegalArgumentException] if the message is not a curve point.
     */
    fun processMessage(theirMsg: ByteArray): ByteArray {
        val priv = checkNotNull(privateScalar) { "generateMessage first" }
        check(!done) { "SPAKE2 context already used" }
        done = true
        require(theirMsg.size == 32) { "SPAKE2 message must be 32 bytes" }
        val qStar = EdPoint.decode(theirMsg) ?: throw IllegalArgumentException("peer SPAKE2 point not on curve")

        val peerMaskBase = if (role == Role.ALICE) Spake2Constants.N else Spake2Constants.M
        val q = qStar - peerMaskBase.times(passwordScalar!!)
        val shared = q.times(priv).encode()

        val my = myMsg!!
        val sha = MessageDigest.getInstance("SHA-512")
        if (role == Role.ALICE) {
            sha.updateWithLength(myName)
            sha.updateWithLength(theirName)
            sha.updateWithLength(my)
            sha.updateWithLength(theirMsg)
        } else {
            sha.updateWithLength(theirName)
            sha.updateWithLength(myName)
            sha.updateWithLength(theirMsg)
            sha.updateWithLength(my)
        }
        sha.updateWithLength(shared)
        sha.updateWithLength(passwordHash!!)
        val key = sha.digest()

        shared.fill(0)
        priv.fill(0)
        passwordScalar!!.fill(0)
        passwordHash!!.fill(0)
        return key
    }

    companion object {
        private fun sha512(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(data)

        private fun MessageDigest.updateWithLength(data: ByteArray) {
            val len = ByteArray(8)
            var l = data.size.toLong()
            for (i in 0 until 8) {
                len[i] = (l and 0xff).toByte()
                l = l ushr 8
            }
            update(len)
            update(data)
        }

        /** n * 8 on a 32-byte little-endian number, discarding bits shifted past bit 255. */
        internal fun leftShift3(n: ByteArray): ByteArray {
            val out = ByteArray(32)
            var carry = 0
            for (i in 0 until 32) {
                val b = n[i].toInt() and 0xff
                out[i] = ((b shl 3) or carry).toByte()
                carry = b ushr 5
            }
            return out
        }

        /**
         * SHA-512(password) mod l, then BoringSSL's fix-up: add l if bit 0 is set, then 2l if bit 1
         * is set, then 4l if bit 2 is set (each test made after the previous addition). The result
         * is congruent mod l and a multiple of 8, and below 8l < 2^256.
         */
        internal fun passwordScalar(passwordHash: ByteArray): ByteArray {
            var s = Ed25519.scalarToBigInteger(Ed25519.reduceScalar(passwordHash))
            val l = Ed25519.L
            if (s.testBit(0)) s = s.add(l)
            if (s.testBit(1)) s = s.add(l.shiftLeft(1))
            if (s.testBit(2)) s = s.add(l.shiftLeft(2))
            check(s.and(BigInteger.valueOf(7)).signum() == 0)
            return Ed25519.littleEndian32(s)
        }
    }
}

/** BoringSSL's SPAKE2 mask points (see the comment block at the top of spake25519.cc). */
internal object Spake2Constants {
    const val M_ENCODED = "5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"
    const val N_ENCODED = "10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"

    val M: EdPoint = EdPoint.decode(Hex.decode(M_ENCODED)) ?: error("M")
    val N: EdPoint = EdPoint.decode(Hex.decode(N_ENCODED)) ?: error("N")
}

internal object Hex {
    fun decode(s: String): ByteArray {
        val clean = s.filterNot { it.isWhitespace() }
        require(clean.length % 2 == 0)
        return ByteArray(clean.length / 2) { clean.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }

    fun encode(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
