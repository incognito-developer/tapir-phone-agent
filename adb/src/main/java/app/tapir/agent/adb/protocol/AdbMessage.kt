package app.tapir.agent.adb.protocol

import app.tapir.agent.adb.AdbException
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/**
 * One ADB transport message (docs/dev/protocol.md): a 24-byte header of six little-endian u32
 * {command, arg0, arg1, data_length, data_crc32, magic = command ^ 0xffffffff} and a payload.
 *
 * "data_crc32" is in fact the byte sum of the payload (adb.cpp calculate_apacket_checksum). Since
 * protocol version 0x01000001 senders put 0 there and receivers ignore it.
 */
internal class AdbMessage(
    val command: Int,
    val arg0: Int,
    val arg1: Int,
    val payload: ByteArray = EMPTY,
) {
    override fun toString(): String =
        "${commandName(command)}(0x${Integer.toHexString(arg0)}, 0x${Integer.toHexString(arg1)}, ${payload.size} bytes)"

    companion object {
        val EMPTY = ByteArray(0)
        const val HEADER_SIZE = 24

        const val A_SYNC = 0x434e5953
        const val A_CNXN = 0x4e584e43
        const val A_OPEN = 0x4e45504f
        const val A_OKAY = 0x59414b4f
        const val A_CLSE = 0x45534c43
        const val A_WRTE = 0x45545257
        const val A_AUTH = 0x48545541
        const val A_STLS = 0x534c5453

        const val A_VERSION_MIN = 0x01000000
        const val A_VERSION_SKIP_CHECKSUM = 0x01000001
        const val A_VERSION = 0x01000001
        const val A_STLS_VERSION = 0x01000000

        /** MAX_PAYLOAD in adb.h. */
        const val MAX_PAYLOAD = 1024 * 1024
        /** Messages before the device CNXN must fit in the protocol-v1 limit: the peer's limit is not known yet. */
        const val MAX_PAYLOAD_V1 = 4 * 1024

        fun commandName(c: Int): String = when (c) {
            A_SYNC -> "SYNC"; A_CNXN -> "CNXN"; A_OPEN -> "OPEN"; A_OKAY -> "OKAY"
            A_CLSE -> "CLSE"; A_WRTE -> "WRTE"; A_AUTH -> "AUTH"; A_STLS -> "STLS"
            else -> "0x" + Integer.toHexString(c)
        }

        fun checksum(payload: ByteArray): Int {
            var sum = 0
            for (b in payload) sum += b.toInt() and 0xff
            return sum
        }

        /** Encodes header + payload. [withChecksum] is true while the negotiated version is < 0x01000001. */
        fun encode(m: AdbMessage, withChecksum: Boolean): ByteArray {
            val out = ByteArray(HEADER_SIZE + m.payload.size)
            putLe32(out, 0, m.command)
            putLe32(out, 4, m.arg0)
            putLe32(out, 8, m.arg1)
            putLe32(out, 12, m.payload.size)
            putLe32(out, 16, if (withChecksum) checksum(m.payload) else 0)
            putLe32(out, 20, m.command.inv())
            System.arraycopy(m.payload, 0, out, HEADER_SIZE, m.payload.size)
            return out
        }

        fun write(out: OutputStream, m: AdbMessage, withChecksum: Boolean) {
            out.write(encode(m, withChecksum))
            out.flush()
        }

        /**
         * Reads one message without buffering beyond it (important before the TLS upgrade, where
         * the plain socket's next bytes belong to the TLS handshake).
         */
        fun read(input: InputStream, maxPayload: Int, verifyChecksum: Boolean = false): AdbMessage {
            val h = readFully(input, HEADER_SIZE)
            val command = getLe32(h, 0)
            val magic = getLe32(h, 20)
            if (magic != command.inv()) {
                throw AdbException.ProtocolError("bad message magic for command 0x${Integer.toHexString(command)}")
            }
            val len = getLe32(h, 12)
            if (len < 0 || len > maxPayload) {
                throw AdbException.ProtocolError("${commandName(command)} payload of $len bytes exceeds $maxPayload")
            }
            val payload = if (len == 0) EMPTY else readFully(input, len)
            if (verifyChecksum && checksum(payload) != getLe32(h, 16)) {
                throw AdbException.ProtocolError("${commandName(command)} checksum mismatch")
            }
            return AdbMessage(command, getLe32(h, 4), getLe32(h, 8), payload)
        }

        private fun readFully(input: InputStream, n: Int): ByteArray {
            val b = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = input.read(b, off, n - off)
                if (r < 0) throw EOFException("connection closed after $off of $n bytes")
                off += r
            }
            return b
        }

        fun putLe32(b: ByteArray, off: Int, v: Int) {
            b[off] = v.toByte()
            b[off + 1] = (v ushr 8).toByte()
            b[off + 2] = (v ushr 16).toByte()
            b[off + 3] = (v ushr 24).toByte()
        }

        fun getLe32(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8) or
                ((b[off + 2].toInt() and 0xff) shl 16) or ((b[off + 3].toInt() and 0xff) shl 24)
    }
}
