package app.tapir.agent.adb.testing

import app.tapir.agent.adb.protocol.AdbMessage
import app.tapir.agent.adb.protocol.AdbMessage.Companion.A_CLSE
import app.tapir.agent.adb.protocol.AdbMessage.Companion.A_CNXN
import app.tapir.agent.adb.protocol.AdbMessage.Companion.A_OKAY
import app.tapir.agent.adb.protocol.AdbMessage.Companion.A_OPEN
import app.tapir.agent.adb.protocol.AdbMessage.Companion.A_STLS
import app.tapir.agent.adb.protocol.AdbMessage.Companion.A_WRTE
import app.tapir.agent.adb.protocol.ShellV2
import app.tapir.agent.adb.tls.AdbTls
import app.tapir.agent.adb.tls.TlsIdentity
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * An in-process stand-in for adbd's TLS transport, behaving like adbd (adb.cpp, daemon/auth.cpp,
 * daemon/services.cpp) as far as this client relies on it:
 *  - waits for CNXN, answers STLS, waits for STLS, TLS 1.3 server with required client cert,
 *    rejecting certificates whose key is not in [allowedKeys] (null = accept any, like auth off),
 *  - sends CNXN with a banner, then serves `shell[,args]:command` with shell protocol v2,
 *  - enforces ADB flow control: one WRTE in flight per direction, acknowledged by OKAY.
 * Commands: `id`, `echo-stdin`, `big <n>`, `fail`, `sleep` (never exits); others are refused.
 */
