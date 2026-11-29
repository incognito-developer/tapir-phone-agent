package app.tapir.agent.adb.protocol

import app.tapir.agent.adb.AdbException
import app.tapir.agent.adb.crypto.Hex
import app.tapir.agent.adb.pairing.PairingProtocol
import app.tapir.agent.adb.pairing.PeerInfo
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AdbMessageTest {
    private fun le(s: String): Int {
        val b = s.toByteArray(Charsets.US_ASCII)
        return (b[0].toInt() and 0xff) or ((b[1].toInt() and 0xff) shl 8) or ((b[2].toInt() and 0xff) shl 16) or ((b[3].toInt() and 0xff) shl 24)
    }

    @Test
    fun commandConstantsAreAsciiLittleEndian() {
        assertEquals(le("CNXN"), AdbMessage.A_CNXN)
        assertEquals(le("STLS"), AdbMessage.A_STLS)
        assertEquals(le("OPEN"), AdbMessage.A_OPEN)
        assertEquals(le("OKAY"), AdbMessage.A_OKAY)
        assertEquals(le("WRTE"), AdbMessage.A_WRTE)
        assertEquals(le("CLSE"), AdbMessage.A_CLSE)
        assertEquals(le("AUTH"), AdbMessage.A_AUTH)
    }

    @Test
    fun encodesCnxnHeaderByteForByte() {
        val m = AdbMessage(AdbMessage.A_CNXN, 0x01000001, 0x00100000, "host::".toByteArray())
        // command "CNXN", arg0 01000001 LE, arg1 0x100000 LE, len 6, sum('host::') = 562 = 0x232, magic = ~CNXN
        val expected = "434e584e" + "01000001" + "00001000" + "06000000" + "32020000" + "bcb1a7b1" + Hex.encode("host::".toByteArray())
        assertEquals(expected, Hex.encode(AdbMessage.encode(m, withChecksum = true)))
        val noSum = AdbMessage.encode(m, withChecksum = false)
        assertEquals("00000000", Hex.encode(noSum.copyOfRange(16, 20)))
    }

    @Test
    fun roundTripAndValidation() {
        val m = AdbMessage(AdbMessage.A_WRTE, 5, 7, ByteArray(300) { it.toByte() })
        val bytes = AdbMessage.encode(m, true)
        val back = AdbMessage.read(ByteArrayInputStream(bytes), 4096, verifyChecksum = true)
        assertEquals(m.command, back.command); assertEquals(5, back.arg0); assertEquals(7, back.arg1)
        assertContentEquals(m.payload, back.payload)

        val badMagic = bytes.copyOf().also { it[20] = (it[20] + 1).toByte() }
        assertFailsWith<AdbException.ProtocolError> { AdbMessage.read(ByteArrayInputStream(badMagic), 4096) }
        assertFailsWith<AdbException.ProtocolError> { AdbMessage.read(ByteArrayInputStream(bytes), 100) }
        val badSum = bytes.copyOf().also { it[30] = (it[30] + 1).toByte() }
        assertFailsWith<AdbException.ProtocolError> { AdbMessage.read(ByteArrayInputStream(badSum), 4096, verifyChecksum = true) }
    }

    @Test
    fun readDoesNotConsumeBeyondMessage() {
        // Before STLS the next bytes on the socket are TLS; the reader must not buffer them away.
        val stls = AdbMessage.encode(AdbMessage(AdbMessage.A_STLS, AdbMessage.A_STLS_VERSION, 0), true)
        val input = ByteArrayInputStream(stls + byteArrayOf(0x16, 0x03, 0x01))
        AdbMessage.read(input, 4096)
        assertEquals(3, input.available())
    }

    @Test
    fun shellV2PacketAndParserAcrossChunkBoundaries() {
        assertEquals("0103000000616263", Hex.encode(ShellV2.packet(ShellV2.ID_STDOUT, "abc".toByteArray())))
        assertEquals("0400000000", Hex.encode(ShellV2.packet(ShellV2.ID_CLOSE_STDIN, ByteArray(0))))
        val stream = ShellV2.packet(1, "hello".toByteArray()) + ShellV2.packet(2, "err".toByteArray()) +
            ShellV2.packet(3, byteArrayOf(42))
        for (split in 1..stream.size) {
            val got = ArrayList<Pair<Int, String>>()
            val p = ShellV2.Parser()
            var off = 0
            while (off < stream.size) {
                val n = minOf(split, stream.size - off)
                p.feed(stream.copyOfRange(off, off + n)) { id, d -> got.add(id to if (id == 3) d[0].toString() else String(d)) }
                off += n
            }
            assertEquals(listOf(1 to "hello", 2 to "err", 3 to "42"), got, "split=$split")
        }
    }

    @Test
    fun pairingPacketFraming() {
        val out = ByteArrayOutputStream()
        PairingProtocol.writePacket(out, PairingProtocol.TYPE_PEER_INFO, ByteArray(8208))
        // version 1, type 1, length 8208 = 0x2010 big-endian
        assertEquals("010100002010", Hex.encode(out.toByteArray().copyOfRange(0, 6)))
        val back = PairingProtocol.readPacket(ByteArrayInputStream(out.toByteArray()), PairingProtocol.TYPE_PEER_INFO)
        assertEquals(8208, back.size)
        assertFailsWith<AdbException.ProtocolError> {
            PairingProtocol.readPacket(ByteArrayInputStream(out.toByteArray()), PairingProtocol.TYPE_SPAKE2_MSG)
        }
        val v2 = out.toByteArray().also { it[0] = 2 }
        assertFailsWith<AdbException.ProtocolError> { PairingProtocol.readPacket(ByteArrayInputStream(v2), 1) }
        val huge = byteArrayOf(1, 0, 0, 0, 0x40, 1)
        assertFailsWith<AdbException.ProtocolError> { PairingProtocol.readPacket(ByteArrayInputStream(huge), 0) }
    }

    @Test
    fun peerInfoLayout() {
        val info = PeerInfo.forPublicKey("QUJD user@host")
        val b = info.toBytes()
        assertEquals(8192, b.size)
        assertEquals(0, b[0].toInt())
        assertEquals("QUJD user@host", String(b, 1, 14))
        assertEquals(0, b[15].toInt())
        assertEquals("QUJD user@host", PeerInfo.fromBytes(b).dataAsString())
    }

    @Test
    fun serviceDescriptionHidesArguments() {
        assertEquals("shell,v2,raw:id", AdbConnection.describeService("shell,v2,raw:id"))
        assertEquals("shell,v2,raw:echo …", AdbConnection.describeService("shell,v2,raw:echo secret"))
    }
}
