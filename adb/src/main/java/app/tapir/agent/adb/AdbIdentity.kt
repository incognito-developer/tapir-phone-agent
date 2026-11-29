package app.tapir.agent.adb

import android.content.Context
import android.net.ssl.SSLSockets
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.tapir.agent.adb.crypto.AdbPublicKey
import app.tapir.agent.adb.crypto.SelfSignedCertificate
import app.tapir.agent.adb.pairing.TlsExporter
import app.tapir.agent.adb.tls.TlsIdentity
import app.tapir.agent.adb.tls.TlsSelfTest
import java.io.ByteArrayInputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAKeyGenParameterSpec
import java.util.Date
import java.util.Properties
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLSocket
import javax.security.auth.x500.X500Principal

/** Where the private key lives. */
enum class AdbKeyStorage {
    /** Non-exportable AndroidKeyStore RSA key; TLS signatures are delegated to Keystore. */
    ANDROID_KEYSTORE,

    /** App-private RSA key, encrypted at rest (AES-256-GCM) with a non-exportable AndroidKeyStore key. */
    ENCRYPTED_FILE,
}

/** Public description of this app's ADB identity. */
class AdbIdentity internal constructor(
    internal val tls: TlsIdentity,
    /** The `base64 comment` string sent to the device at pairing (the device lists the comment as the paired device name). */
    val adbPublicKey: String,
    val storage: AdbKeyStorage,
    /** Result of the on-device TLS self-test made when the identity was created. */
    val selfTestDetail: String,
) {
    /** SHA-256 of the DER SubjectPublicKeyInfo, hex (what adbd logs as the key fingerprint). */
    val fingerprintSha256: String by lazy {
        MessageDigest.getInstance("SHA-256").digest(tls.certificate.publicKey.encoded)
            .joinToString("") { "%02X".format(it.toInt() and 0xff) }
    }

    /** MD5 fingerprint as Settings shows it under "Paired devices" (colon-separated). */
    val fingerprintMd5: String by lazy {
        val raw = java.util.Base64.getDecoder().decode(adbPublicKey.substringBefore(' '))
        MessageDigest.getInstance("MD5").digest(raw).joinToString(":") { "%02X".format(it.toInt() and 0xff) }
    }
}

/** `android.net.ssl.SSLSockets.exportKeyingMaterial` (public API since 31, our minSdk). */
internal object AndroidTlsExporter : TlsExporter {
    override fun export(socket: SSLSocket, label: String, length: Int): ByteArray {
        if (!SSLSockets.isSupportedSocket(socket)) error("socket is not a platform (Conscrypt) SSLSocket")
        return SSLSockets.exportKeyingMaterial(socket, label, null, length)
            ?: error("TLS exporter returned nothing")
    }
}

/**
 * Creates and persists the identity. Policy: try a non-exportable AndroidKeyStore key and keep it
 * only if the on-device TLS self-test passes (TLS 1.3 client auth through Conscrypt's Keystore
 * delegation); otherwise fall back to an RSA key generated in software, stored encrypted with a
 * Keystore AES key. The choice is persisted, so it is made once per installation.
 */
internal class AdbIdentityStore(context: Context, private val keyComment: String, private val trace: AdbTrace) {
    private val dir = File(context.noBackupFilesDir, "tapir-adb").apply { mkdirs() }
    private val metaFile = File(dir, "identity.properties")
    private val wrappedKeyFile = File(dir, "identity.key.enc")
    private val certFile = File(dir, "identity.crt")
    // Process-wide: several AdbClient instances (service, UI) must share one identity, and a reset
    // through one of them must not leave a stale key cached in another.
    private val lock get() = processLock
    private var cached: AdbIdentity?
        get() = processCached
        set(v) { processCached = v }

    fun loadOrCreate(): AdbIdentity = synchronized(lock) {
        cached?.let { return it }
        val loaded = try {
            load()
        } catch (e: Exception) {
            trace.event(AdbStage.ERROR, "stored identity unreadable (${e.javaClass.simpleName}: ${e.message}); creating a new one (re-pairing needed)")
            null
        }
        val id = loaded ?: create()
        cached = id
        id
    }

