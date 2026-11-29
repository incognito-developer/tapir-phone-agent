package app.tapir.agent.adb.pairing

import app.tapir.agent.adb.AdbException
import app.tapir.agent.adb.AdbStage
import app.tapir.agent.adb.AdbTrace
import app.tapir.agent.adb.crypto.PairingCipher
import app.tapir.agent.adb.crypto.Spake2
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.security.GeneralSecurityException

/**
 * A TLS 1.3 connection as the pairing protocol needs it: byte streams plus the RFC 8446 exporter.
 * The Android implementation wraps an `SSLSocket` and `android.net.ssl.SSLSockets`; JVM tests use
 * `ExtendedSSLSession.exportKeyingMaterialData`.
 */
internal interface PairingChannel {
    val input: InputStream
    val output: OutputStream

    /** TLS exporter with no context (TLS 1.3 treats that the same as an empty context). */
    fun exportKeyingMaterial(label: String, length: Int): ByteArray
}

/** The 8192-byte PeerInfo struct (pairing_connection.h): 1 type byte + 8191 data bytes. */
internal class PeerInfo(val type: Int, val data: ByteArray) {
    init {
        require(data.size <= DATA_SIZE)
    }

    fun toBytes(): ByteArray {
        val out = ByteArray(SIZE)
        out[0] = type.toByte()
        System.arraycopy(data, 0, out, 1, data.size)
        return out
    }

    /** Data up to the first NUL, decoded as UTF-8 (how adbd and the framework read it). */
    fun dataAsString(): String {
        val end = data.indexOf(0).let { if (it < 0) data.size else it }
        return String(data, 0, end, Charsets.UTF_8)
    }

    companion object {
        const val SIZE = 8192
        const val DATA_SIZE = SIZE - 1
        const val TYPE_RSA_PUB_KEY = 0
        const val TYPE_DEVICE_GUID = 1

        fun fromBytes(b: ByteArray): PeerInfo {
            require(b.size == SIZE)
            return PeerInfo(b[0].toInt() and 0xff, b.copyOfRange(1, SIZE))
        }

        /** Our PeerInfo: the ADB public key string, NUL-terminated (the rest of the struct is zero). */
        fun forPublicKey(adbKeyString: String): PeerInfo {
            val bytes = adbKeyString.toByteArray(Charsets.UTF_8)
            require(bytes.size <= DATA_SIZE - 1) { "public key string too long" }
            return PeerInfo(TYPE_RSA_PUB_KEY, bytes)
        }
    }
}

/**
 * The ADB pairing exchange (pairing_connection.cpp), run over an established TLS 1.3 channel.
 *
 * Packets: 6-byte header {u8 version = 1, u8 type, u32 payload length big-endian} + payload.
 *  1. password = pairing code bytes || TLS exporter("adb-label\0", 64 bytes)
 *  2. both sides send SPAKE2_MSG (type 0, 32-byte SPAKE2 message), then read the peer's
 *  3. both sides send PEER_INFO (type 1, AES-128-GCM(PeerInfo) = 8192 + 16 bytes), then read
 * The client is SPAKE2 "Alice" with name "adb pair client\0"; the server is "Bob", "adb pair server\0".
 */
internal object PairingProtocol {
    const val VERSION = 1
    const val TYPE_SPAKE2_MSG = 0
    const val TYPE_PEER_INFO = 1
    const val HEADER_SIZE = 6
    const val MAX_PAYLOAD = PeerInfo.SIZE * 2

    /** sizeof("adb-label"): BoringSSL is passed the terminating NUL as part of the label. */
    const val EXPORTER_LABEL = "adb-label\u0000"
    const val EXPORTED_KEY_SIZE = 64

    /** sizeof("adb pair client") etc.: the NUL terminators are part of the SPAKE2 names. */
    val CLIENT_NAME: ByteArray = "adb pair client\u0000".toByteArray(Charsets.US_ASCII)
    val SERVER_NAME: ByteArray = "adb pair server\u0000".toByteArray(Charsets.US_ASCII)

    enum class Role { CLIENT, SERVER }

    fun writePacket(out: OutputStream, type: Int, payload: ByteArray) {
        val header = ByteArray(HEADER_SIZE)
        header[0] = VERSION.toByte()
        header[1] = type.toByte()
        val n = payload.size
        header[2] = (n ushr 24).toByte()
        header[3] = (n ushr 16).toByte()
        header[4] = (n ushr 8).toByte()
        header[5] = n.toByte()
        out.write(header + payload)
        out.flush()
    }

