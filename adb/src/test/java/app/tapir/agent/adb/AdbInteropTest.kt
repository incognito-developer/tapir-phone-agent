package app.tapir.agent.adb

import app.tapir.agent.adb.crypto.AdbPublicKey
import app.tapir.agent.adb.testing.FakeAdbd
import app.tapir.agent.adb.testing.FakePairingServer
import app.tapir.agent.adb.testing.TestKeys
import java.io.File
import java.math.BigInteger
import java.nio.file.Files
import java.security.KeyFactory
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Interoperability with the real AOSP host client (`adb` from platform-tools), run only with
 * `-Dtapir.interop=1` (and optionally `-Dtapir.adbPath=...`). It talks to nothing but loopback
 * servers inside this test and uses a private HOME and server port, so it never touches a device
 * or the user's adb keys.
 *
 *  - `adb pair` (AOSP pairing client: BoringSSL TLS 1.3 + SPAKE2 + AES-GCM) against our
 *    pairing protocol in the server role. This checks our SPAKE2 transcript, M/N handling, HKDF,
 *    nonces, PeerInfo layout and the TLS exporter usage against BoringSSL's implementation.
 *  - `adb connect` + `adb shell` against FakeAdbd, validating the fake adbd that the client
 *    loopback tests rely on (CNXN/STLS/TLS ordering, OPEN/OKAY/WRTE/CLSE, shell protocol v2).
 */
class AdbInteropTest {
    private lateinit var home: File
    private lateinit var adb: String
    private val serverPort = 20000 + (System.nanoTime() % 20000).toInt()

    @Before
    fun setUp() {
        assumeTrue("interop disabled (run with -Dtapir.interop=1)", System.getProperty("tapir.interop") == "1")
        adb = System.getProperty("tapir.adbPath").takeUnless { it.isNullOrEmpty() }
            ?: (System.getProperty("user.home") + "/Android/Sdk/platform-tools/adb")
        assumeTrue("no adb at $adb", File(adb).canExecute())
        home = Files.createTempDirectory(File("build/tmp").apply { mkdirs() }.toPath(), "interop").toFile().absoluteFile
        File(home, ".android").mkdirs()
    }

    @After
    fun tearDown() {
        if (::home.isInitialized) {
            runCatching { run("kill-server") }
            home.deleteRecursively()
        }
    }

    private fun run(vararg args: String, timeoutSec: Long = 30): Pair<Int, String> {
        val pb = ProcessBuilder(listOf(adb) + args).redirectErrorStream(true)
        pb.environment()["HOME"] = home.absolutePath
        pb.environment()["ANDROID_USER_HOME"] = File(home, ".android").absolutePath
        pb.environment()["ANDROID_ADB_SERVER_PORT"] = serverPort.toString()
        pb.environment()["ADB_MDNS_OPENSCREEN"] = "0"
        pb.environment()["TMPDIR"] = home.absolutePath
        val p = pb.start()
        val out = String(p.inputStream.readBytes(), Charsets.ISO_8859_1)
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            return -1 to out
        }
        println("adb ${args.joinToString(" ")} -> ${p.exitValue()}: $out")
        return p.exitValue() to out
    }

    private fun serverLog(): String =
        home.listFiles { f -> f.name.startsWith("adb.") && f.name.endsWith(".log") }?.joinToString("\n") { it.readText().takeLast(4000) } ?: ""

    private fun hostPublicKeyString(): String = File(home, ".android/adbkey.pub").readText().trim()

    @Test
    fun hostAdbPairsWithOurServerImplementation() {
        FakePairingServer(TestKeys.rsaIdentity(), "135790").use { server ->
            // adb 37 reports a failed pairing as "protocol fault (couldn't read status message)"
            // (the server side logs "Failed to decrypt"); older releases print "Failed: ...".
            val (wrongCode, wrong) = run("pair", "127.0.0.1:${server.port}", "135791")
            assertTrue(wrongCode != 0 && "Successfully" !in wrong, "$wrong\nserver failures: ${server.failures}\nadb server log:\n${serverLog()}")
            Thread.sleep(200)
            assertTrue(server.failures.any { "WrongPairingCode" in it }, server.failures.toString())

            val (code, out) = run("pair", "127.0.0.1:${server.port}", "135790")
            assertTrue("Successfully paired" in out && "adb-FAKE0001-abc123" in out, "exit $code: $out\nserver failures: ${server.failures}\nadb server log:\n${serverLog()}")
            Thread.sleep(200)
            assertEquals(1, server.pairedKeys.size, server.failures.toString())
            // The key string adb sent in its PeerInfo is exactly its adbkey.pub.
            assertEquals(hostPublicKeyString().substringBefore(' '), server.pairedKeys[0].substringBefore(' '))
        }
    }

    @Test
    fun hostAdbConnectsAndRunsShellOnFakeAdbd() {
        run("start-server")
        // adb creates its key on start; allow exactly that key, like a paired device would.
        val keyFile = File(home, ".android/adbkey.pub")
        repeat(50) { if (!keyFile.exists()) Thread.sleep(100) }
        val (n, e) = AdbPublicKey.decode(Base64.getDecoder().decode(hostPublicKeyString().substringBefore(' ')))
        val spki = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n, e)).encoded
        val allowed = setOf(Base64.getEncoder().encodeToString(spki))
        assertTrue(n > BigInteger.ONE)

        FakeAdbd(TestKeys.rsaIdentity(), allowed, maxData = 4096).use { adbd ->
            val serial = "127.0.0.1:${adbd.port}"
            val (_, c) = run("connect", serial)
            assertTrue("connected" in c, c)
            Thread.sleep(500)
            val (code, out) = run("-s", serial, "shell", "id")
            assertEquals(0, code, out)
            assertTrue(out.startsWith("uid=2000(shell)"), out)
            val (failCode, failOut) = run("-s", serial, "shell", "fail")
            assertEquals(1, failCode, failOut)
            val (bigCode, bigOut) = run("-s", serial, "shell", "big", "50000")
            assertEquals(3, bigCode)
            assertEquals(50000, bigOut.toByteArray(Charsets.ISO_8859_1).size)
            println("fake adbd saw host banner: ${adbd.clientBanner}; services: ${adbd.openedServices}")
            assertEquals(emptyList(), adbd.errors.filterNot { it.startsWith("conn:") })
        }
    }
}
