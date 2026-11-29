package app.tapir.agent.adb.protocol

import app.tapir.agent.adb.AdbException
import app.tapir.agent.adb.AdbStage
import app.tapir.agent.adb.AdbTrace
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/** Byte streams of an established (TLS) transport plus whatever must be closed with it. */
internal class TransportStreams(
    val input: InputStream,
    val output: OutputStream,
    val closeable: Closeable,
)

/** Result of the CNXN / STLS / TLS / CNXN handshake. */
internal class HandshakeResult(
    val streams: TransportStreams,
    val banner: String,
    val protocolVersion: Int,
    val maxPayload: Int,
)

internal object AdbHandshake {
    /** Features we announce. Deliberately without `delayed_ack`, so OPEN.arg1 = 0 and OKAY payloads are empty. */
    const val HOST_BANNER = "host::features=shell_v2,cmd"

    /**
     * Runs the wireless-debugging handshake as a host (adb.cpp / transport.cpp):
     *  1. -> CNXN(A_VERSION, MAX_PAYLOAD, "host::features=...")       (plain TCP)
     *  2. <- STLS(A_STLS_VERSION, 0)                                    (adbd's TLS transports always ask)
     *  3. -> STLS(A_STLS_VERSION, 0), then the TLS 1.3 handshake with our client certificate
     *  4. <- CNXN(version, maxdata, "device::props;features=...")       (first message over TLS)
     *
     * [upgradeToTls] performs step 3's TLS handshake on the same socket. If adbd does not know our
     * key it aborts TLS right after the handshake (TLS 1.3 client auth failures surface on the
     * first read), which is reported as [AdbException.NotPaired].
     */
    fun run(
        plainInput: InputStream,
        plainOutput: OutputStream,
        upgradeToTls: () -> TransportStreams,
        trace: AdbTrace,
    ): HandshakeResult {
        try {
            val banner = HOST_BANNER.toByteArray(Charsets.UTF_8)
            AdbMessage.write(plainOutput, AdbMessage(AdbMessage.A_CNXN, AdbMessage.A_VERSION, AdbMessage.MAX_PAYLOAD, banner), withChecksum = true)
            trace.event(AdbStage.CNXN_SENT, "CNXN sent (version 0x${Integer.toHexString(AdbMessage.A_VERSION)}, maxdata ${AdbMessage.MAX_PAYLOAD})")

            val first = AdbMessage.read(plainInput, AdbMessage.MAX_PAYLOAD_V1)
            when (first.command) {
                AdbMessage.A_STLS -> trace.event(AdbStage.STLS_RECEIVED, "STLS received (version 0x${Integer.toHexString(first.arg0)})")
                AdbMessage.A_AUTH -> throw AdbException.ProtocolError("device asked for AUTH instead of STLS; this port is not a Wireless debugging TLS port")
                AdbMessage.A_CNXN -> throw AdbException.ProtocolError("device accepted the connection without TLS; unexpected for wireless debugging")
                else -> throw AdbException.ProtocolError("expected STLS, got $first")
            }
            AdbMessage.write(plainOutput, AdbMessage(AdbMessage.A_STLS, AdbMessage.A_STLS_VERSION, 0), withChecksum = true)
            trace.event(AdbStage.STLS_SENT, "STLS sent; starting TLS handshake")
        } catch (e: AdbException) {
            throw e
        } catch (e: SocketTimeoutException) {
            throw AdbException.Timeout("adbd did not answer CNXN in time", e)
        } catch (e: IOException) {
            throw AdbException.ConnectionLost("connection to adbd failed before TLS: ${e.message}", e)
        }

        val tls = upgradeToTls()
        trace.event(AdbStage.CONNECT_TLS_UP, "TLS handshake finished; waiting for device CNXN")

        val cnxn = try {
            AdbMessage.read(tls.input, AdbMessage.MAX_PAYLOAD)
        } catch (e: SSLException) {
            closeQuietly(tls.closeable)
            throw AdbException.NotPaired("adbd rejected our certificate (${e.message}); pair this app first", e)
        } catch (e: EOFException) {
            closeQuietly(tls.closeable)
            throw AdbException.NotPaired("adbd closed the connection after TLS (key not paired?)", e)
        } catch (e: SocketTimeoutException) {
            closeQuietly(tls.closeable)
            throw AdbException.Timeout("adbd did not send CNXN after TLS", e)
        } catch (e: IOException) {
            closeQuietly(tls.closeable)
            throw if (e is AdbException) e else AdbException.NotPaired("connection failed right after TLS (${e.message}); key not paired?", e)
        }
        if (cnxn.command != AdbMessage.A_CNXN) {
            closeQuietly(tls.closeable)
            throw AdbException.ProtocolError("expected CNXN after TLS, got $cnxn")
        }
        try {
            return deviceConnected(tls, cnxn, trace)
        } catch (e: AdbException) {
            closeQuietly(tls.closeable)
            throw e
        }
    }

