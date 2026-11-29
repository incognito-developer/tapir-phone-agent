package app.tapir.agent.brain

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The user's API keys, one per [KeySlot]. The settings screen only ever learns whether a key is
 * saved and its last four characters ([tail]); [load] is for building the provider client.
 * Implementations never log, print or throw a key.
 */
internal interface KeyVault {
    fun save(slot: KeySlot, key: String): Boolean
    fun load(slot: KeySlot): String?
    fun forget(slot: KeySlot)
    fun saved(slot: KeySlot): Boolean
    fun tail(slot: KeySlot): String?

    companion object {
        /** The last four characters shown as "Key saved ····abcd" (null for very short keys). */
        fun tailOf(key: String): String? = key.trim().takeIf { it.length >= 8 }?.takeLast(4)
    }
}

/** For tests and previews. */
internal class MemoryKeyVault : KeyVault {
    private val keys = HashMap<KeySlot, String>()
    override fun save(slot: KeySlot, key: String): Boolean {
        keys[slot] = key.trim()
        return true
    }
    override fun load(slot: KeySlot): String? = keys[slot]
    override fun forget(slot: KeySlot) {
        keys.remove(slot)
    }
    override fun saved(slot: KeySlot) = slot in keys
    override fun tail(slot: KeySlot): String? = keys[slot]?.let(KeyVault::tailOf)
    override fun toString() = "MemoryKeyVault(${keys.size} keys)"
}

/**
 * Keys encrypted with an AES-256-GCM key that lives in the Android Keystore (generated there,
 * never exportable, usable only by this app). Each key is stored as IV + ciphertext (Base64) in
 * app-private preferences, which the manifest excludes from cloud backup and device transfer
 * (the Keystore key would not travel anyway, so a restored copy could not be decrypted). A value
 * that cannot be decrypted (Keystore key lost, e.g. after a lock-screen reset on some devices)
 * reads as "no key".
 */
internal class AndroidKeyVault(context: Context) : KeyVault {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun save(slot: KeySlot, key: String): Boolean {
        val plain = key.trim()
        if (plain.isEmpty()) return false
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val sealed = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            prefs.edit()
                .putString(valueKey(slot), Base64.encodeToString(sealed, Base64.NO_WRAP))
                .putString(tailKey(slot), KeyVault.tailOf(plain))
                .apply()
            true
        } catch (e: GeneralSecurityException) {
            // The exception names an algorithm or provider problem, never the key.
            android.util.Log.w(TAG, "key not saved: ${e.javaClass.simpleName}")
            false
        }
    }

    override fun load(slot: KeySlot): String? {
        val stored = prefs.getString(valueKey(slot), null) ?: return null
        return try {
            val sealed = Base64.decode(stored, Base64.NO_WRAP)
            if (sealed.size <= IV_BYTES) return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
            String(cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES), Charsets.UTF_8)
        } catch (e: GeneralSecurityException) {
            android.util.Log.w(TAG, "saved key unreadable: ${e.javaClass.simpleName}")
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    override fun forget(slot: KeySlot) {
        prefs.edit().remove(valueKey(slot)).remove(tailKey(slot)).apply()
    }

    override fun saved(slot: KeySlot): Boolean = prefs.contains(valueKey(slot))

    override fun tail(slot: KeySlot): String? = prefs.getString(tailKey(slot), null)

    override fun toString() = "AndroidKeyVault"

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return gen.generateKey()
    }

    private fun valueKey(slot: KeySlot) = "key_${slot.name.lowercase()}"
    private fun tailKey(slot: KeySlot) = "tail_${slot.name.lowercase()}"

    private companion object {
        const val TAG = "TapirKeys"
        const val PREFS = "tapir_keys"
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "tapir_api_keys_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