    fun peek(): AdbIdentity? = synchronized(lock) { cached ?: runCatching { load() }.getOrNull()?.also { cached = it } }

    fun reset() = synchronized(lock) {
        cached = null
        val ks = keyStore()
        if (ks.containsAlias(KEY_ALIAS)) ks.deleteEntry(KEY_ALIAS)
        if (ks.containsAlias(WRAP_ALIAS)) ks.deleteEntry(WRAP_ALIAS)
        metaFile.delete(); wrappedKeyFile.delete(); certFile.delete()
        trace.event(AdbStage.IDENTITY, "identity deleted")
    }

    /** Re-runs the TLS self-test against the current identity. */
    fun selfTest(): TlsSelfTest.Result = TlsSelfTest.run(loadOrCreate().tls, AndroidTlsExporter)


    private fun load(): AdbIdentity? {
        if (!metaFile.exists()) return null
        val meta = Properties().apply { metaFile.inputStream().use { load(it) } }
        val storage = AdbKeyStorage.valueOf(meta.getProperty("storage") ?: return null)
        val detail = meta.getProperty("selfTest") ?: ""
        val tls = when (storage) {
            AdbKeyStorage.ANDROID_KEYSTORE -> {
                val ks = keyStore()
                val key = ks.getKey(KEY_ALIAS, null) as? PrivateKey ?: return null
                val cert = ks.getCertificate(KEY_ALIAS) as? X509Certificate ?: return null
                TlsIdentity(key, cert)
            }
            AdbKeyStorage.ENCRYPTED_FILE -> {
                val blob = wrappedKeyFile.readBytes()
                val pkcs8 = unwrap(blob)
                val key = try {
                    KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
                } finally {
                    pkcs8.fill(0)
                }
                val cert = parseCert(certFile.readBytes())
                TlsIdentity(key, cert)
            }
        }
        val pub = tls.certificate.publicKey as RSAPublicKey
        trace.event(AdbStage.IDENTITY, "identity loaded ($storage)")
        return AdbIdentity(tls, AdbPublicKey.toAdbString(pub, keyComment), storage, detail)
    }

    private fun create(): AdbIdentity {
        trace.event(AdbStage.IDENTITY, "creating identity: trying AndroidKeyStore RSA-2048")
        val keystoreAttempt = try {
            val tls = createKeystoreKey()
            val result = TlsSelfTest.run(tls, AndroidTlsExporter)
            trace.event(AdbStage.IDENTITY, "Keystore TLS self-test: ${if (result.ok) "PASS" else "FAIL"} - ${result.detail}")
            if (result.ok) tls to result.detail else null.also { keyStore().deleteEntry(KEY_ALIAS) }
        } catch (e: Exception) {
            trace.event(AdbStage.IDENTITY, "Keystore key unusable (${e.javaClass.simpleName}: ${e.message})")
            runCatching { keyStore().deleteEntry(KEY_ALIAS) }
            null
        }

        val (tls, storage, detail) = if (keystoreAttempt != null) {
            Triple(keystoreAttempt.first, AdbKeyStorage.ANDROID_KEYSTORE, keystoreAttempt.second)
        } else {
            trace.event(AdbStage.IDENTITY, "falling back to an encrypted app-private RSA key")
            val tls = createSoftwareKey()
            val result = TlsSelfTest.run(tls, AndroidTlsExporter)
            trace.event(AdbStage.IDENTITY, "software-key TLS self-test: ${if (result.ok) "PASS" else "FAIL"} - ${result.detail}")
            Triple(tls, AdbKeyStorage.ENCRYPTED_FILE, result.detail)
        }

        val meta = Properties().apply {
            setProperty("storage", storage.name)
            setProperty("selfTest", detail)
            setProperty("created", System.currentTimeMillis().toString())
        }
        val tmp = File(dir, "identity.properties.tmp")
        tmp.outputStream().use { meta.store(it, "Tapir ADB identity (no secrets in this file)") }
        if (!tmp.renameTo(metaFile)) throw AdbException.IdentityUnavailable("could not persist identity metadata")

        val pub = tls.certificate.publicKey as RSAPublicKey
        trace.event(AdbStage.IDENTITY, "identity created ($storage)")
        return AdbIdentity(tls, AdbPublicKey.toAdbString(pub, keyComment), storage, detail)
    }

