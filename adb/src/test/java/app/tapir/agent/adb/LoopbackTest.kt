package app.tapir.agent.adb

import app.tapir.agent.adb.crypto.AdbPublicKey
import app.tapir.agent.adb.pairing.PairingClient
import app.tapir.agent.adb.protocol.AdbConnection
import app.tapir.agent.adb.protocol.AdbConnector
import app.tapir.agent.adb.protocol.AdbMessage
import app.tapir.agent.adb.protocol.AdbStream
import app.tapir.agent.adb.protocol.HandshakeResult
import app.tapir.agent.adb.protocol.TransportStreams
import app.tapir.agent.adb.testing.FakeAdbd
import app.tapir.agent.adb.testing.FakePairingServer
import app.tapir.agent.adb.testing.JvmTlsExporter
import app.tapir.agent.adb.testing.RecordingTrace
import app.tapir.agent.adb.testing.TestKeys
import app.tapir.agent.adb.tls.TlsSelfTest
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.Collections
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** End-to-end over real TCP + TLS 1.3 on 127.0.0.1 against in-process fake peers. */
class LoopbackTest {
    private val client = TestKeys.shared
    private val clientKeyB64 = Base64.getEncoder().encodeToString(client.certificate.publicKey.encoded)
    private val adbKeyString = AdbPublicKey.toAdbString(client.certificate.publicKey as RSAPublicKey, "tapir@test")

    @Test
    fun pairingSucceedsWithRightCode() {
        FakePairingServer(TestKeys.rsaIdentity(), "482915").use { server ->
            val trace = RecordingTrace()
            val guid = PairingClient.pair("127.0.0.1", server.port, PairingClient.normalizeCode("482 915"), client, adbKeyString, JvmTlsExporter, trace)
            assertEquals("adb-FAKE0001-abc123", guid)
            Thread.sleep(100)
            assertEquals(listOf(adbKeyString), server.pairedKeys)
            assertEquals(
                listOf(
                    AdbStage.PAIRING_TCP_CONNECTED, AdbStage.PAIRING_TLS_UP, AdbStage.PAIRING_SPAKE2_SENT,
                    AdbStage.PAIRING_SPAKE2_EXCHANGED, AdbStage.PAIRING_PEER_INFO_SENT,
                    AdbStage.PAIRING_PEER_INFO_EXCHANGED, AdbStage.PAIRED,
                ),
                trace.stages(),
            )
            assertTrue(trace.events.none { "482915" in it.second }, "pairing code must never be traced")
        }
    }

    @Test
    fun pairingWithWrongCodeIsReportedAsWrongCode() {
        FakePairingServer(TestKeys.rsaIdentity(), "482915").use { server ->
            assertFailsWith<AdbException.WrongPairingCode> {
                PairingClient.pair("127.0.0.1", server.port, "482916".toByteArray(), client, adbKeyString, JvmTlsExporter, RecordingTrace())
            }
            Thread.sleep(100)
            assertTrue(server.pairedKeys.isEmpty())
        }
    }

    @Test
    fun pairingPortClosedIsServiceNotFound() {
        val port = java.net.ServerSocket(0).use { it.localPort }
        assertFailsWith<AdbException.PairingServiceNotFound> {
            PairingClient.pair("127.0.0.1", port, "1".toByteArray(), client, adbKeyString, JvmTlsExporter, RecordingTrace())
        }
    }