    /** Validates the device's CNXN and builds the result. */
    private fun deviceConnected(streams: TransportStreams, cnxn: AdbMessage, trace: AdbTrace): HandshakeResult {
        val version = minOf(cnxn.arg0, AdbMessage.A_VERSION)
        if (version < AdbMessage.A_VERSION_MIN) {
            throw AdbException.ProtocolError("device protocol version 0x${Integer.toHexString(cnxn.arg0)} unsupported")
        }
        val maxPayload = minOf(cnxn.arg1.toLong() and 0xffffffffL, AdbMessage.MAX_PAYLOAD.toLong()).toInt()
        if (maxPayload <= 0) {
            throw AdbException.ProtocolError("device maxdata ${cnxn.arg1} invalid")
        }
        val banner = String(cnxn.payload, Charsets.UTF_8).trimEnd('\u0000')
        trace.event(AdbStage.CNXN_RECEIVED, "CNXN received: version 0x${Integer.toHexString(cnxn.arg0)}, maxdata ${cnxn.arg1}, banner \"$banner\"")
        return HandshakeResult(streams, banner, version, maxPayload)
    }

    fun closeQuietly(c: Closeable) {
        try {
            c.close()
        } catch (_: IOException) {
        }
    }
}

/**
 * An authenticated ADB connection to adbd. Create it with `AdbClient.connect`. Thread-safe.
 * Closing it closes every stream (and with that, adbd sends SIGHUP to processes started through
 * shell streams; see [openShell]).
 */
