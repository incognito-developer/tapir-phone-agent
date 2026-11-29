package app.tapir.agent.adb.crypto

import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class HkdfAndCipherTest {
    private fun h(s: String) = Hex.decode(s)

    @Test
    fun rfc5869TestCase1() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = h("000102030405060708090a0b0c")
        val info = h("f0f1f2f3f4f5f6f7f8f9")
        val prk = Hkdf.extract(salt, ikm)
        assertEquals("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5", Hex.encode(prk))
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            Hex.encode(Hkdf.expand(prk, info, 42)),
        )
    }

    @Test
    fun rfc5869TestCase2() {
        val ikm = ByteArray(80) { it.toByte() }
        val salt = ByteArray(80) { (0x60 + it).toByte() }
        val info = ByteArray(80) { (0xb0 + it).toByte() }
        val prk = Hkdf.extract(salt, ikm)
        assertEquals("06a6b88c5853361a06104c9ceb35b45cef760014904671014a193f40c15fc244", Hex.encode(prk))
        assertEquals(
            "b11e398dc80327a1c8e7f78c596a49344f012eda2d4efad8a050cc4c19afa97c59045a99cac7827271cb41c65e590e09" +
                "da3275600c2f09b8367793a9aca3db71cc30c58179ec3e87c14c01d5c1f3434f1d87",
            Hex.encode(Hkdf.expand(prk, info, 82)),
        )
    }

    @Test
    fun rfc5869TestCase3EmptySaltAndInfo() {
        val ikm = ByteArray(22) { 0x0b }
        val prk = Hkdf.extract(null, ikm)
        assertEquals("19ef24a32c717b167f33a91d6f648bdf96596776afdb6377ac434c1c293ccb04", Hex.encode(prk))
        assertEquals(
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
            Hex.encode(Hkdf.derive(ikm, ByteArray(0), ByteArray(0), 42)),
        )
    }

    @Test
    fun nonceIsLittleEndianCounterThenZeros() {
        assertEquals("000000000000000000000000", Hex.encode(PairingCipher.nonce(0)))
        assertEquals("010000000000000000000000", Hex.encode(PairingCipher.nonce(1)))
        assertEquals("020100000000000000000000", Hex.encode(PairingCipher.nonce(0x0102)))
    }

    @Test
    fun cipherMatchesIndependentGcmAndCountsPerDirection() {
        val spakeKey = ByteArray(64) { (it * 7).toByte() }
        val a = PairingCipher(spakeKey)
        val b = PairingCipher(spakeKey)
        val key = Hkdf.derive(spakeKey, null, "adb pairing_auth aes-128-gcm key".toByteArray(), 16)
        val m0 = "hello".toByteArray()
        val c0 = a.encrypt(m0)
        assertEquals(m0.size + PairingCipher.TAG_SIZE, c0.size)
        val ref = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, ByteArray(12)))
        }.doFinal(c0)
        assertContentEquals(m0, ref)
        val c1 = a.encrypt(m0)
        assertContentEquals(m0, b.decrypt(c0))
        assertContentEquals(m0, b.decrypt(c1)) // second message uses nonce 1
        // Out-of-order / tampered data fails authentication.
        assertFailsWith<AEADBadTagException> { PairingCipher(spakeKey).decrypt(c1) }
        assertFailsWith<AEADBadTagException> { PairingCipher(ByteArray(64)).decrypt(c0) }
    }
}