    /** Reads one packet, enforcing the same header checks as AOSP's ReadHeader. Returns (type, payload). */
    fun readPacket(input: InputStream, expectedType: Int): ByteArray {
        val header = readFully(input, HEADER_SIZE)
        val version = header[0].toInt() and 0xff
        if (version != VERSION) throw AdbException.ProtocolError("pairing header version $version unsupported")
        val type = header[1].toInt() and 0xff
        if (type != TYPE_SPAKE2_MSG && type != TYPE_PEER_INFO) {
            throw AdbException.ProtocolError("unknown pairing packet type $type")
        }
        val len = ((header[2].toInt() and 0xff) shl 24) or ((header[3].toInt() and 0xff) shl 16) or
            ((header[4].toInt() and 0xff) shl 8) or (header[5].toInt() and 0xff)
        if (len <= 0 || len > MAX_PAYLOAD) throw AdbException.ProtocolError("pairing payload size $len out of range")
        if (type != expectedType) throw AdbException.ProtocolError("expected pairing packet type $expectedType, got $type")
        return readFully(input, len)
    }

    fun readFully(input: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(b, off, n - off)
            if (r < 0) throw EOFException("peer closed the connection after $off of $n bytes")
            off += r
        }
        return b
    }

    /**
     * Runs the exchange and returns the peer's PeerInfo. [code] is the pairing code as typed
     * (ASCII digits); it is never logged.
     */
    fun exchange(
        channel: PairingChannel,
        role: Role,
        code: ByteArray,
        ourInfo: PeerInfo,
        trace: AdbTrace = AdbTrace.NONE,
    ): PeerInfo {
        val exported = channel.exportKeyingMaterial(EXPORTER_LABEL, EXPORTED_KEY_SIZE)
        if (exported.size != EXPORTED_KEY_SIZE) throw AdbException.ProtocolError("TLS exporter returned ${exported.size} bytes")
        val password = code + exported
        exported.fill(0)

        val spake = if (role == Role.CLIENT) {
            Spake2(Spake2.Role.ALICE, CLIENT_NAME, SERVER_NAME)
        } else {
            Spake2(Spake2.Role.BOB, SERVER_NAME, CLIENT_NAME)
        }
        val ourMsg = try {
            spake.generateMessage(password)
        } finally {
            password.fill(0)
        }
        try {
            writePacket(channel.output, TYPE_SPAKE2_MSG, ourMsg)
            trace.event(AdbStage.PAIRING_SPAKE2_SENT, "SPAKE2 message sent (${ourMsg.size} bytes)")
            val theirMsg = readPacket(channel.input, TYPE_SPAKE2_MSG)
            if (theirMsg.size != 32) throw AdbException.ProtocolError("peer SPAKE2 message is ${theirMsg.size} bytes")
            val key = try {
                spake.processMessage(theirMsg)
            } catch (e: IllegalArgumentException) {
                throw AdbException.ProtocolError("peer SPAKE2 message rejected: ${e.message}", e)
            }
            trace.event(AdbStage.PAIRING_SPAKE2_EXCHANGED, "SPAKE2 messages exchanged, key derived")
            val cipher = PairingCipher(key)
            key.fill(0)

            val encrypted = cipher.encrypt(ourInfo.toBytes())
            writePacket(channel.output, TYPE_PEER_INFO, encrypted)
            trace.event(AdbStage.PAIRING_PEER_INFO_SENT, "encrypted PeerInfo sent (${encrypted.size} bytes)")

            val theirEncrypted = try {
                readPacket(channel.input, TYPE_PEER_INFO)
            } catch (e: EOFException) {
                // The server closes without answering when it cannot decrypt our PeerInfo.
                throw AdbException.WrongPairingCode("peer closed the connection during PeerInfo exchange (wrong code?)", e)
            }
            val plain = try {
                cipher.decrypt(theirEncrypted)
            } catch (e: GeneralSecurityException) {
                throw AdbException.WrongPairingCode("peer's PeerInfo failed authentication: wrong pairing code", e)
            }
            if (plain.size != PeerInfo.SIZE) throw AdbException.ProtocolError("decrypted PeerInfo is ${plain.size} bytes")
            val info = PeerInfo.fromBytes(plain)
            trace.event(AdbStage.PAIRING_PEER_INFO_EXCHANGED, "PeerInfo exchanged (peer type ${info.type})")
            return info
        } catch (e: AdbException) {
            throw e
        } catch (e: SocketTimeoutException) {
            throw AdbException.Timeout("pairing peer did not answer in time", e)
        } catch (e: EOFException) {
            throw AdbException.ConnectionLost("pairing peer closed the connection: ${e.message}", e)
        } catch (e: IOException) {
            throw AdbException.ConnectionLost("pairing I/O failed: ${e.message}", e)
        }
    }
}