class AdbConnection internal constructor(
    handshake: HandshakeResult,
    private val trace: AdbTrace,
) : Closeable {
    private val input = handshake.streams.input
    private val output = handshake.streams.output
    private val transportCloseable = handshake.streams.closeable
    private val protocolVersion = handshake.protocolVersion

    /** Device banner from its CNXN, e.g. `device::ro.product.name=...;features=shell_v2,...`. */
    val banner: String = handshake.banner

    /** Largest WRTE payload the device accepts. */
    val maxPayload: Int = handshake.maxPayload

    /** Device properties from the banner (ro.product.name / model / device). */
    val deviceProperties: Map<String, String>

    /** Feature list advertised by adbd. */
    val features: Set<String>

    init {
        val props = HashMap<String, String>()
        val pieces = banner.split(':')
        if (pieces.size > 2) {
            for (prop in pieces[2].split(';')) {
                val kv = prop.split('=')
                if (kv.size == 2) props[kv[0]] = kv[1]
            }
        }
        deviceProperties = props
        features = props["features"]?.split(',')?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
    }

    private val streams = ConcurrentHashMap<Int, AdbStream>()
    private val nextLocalId = AtomicInteger(1)
    private val writeLock = Any()

    @Volatile
    private var failure: AdbException? = null

    @Volatile
    var isClosed: Boolean = false
        private set

    private val reader = Thread({ readLoop() }, "tapir-adb-reader").apply {
        isDaemon = true
        start()
    }

    /** Single background thread for writes that callers must not wait for (CLSE on close, the final socket close). */
    private val background: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "tapir-adb-close").apply { isDaemon = true } }
    }

    /**
     * Sends [m] from a background thread; failures are ignored (the connection reports them).
     * A message queued before [close] is still written: the executor runs it before the
     * transport close that [close] queues after it.
     */
    internal fun sendLater(m: AdbMessage) {
        try {
            background.execute {
                try {
                    send(m, evenIfClosed = true)
                } catch (_: AdbException) {
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    internal fun send(m: AdbMessage, evenIfClosed: Boolean = false) {
        synchronized(writeLock) {
            failure?.let { throw it }
            if (isClosed && !evenIfClosed) throw AdbException.ConnectionLost("connection is closed")
            try {
                AdbMessage.write(output, m, withChecksum = protocolVersion < AdbMessage.A_VERSION_SKIP_CHECKSUM)
            } catch (e: IOException) {
                val err = AdbException.ConnectionLost("write to adbd failed: ${e.message}", e)
                fail(err)
                throw err
            }
        }
    }

    /** Opens an ADB service stream (e.g. `shell,v2,raw:id`). Blocking; use the suspend APIs from coroutines. */
    internal fun openBlocking(service: String, timeoutMillis: Long): AdbStream {
        failure?.let { throw it }
        if (isClosed) throw AdbException.ConnectionLost("connection is closed")
        var id = nextLocalId.getAndIncrement()
        if (id == 0) id = nextLocalId.getAndIncrement()
        val stream = AdbStream(this, id, service, maxPayload)
        streams[id] = stream
        val payload = service.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
        try {
            send(AdbMessage(AdbMessage.A_OPEN, id, 0, payload))
            trace.event(AdbStage.STREAM_OPEN_SENT, "OPEN #$id \"${describeService(service)}\"")
            stream.awaitOpen(timeoutMillis)
        } catch (e: Throwable) {
            streams.remove(id)
            throw e
        }
        trace.event(AdbStage.STREAM_OPENED, "stream #$id opened (remote id ${stream.remoteId})")
        return stream
    }

    internal fun streamClosed(stream: AdbStream, byUs: Boolean) {
        streams.remove(stream.localId)
        if (byUs) trace.event(AdbStage.STREAM_CLOSED, "stream #${stream.localId} closed by app")
    }

    internal fun traceEvent(stage: AdbStage, message: String) = trace.event(stage, message)

    private fun readLoop() {
        try {
            while (!isClosed) {
                val m = AdbMessage.read(input, AdbMessage.MAX_PAYLOAD)
                dispatch(m)
            }
        } catch (e: Throwable) {
            if (!isClosed) {
                val err = when (e) {
                    is AdbException -> e
                    is EOFException -> AdbException.ConnectionLost("adbd closed the connection", e)
                    else -> AdbException.ConnectionLost("connection to adbd lost: ${e.message}", e)
                }
                trace.event(AdbStage.ERROR, err.message ?: "connection lost")
                fail(err)
            }
        }
    }

    private fun dispatch(m: AdbMessage) {
        when (m.command) {
            AdbMessage.A_OKAY -> {
                // OKAY(remote-id = sender's id, local-id = ours)
                if (m.arg0 == 0 || m.arg1 == 0) return
                if (m.payload.isNotEmpty() && m.payload.size != 4) {
                    throw AdbException.ProtocolError("OKAY with ${m.payload.size}-byte payload")
                }
                val s = streams[m.arg1]
                if (s == null) {
                    // Like adb's host side: tell adbd to close a stream we no longer have.
                    send(AdbMessage(AdbMessage.A_CLSE, m.arg1, m.arg0))
                } else {
                    s.onOkay(m.arg0)
                }
            }
            AdbMessage.A_WRTE -> {
                if (m.arg0 == 0 || m.arg1 == 0) return
                streams[m.arg1]?.onWrite(m.arg0, m.payload)
            }
            AdbMessage.A_CLSE -> {
                if (m.arg1 == 0) return
                val s = streams[m.arg1] ?: return
                if (m.arg0 != 0 && s.remoteId != 0 && m.arg0 != s.remoteId) return
                s.onRemoteClose()
                streams.remove(m.arg1)
                trace.event(AdbStage.STREAM_CLOSED, "stream #${m.arg1} closed by device")
            }
            // A repeated CNXN or anything else is ignored, as adbd does with unknown commands.
            else -> Unit
        }
    }

    private fun fail(e: AdbException) {
        if (failure == null) failure = e
        for (s in streams.values) s.onFailure(e)
        streams.clear()
        AdbHandshake.closeQuietly(transportCloseable)
    }

    /**
     * Runs [command] with `sh -c` semantics as uid shell and waits for it to exit.
     * [stdin], if given, is written and then closed. Output beyond [maxOutputBytes] per stream is
     * dropped ([ShellResult.truncated]).
     */
    suspend fun exec(
        command: String,
        timeoutMillis: Long = 30_000,
        stdin: ByteArray? = null,
        maxOutputBytes: Int = 8 * 1024 * 1024,
    ): ShellResult = runInterruptible(Dispatchers.IO) {
        requireShellV2()
        ShellExec.run(this, command, timeoutMillis, maxOutputBytes, stdin)
    }

    /** Starts a (possibly long-lived) process; see [ShellProcess] for lifetime rules. */
    suspend fun openShell(command: String, openTimeoutMillis: Long = ShellExec.OPEN_TIMEOUT_MILLIS): ShellProcess =
        runInterruptible(Dispatchers.IO) {
            requireShellV2()
            ShellProcess(this, openBlocking(ShellV2.service(command), openTimeoutMillis))
        }

    /** Opens a raw ADB service stream (e.g. `shell:`, `exec:cmd`, `tcp:8080`, `localabstract:x`). */
    suspend fun open(service: String, timeoutMillis: Long = ShellExec.OPEN_TIMEOUT_MILLIS): AdbStream =
        runInterruptible(Dispatchers.IO) { openBlocking(service, timeoutMillis) }

    private fun requireShellV2() {
        if ("shell_v2" !in features) {
            throw AdbException.ProtocolError("adbd does not advertise shell_v2 (features: ${features.joinToString(",")})")
        }
    }

    /**
     * Closes the connection and every stream on it. Safe on the main thread: it does not wait for
     * the network (closing a TLS socket writes a close_notify, which happens on a background
     * thread). Pending reads and writes fail with [AdbException.ConnectionLost] right away.
     */
    override fun close() {
        if (isClosed) return
        isClosed = true
        val lost = AdbException.ConnectionLost("connection closed by the app")
        for (s in streams.values) s.onFailure(lost)
        streams.clear()
        try {
            background.execute { AdbHandshake.closeQuietly(transportCloseable) }
            background.shutdown()
        } catch (_: RejectedExecutionException) {
            AdbHandshake.closeQuietly(transportCloseable)
        }
    }

    /** Like [close], but suspends until the transport is actually closed. */
    suspend fun closeAndWait() {
        close()
        runInterruptible(Dispatchers.IO) { background.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS) }
    }

    companion object {
        /** For logs: show the service and the command's first word only (commands may carry secrets). */
        internal fun describeService(service: String): String {
            val colon = service.indexOf(':')
            if (colon < 0) return service
            val head = service.substring(0, colon + 1)
            val cmd = service.substring(colon + 1).trim()
            val first = cmd.split(' ', limit = 2)
            return if (first.size > 1) "$head${first[0]} …" else "$head$cmd"
        }
    }
}

/**
 * One ADB stream. Reads return the WRTE payloads in order; writes are split to [maxPayload] and
 * wait for adbd's OKAY between packets (ADB's one-outstanding-write flow control).
 */
class AdbStream internal constructor(
    private val connection: AdbConnection,
    internal val localId: Int,
    val service: String,
    private val maxPayload: Int,
) : Closeable {
    private enum class State { OPENING, OPEN, CLOSED }

    private val lock = Object()
    private var state = State.OPENING
    private var refused = false
    private var canWrite = false
    private var failure: AdbException? = null
    private val incoming = ArrayDeque<ByteArray>()
    private var buffered = 0
    private var ackPending = false

    @Volatile
    internal var remoteId: Int = 0
        private set

    internal fun awaitOpen(timeoutMillis: Long) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        synchronized(lock) {
            while (state == State.OPENING) {
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0) {
                    state = State.CLOSED
                    throw AdbException.Timeout("adbd did not answer OPEN \"${AdbConnection.describeService(service)}\" in time")
                }
                lock.wait(left)
            }
            failure?.let { throw it }
            if (refused) throw AdbException.ServiceRefused("adbd refused service \"${AdbConnection.describeService(service)}\"")
        }
    }

    internal fun onOkay(remote: Int) {
        synchronized(lock) {
            when (state) {
                State.OPENING -> {
                    remoteId = remote
                    state = State.OPEN
                    canWrite = true
                }
                State.OPEN -> if (remote == remoteId) canWrite = true
                State.CLOSED -> Unit
            }
            lock.notifyAll()
        }
    }

    internal fun onWrite(remote: Int, payload: ByteArray) {
        var ackNow = false
        synchronized(lock) {
            if (state != State.OPEN || remote != remoteId) return
            incoming.addLast(payload)
            buffered += payload.size
            if (buffered <= READ_BUFFER_LIMIT) ackNow = true else ackPending = true
            lock.notifyAll()
        }
        if (ackNow) sendAck()
    }

    internal fun onRemoteClose() {
        synchronized(lock) {
            if (state == State.OPENING) refused = true
            state = State.CLOSED
            lock.notifyAll()
        }
    }

    internal fun onFailure(e: AdbException) {
        synchronized(lock) {
            if (failure == null) failure = e
            state = State.CLOSED
            lock.notifyAll()
        }
    }

    private fun sendAck() {
        try {
            connection.send(AdbMessage(AdbMessage.A_OKAY, localId, remoteId))
        } catch (_: AdbException) {
            // The connection failure is delivered to readers through onFailure.
        }
    }

    /**
     * Next chunk of data, or null at end of stream. Throws [AdbException.Timeout] if nothing
     * arrives within [timeoutMillis] (<= 0 waits forever) and [AdbException.ConnectionLost] if the
     * connection died.
     */
    internal fun readBlocking(timeoutMillis: Long = 0): ByteArray? {
        val deadline = if (timeoutMillis > 0) System.nanoTime() + timeoutMillis * 1_000_000 else Long.MAX_VALUE
        var ack = false
        val chunk: ByteArray?
        synchronized(lock) {
            while (incoming.isEmpty() && state != State.CLOSED) {
                if (timeoutMillis > 0) {
                    val left = (deadline - System.nanoTime()) / 1_000_000
                    if (left <= 0) throw AdbException.Timeout("no data from \"${AdbConnection.describeService(service)}\" in time")
                    lock.wait(left)
                } else {
                    lock.wait()
                }
            }
            if (incoming.isEmpty()) {
                // Closed: end of stream, unless the connection failed underneath us.
                failure?.let { if (!connection.isClosed) throw it }
                return null
            }
            chunk = incoming.removeFirst()
            buffered -= chunk.size
            if (ackPending && buffered <= READ_BUFFER_LIMIT && state == State.OPEN) {
                ackPending = false
                ack = true
            }
        }
        if (ack) sendAck()
        return chunk
    }

    internal fun writeBlocking(data: ByteArray, timeoutMillis: Long = WRITE_TIMEOUT_MILLIS) {
        var off = 0
        while (off < data.size) {
            val n = minOf(maxPayload, data.size - off)
            val deadline = System.nanoTime() + timeoutMillis * 1_000_000
            synchronized(lock) {
                while (state == State.OPEN && !canWrite) {
                    val left = (deadline - System.nanoTime()) / 1_000_000
                    if (left <= 0) throw AdbException.Timeout("adbd did not acknowledge a write in time")
                    lock.wait(left)
                }
                failure?.let { throw it }
                if (state != State.OPEN) throw AdbException.ConnectionLost("stream closed")
                canWrite = false
            }
            connection.send(AdbMessage(AdbMessage.A_WRTE, localId, remoteId, data.copyOfRange(off, off + n)))
            off += n
        }
    }

    /** Waits until our last write was acknowledged (or the stream ended). */
    internal fun awaitWritable(timeoutMillis: Long) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        synchronized(lock) {
            while (state == State.OPEN && !canWrite) {
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0) return
                lock.wait(left)
            }
        }
    }

    val isClosed: Boolean
        get() = synchronized(lock) { state == State.CLOSED && incoming.isEmpty() }

    /** Suspends until the next chunk; null at end of stream. */
    suspend fun read(timeoutMillis: Long = 0): ByteArray? =
        kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) { readBlocking(timeoutMillis) }

    suspend fun write(data: ByteArray) =
        kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) { writeBlocking(data) }

    /** Blocking view for code that wants java.io streams (never use on the main thread). */
    val inputStream: InputStream by lazy { StreamInput() }

    val outputStream: OutputStream by lazy {
        object : OutputStream() {
            override fun write(b: Int) = writeBlocking(byteArrayOf(b.toByte()))
            override fun write(b: ByteArray, off: Int, len: Int) = writeBlocking(b.copyOfRange(off, off + len))
            override fun close() = this@AdbStream.close()
        }
    }

    private inner class StreamInput : InputStream() {
        private var current: ByteArray? = null
        private var pos = 0

        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            var c = current
            if (c == null || pos >= c.size) {
                c = readBlocking() ?: return -1
                current = c
                pos = 0
            }
            val n = minOf(len, c.size - pos)
            System.arraycopy(c, pos, b, off, n)
            pos += n
            return n
        }

        override fun close() = this@AdbStream.close()
    }

    /** Closes the stream (adbd closes its end). Non-blocking; safe on the main thread. */
    override fun close() {
        val sendClose: Boolean
        synchronized(lock) {
            sendClose = state == State.OPEN
            state = State.CLOSED
            incoming.clear()
            lock.notifyAll()
        }
        // Sent from a background thread so close() never touches the network on the caller's thread.
        if (sendClose) connection.sendLater(AdbMessage(AdbMessage.A_CLSE, localId, remoteId))
        connection.streamClosed(this, sendClose)
    }

    companion object {
        /** Unread data we accept before we stop acknowledging (backpressure to the device). */
        const val READ_BUFFER_LIMIT = 1024 * 1024
        const val WRITE_TIMEOUT_MILLIS = 30_000L
    }
}