    @Test
    fun connectAndRunCommands() = runBlocking<Unit> {
        FakeAdbd(TestKeys.rsaIdentity(), setOf(clientKeyB64), maxData = 4096).use { adbd ->
            val trace = RecordingTrace()
            val conn = AdbConnector.connect("127.0.0.1", adbd.port, client, trace)
            conn.use {
                assertEquals("host::features=shell_v2,cmd", adbd.clientBanner)
                assertEquals("Fake", conn.deviceProperties["ro.product.model"])
                assertTrue("shell_v2" in conn.features)
                assertEquals(4096, conn.maxPayload)

                val id = conn.exec("id")
                assertEquals(0, id.exitCode)
                assertTrue(id.stdoutText.startsWith("uid=2000(shell)"))

                val fail = conn.exec("fail")
                assertEquals(1, fail.exitCode)
                assertEquals("boom\n", fail.stderrText)

                // 100 kB in 4 kB WRTEs: needs our OKAYs; exit code 3 arrives after the data.
                val big = conn.exec("big 100000")
                assertEquals(3, big.exitCode)
                assertEquals(100000, big.stdout.size)
                assertContentEquals(ByteArray(100000) { (it % 251).toByte() }, big.stdout)

                // 20 kB of stdin is split to maxdata and paced by adbd's OKAYs.
                val input = ByteArray(20_000) { (it * 31).toByte() }
                val echo = conn.exec("echo-stdin", stdin = input)
                assertContentEquals(input, echo.stdout)

                assertFailsWith<AdbException.ServiceRefused> { conn.exec("no-such-command") }

                // Long-lived process: stays open until we close it.
                val p = conn.openShell("sleep")
                assertTrue(!p.isFinished)
                p.close()
            }
            val stages = trace.stages()
            assertEquals(
                listOf(AdbStage.CONNECT_TCP_CONNECTED, AdbStage.CNXN_SENT, AdbStage.STLS_RECEIVED, AdbStage.STLS_SENT, AdbStage.CONNECT_TLS_UP, AdbStage.CNXN_RECEIVED),
                stages.take(6),
            )
            assertTrue(AdbStage.STREAM_OPENED in stages && AdbStage.STREAM_EXIT in stages && AdbStage.STREAM_OUTPUT in stages)
            Thread.sleep(100)
            assertEquals(emptyList(), adbd.errors.filterNot { it.startsWith("conn:") })
        }
    }

    @Test
    fun unknownKeyIsNotPaired() {
        FakeAdbd(TestKeys.rsaIdentity(), allowedKeys = setOf("someone-else")).use { adbd ->
            assertFailsWith<AdbException.NotPaired> {
                AdbConnector.connect("127.0.0.1", adbd.port, client, RecordingTrace())
            }
        }
    }

    @Test
    fun closedPortIsConnectServiceNotFound() {
        val port = java.net.ServerSocket(0).use { it.localPort }
        assertFailsWith<AdbException.ConnectServiceNotFound> { AdbConnector.connect("127.0.0.1", port, client, RecordingTrace()) }
    }

    @Test
    fun droppedConnectionFailsPendingOperations() = runBlocking<Unit> {
        FakeAdbd(TestKeys.rsaIdentity(), null).use { adbd ->
            val conn = AdbConnector.connect("127.0.0.1", adbd.port, client, RecordingTrace())
            val p = conn.openShell("sleep")
            adbd.dropConnections()
            withTimeout(5_000) {
                assertFailsWith<AdbException.ConnectionLost> { p.awaitExit() }
                assertFailsWith<AdbException.ConnectionLost> { conn.exec("id") }
            }
        }
    }

    @Test
    fun tlsSelfTestPassesWithSoftwareKeyOnJvm() {
        val r = TlsSelfTest.run(TestKeys.rsaIdentity(), JvmTlsExporter)
        assertTrue(r.ok, r.detail)
    }

    /** close() of a stream and of the connection must not touch the network on the caller's thread. */
    @Test
    fun closeWritesOnlyFromBackgroundThread() {
        val writers = Collections.synchronizedSet(HashSet<String>())
        val closers = Collections.synchronizedSet(HashSet<String>())
        val toClient = PipedOutputStream()
        val clientIn = PipedInputStream(toClient, 1 shl 20)
        val out = object : OutputStream() {
            override fun write(b: Int) { writers.add(Thread.currentThread().name) }
            override fun write(b: ByteArray, off: Int, len: Int) { writers.add(Thread.currentThread().name) }
        }
        val closeable = java.io.Closeable { closers.add(Thread.currentThread().name); toClient.close() }
        val conn = AdbConnection(
            HandshakeResult(TransportStreams(clientIn, out, closeable), FakeAdbd.BANNER, AdbMessage.A_VERSION, 4096),
            RecordingTrace(),
        )
        var opened: AdbStream? = null
        val opener = Thread { opened = conn.openBlocking("shell,v2,raw:sleep", 5_000) }
        opener.start()
        Thread.sleep(200)
        AdbMessage.write(toClient, AdbMessage(AdbMessage.A_OKAY, 77, 1), false)
        opener.join(5_000)
        writers.clear()

        val caller = Thread.currentThread().name
        opened!!.close()
        conn.close()
        Thread.sleep(300)
        assertTrue(caller !in writers, "stream/connection close wrote on the caller thread: $writers")
        assertTrue("tapir-adb-close" in writers, "the CLSE was not sent: $writers")
        assertEquals(setOf("tapir-adb-close"), closers)
    }
}