internal class FakeAdbd(
    private val identity: TlsIdentity,
    private val allowedKeys: Set<String>?, // base64 of DER SubjectPublicKeyInfo
    private val maxData: Int = 4096,
) : Closeable {
    private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort
    val errors: MutableList<String> = Collections.synchronizedList(ArrayList())
    val openedServices: MutableList<String> = Collections.synchronizedList(ArrayList())
    @Volatile var clientBanner: String? = null
    @Volatile var connections = 0
    private val sockets = Collections.synchronizedList(ArrayList<Socket>())

    private val acceptor = Thread({
        while (!server.isClosed) {
            val s = try { server.accept() } catch (_: Exception) { break }
            sockets.add(s)
            connections++
            Thread({ serve(s) }, "fake-adbd-conn").apply { isDaemon = true; start() }
        }
    }, "fake-adbd").apply { isDaemon = true; start() }

    private fun serve(plain: Socket) {
        try {
            plain.soTimeout = 20_000
            val cnxn = AdbMessage.read(plain.getInputStream(), AdbMessage.MAX_PAYLOAD_V1, verifyChecksum = true)
            if (cnxn.command != A_CNXN) { errors.add("first message ${cnxn}"); return }
            clientBanner = String(cnxn.payload, Charsets.UTF_8)
            AdbMessage.write(plain.getOutputStream(), AdbMessage(A_STLS, AdbMessage.A_STLS_VERSION, 0), true)
            val stls = AdbMessage.read(plain.getInputStream(), AdbMessage.MAX_PAYLOAD_V1)
            if (stls.command != A_STLS) { errors.add("expected STLS, got $stls"); return }

            val trust = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val key = java.util.Base64.getEncoder().encodeToString(chain!![0].publicKey.encoded)
                    if (allowedKeys != null && key !in allowedKeys) throw CertificateException("unknown key")
                }
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val ctx = SSLContext.getInstance("TLS").apply {
                init(arrayOf(AdbTls.FixedKeyManager(identity)), arrayOf(trust), null)
            }
            val tls = ctx.socketFactory.createSocket(plain, "127.0.0.1", port, true) as SSLSocket
            tls.useClientMode = false
            tls.needClientAuth = true
            tls.enabledProtocols = arrayOf("TLSv1.3")
            tls.startHandshake()
            // With TLS 1.3 the server only learns the verdict after the client's Finished; JSSE
            // throws on the first read/write if the certificate was refused, like BoringSSL does.
            val out = tls.outputStream
            send(out, AdbMessage(A_CNXN, AdbMessage.A_VERSION, maxData, BANNER.toByteArray()))
            loop(tls.inputStream, out)
        } catch (e: Exception) {
            if (!server.isClosed) errors.add("conn: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try { plain.close() } catch (_: Exception) {}
        }
    }

    private val writeLock = Any()
    private fun send(out: OutputStream, m: AdbMessage) = synchronized(writeLock) { AdbMessage.write(out, m, false) }

    private inner class DevStream(val id: Int, val peer: Int, val command: String, val out: OutputStream, val registry: MutableMap<Int, DevStream>) {
        val pending = ArrayDeque<ByteArray>()
        var waitingForAck = false
        var closeWhenDrained = false
        val stdin = java.io.ByteArrayOutputStream()
        val parser = ShellV2.Parser()

        fun queue(id: Int, data: ByteArray) {
            // Split into WRTE payloads <= maxData, deliberately cutting shell packets apart.
            val pkt = ShellV2.packet(id, data)
            var off = 0
            while (off < pkt.size) {
                val n = minOf(maxData, pkt.size - off)
                pending.addLast(pkt.copyOfRange(off, off + n)); off += n
            }
        }

        fun pump() {
            if (waitingForAck) return
            val next = pending.removeFirstOrNull()
            if (next != null) {
                waitingForAck = true
                send(out, AdbMessage(A_WRTE, id, peer, next))
            } else if (closeWhenDrained) {
                closeWhenDrained = false
                send(out, AdbMessage(A_CLSE, id, peer))
                registry.remove(peer)
            }
        }

        fun exit(code: Int) {
            queue(ShellV2.ID_EXIT, byteArrayOf(code.toByte()))
            closeWhenDrained = true
        }
    }

    private val nextId = AtomicInteger(100)

    private fun loop(input: InputStream, out: OutputStream) {
        val streams = HashMap<Int, DevStream>() // by client's id
        while (true) {
            val m = AdbMessage.read(input, AdbMessage.MAX_PAYLOAD)
            when (m.command) {
                A_OPEN -> {
                    if (m.arg1 != 0) errors.add("OPEN arg1 = ${m.arg1} without delayed_ack")
                    val service = String(m.payload, Charsets.UTF_8).trimEnd('\u0000')
                    openedServices.add(service)
                    if (!service.startsWith("shell") || !service.contains(':')) {
                        send(out, AdbMessage(A_CLSE, 0, m.arg0)); continue
                    }
                    val args = service.substring(5, service.indexOf(':')).split(',').filter { it.isNotEmpty() }
                    val cmd = service.substring(service.indexOf(':') + 1)
                    if ("v2" !in args) { errors.add("shell without v2: $service"); send(out, AdbMessage(A_CLSE, 0, m.arg0)); continue }
                    val known = cmd == "id" || cmd == "echo-stdin" || cmd.startsWith("big ") || cmd == "fail" || cmd == "sleep"
                    if (!known) { send(out, AdbMessage(A_CLSE, 0, m.arg0)); continue }
                    val s = DevStream(nextId.getAndIncrement(), m.arg0, cmd, out, streams)
                    streams[m.arg0] = s
                    send(out, AdbMessage(A_OKAY, s.id, m.arg0))
                    when {
                        cmd == "id" -> { s.queue(ShellV2.ID_STDOUT, "uid=2000(shell) gid=2000(shell) groups=2000(shell) context=u:r:shell:s0\n".toByteArray()); s.exit(0) }
                        cmd == "fail" -> { s.queue(ShellV2.ID_STDERR, "boom\n".toByteArray()); s.exit(1) }
                        cmd.startsWith("big ") -> {
                            val n = cmd.substring(4).trim().toInt()
                            var left = n; var i = 0
                            while (left > 0) {
                                val c = minOf(left, 10_000)
                                s.queue(ShellV2.ID_STDOUT, ByteArray(c) { ((i + it) % 251).toByte() })
                                i += c; left -= c
                            }
                            s.exit(3)
                        }
                    }
                    s.pump()
                }
                // Client messages carry (client id, our id): look streams up by arg0.
                A_OKAY -> {
                    val s = streams[m.arg0] ?: continue
                    s.waitingForAck = false
                    s.pump()
                }
                A_WRTE -> {
                    val s = streams[m.arg0]
                    if (s == null) { send(out, AdbMessage(A_CLSE, 0, m.arg0)); continue }
                    if (m.arg1 != s.id) errors.add("WRTE to wrong remote id ${m.arg1}")
                    if (m.payload.size > maxData) errors.add("WRTE of ${m.payload.size} > maxdata $maxData")
                    s.parser.feed(m.payload) { id, data ->
                        when (id) {
                            ShellV2.ID_STDIN -> s.stdin.write(data)
                            ShellV2.ID_CLOSE_STDIN -> if (s.command == "echo-stdin") {
                                s.queue(ShellV2.ID_STDOUT, s.stdin.toByteArray()); s.exit(0)
                            }
                        }
                    }
                    // Acknowledge after "processing", as adbd does.
                    send(out, AdbMessage(A_OKAY, s.id, m.arg0))
                    s.pump()
                }
                A_CLSE -> streams.remove(m.arg0)
                else -> errors.add("unexpected ${m}")
            }
        }
    }

    /** Drops every connection abruptly (to test "connection lost"). */
    fun dropConnections() {
        synchronized(sockets) { for (s in sockets) try { s.close() } catch (_: Exception) {} }
    }

    companion object {
        const val BANNER = "device::ro.product.name=fake;ro.product.model=Fake;ro.product.device=fake;features=shell_v2,cmd,stat_v2"
    }

    override fun close() {
        server.close()
        dropConnections()
        acceptor.join(2000)
    }
}