    private fun createKeystoreKey(): TlsIdentity {
        val now = System.currentTimeMillis()
        val spec = KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
            // TLS 1.3 needs RSA-PSS. Conscrypt pads PSS itself and asks Keystore for a raw RSA
            // operation ("RSA/ECB/NoPadding" with the private key), which Keystore maps to
            // SIGN with padding NONE and digest NONE - so those must be authorized.
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
            .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PSS, KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(false)
            .setCertificateSubject(X500Principal("CN=Adb, O=Android, C=US"))
            .setCertificateSerialNumber(BigInteger.ONE)
            .setCertificateNotBefore(Date(now - ONE_DAY))
            .setCertificateNotAfter(Date(now + TEN_YEARS))
            .setUserAuthenticationRequired(false)
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, ANDROID_KEYSTORE).apply {
            initialize(spec)
            generateKeyPair()
        }
        val ks = keyStore()
        val key = ks.getKey(KEY_ALIAS, null) as PrivateKey
        val cert = ks.getCertificate(KEY_ALIAS) as X509Certificate
        return TlsIdentity(key, cert)
    }

    private fun createSoftwareKey(): TlsIdentity {
        val kp = KeyPairGenerator.getInstance("RSA").apply {
            initialize(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
        }.generateKeyPair()
        val now = System.currentTimeMillis()
        val der = SelfSignedCertificate.build(kp.public, kp.private, Date(now - ONE_DAY), Date(now + TEN_YEARS))
        val pkcs8 = kp.private.encoded
        try {
            writeAtomically(wrappedKeyFile, wrap(pkcs8))
        } finally {
            pkcs8.fill(0)
        }
        writeAtomically(certFile, der)
        return TlsIdentity(kp.private, parseCert(der))
    }

    private fun wrappingKey(): SecretKey {
        val ks = keyStore()
        (ks.getKey(WRAP_ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(WRAP_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(spec)
            generateKey()
        }
    }

    /** Format: version byte 1 | 12-byte IV | AES-256-GCM(ciphertext || tag), AAD = "tapir-adb-key-v1". */
    private fun wrap(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, wrappingKey())
        c.updateAAD(AAD)
        val ct = c.doFinal(plain)
        val iv = c.iv
        require(iv.size == 12)
        return byteArrayOf(1) + iv + ct
    }

    private fun unwrap(blob: ByteArray): ByteArray {
        require(blob.size > 13 && blob[0].toInt() == 1) { "unknown key blob format" }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, wrappingKey(), GCMParameterSpec(128, blob.copyOfRange(1, 13)))
        c.updateAAD(AAD)
        return c.doFinal(blob, 13, blob.size - 13)
    }

    private fun writeAtomically(f: File, data: ByteArray) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.outputStream().use { it.write(data); it.fd.sync() }
        if (!tmp.renameTo(f)) throw AdbException.IdentityUnavailable("could not write ${f.name}")
    }

    private fun parseCert(der: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    companion object {
        private val processLock = Any()

        @Volatile
        private var processCached: AdbIdentity? = null

        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "tapir.adb.identity.rsa"
        private const val WRAP_ALIAS = "tapir.adb.identity.wrap"
        private val AAD = "tapir-adb-key-v1".toByteArray(Charsets.US_ASCII)
        private const val ONE_DAY = 24L * 3600 * 1000
        private const val TEN_YEARS = 10L * 365 * ONE_DAY
    }
}
