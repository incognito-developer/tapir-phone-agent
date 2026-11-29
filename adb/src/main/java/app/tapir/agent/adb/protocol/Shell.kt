package app.tapir.agent.adb.protocol

import app.tapir.agent.adb.AdbException
import app.tapir.agent.adb.AdbStage
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/**
 * adbd's shell protocol v2 (shell_protocol.h): packets of {u8 id, u32 length (little-endian), data}
 * carried inside an ADB stream opened with `shell,v2,raw:<command>`.
 */
internal object ShellV2 {
    const val ID_STDIN = 0
    const val ID_STDOUT = 1
    const val ID_STDERR = 2
    const val ID_EXIT = 3
    const val ID_CLOSE_STDIN = 4
    const val ID_WINDOW_SIZE_CHANGE = 5
    const val HEADER_SIZE = 5

    fun service(command: String): String = "shell,v2,raw:$command"

    fun packet(id: Int, data: ByteArray): ByteArray {
        val out = ByteArray(HEADER_SIZE + data.size)
        out[0] = id.toByte()
        AdbMessage.putLe32(out, 1, data.size)
        System.arraycopy(data, 0, out, HEADER_SIZE, data.size)
        return out
    }

    /** Incremental decoder: shell packets may be split across or packed into ADB WRTE payloads. */
    class Parser(private val maxPacket: Int = 16 * 1024 * 1024) {
        private val header = ByteArray(HEADER_SIZE)
        private var headerFill = 0
        private var body: ByteArray? = null
        private var bodyFill = 0
        private var id = 0

        fun feed(chunk: ByteArray, emit: (id: Int, data: ByteArray) -> Unit) {
            var pos = 0
            while (pos < chunk.size) {
                val b = body
                if (b == null) {
                    val n = minOf(HEADER_SIZE - headerFill, chunk.size - pos)
                    System.arraycopy(chunk, pos, header, headerFill, n)
                    headerFill += n
                    pos += n
                    if (headerFill == HEADER_SIZE) {
                        id = header[0].toInt() and 0xff
                        val len = AdbMessage.getLe32(header, 1)
                        if (len < 0 || len > maxPacket) throw AdbException.ProtocolError("shell packet of $len bytes")
                        headerFill = 0
                        if (len == 0) {
                            emit(id, AdbMessage.EMPTY)
                        } else {
                            body = ByteArray(len)
                            bodyFill = 0
                        }
                    }
                } else {
                    val n = minOf(b.size - bodyFill, chunk.size - pos)
                    System.arraycopy(chunk, pos, b, bodyFill, n)
                    bodyFill += n
                    pos += n
                    if (bodyFill == b.size) {
                        body = null
                        emit(id, b)
                    }
                }
            }
        }

        val isIdle: Boolean get() = headerFill == 0 && body == null
    }
}

/** Output of a finished command. */
class ShellResult(
    /** Process exit status (0-255) as reported by adbd. */
    val exitCode: Int,
    val stdout: ByteArray,
    val stderr: ByteArray,
    /** True if output beyond the size limit was discarded. */
    val truncated: Boolean,
) {
    val stdoutText: String get() = String(stdout, Charsets.UTF_8)
    val stderrText: String get() = String(stderr, Charsets.UTF_8)
    override fun toString(): String = "ShellResult(exit=$exitCode, stdout=${stdout.size}B, stderr=${stderr.size}B)"
}

internal object ShellExec {
    /** Runs [command] to completion, collecting output (each stream capped at [maxOutputBytes]). */
    fun run(connection: AdbConnection, command: String, timeoutMillis: Long, maxOutputBytes: Int, stdin: ByteArray?): ShellResult {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        fun left(): Long {
            val l = (deadline - System.nanoTime()) / 1_000_000
            if (l <= 0) throw AdbException.Timeout("command did not finish within $timeoutMillis ms")
            return l
        }
        val stream = connection.openBlocking(ShellV2.service(command), minOf(left(), OPEN_TIMEOUT_MILLIS))
        try {
            if (stdin != null) {
                if (stdin.isNotEmpty()) stream.writeBlocking(ShellV2.packet(ShellV2.ID_STDIN, stdin), left())
                stream.writeBlocking(ShellV2.packet(ShellV2.ID_CLOSE_STDIN, AdbMessage.EMPTY), left())
            }
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            var truncated = false
            var exit: Int? = null
            var reportedOutput = false
            val parser = ShellV2.Parser()
            while (true) {
                val chunk = stream.readBlocking(left()) ?: break
                parser.feed(chunk) { id, data ->
                    when (id) {
                        ShellV2.ID_STDOUT, ShellV2.ID_STDERR -> {
                            val sink = if (id == ShellV2.ID_STDOUT) out else err
                            val room = maxOutputBytes - sink.size()
                            if (data.size > room) truncated = true
                            if (room > 0) sink.write(data, 0, minOf(room, data.size))
                            if (!reportedOutput) {
                                reportedOutput = true
                                connection.traceEvent(AdbStage.STREAM_OUTPUT, "receiving output (${data.size} bytes in first packet)")
                            }
                        }
                        ShellV2.ID_EXIT -> exit = if (data.isNotEmpty()) data[0].toInt() and 0xff else 0
                        else -> Unit
                    }
                }
            }
            val code = exit ?: throw AdbException.ConnectionLost("shell stream ended without an exit status")
            connection.traceEvent(AdbStage.STREAM_EXIT, "exit status $code (stdout ${out.size()} B, stderr ${err.size()} B)")
            return ShellResult(code, out.toByteArray(), err.toByteArray(), truncated)
        } finally {
            stream.close()
        }
    }

    const val OPEN_TIMEOUT_MILLIS = 10_000L
}

/**
 * A process started through `shell,v2,raw:`, for long-lived commands. Its stdout and stderr are
 * delivered through [stdout] and [stderr]; read them (or call [discardOutput]) or the process will
 * eventually block once about 1 MiB of unread output is buffered here and adbd stops sending.
 *
 * Lifetime: the process lives as long as this stream. When the stream or the connection closes,
 * adbd sends SIGHUP to the process it started (the shell). A helper that must outlive the
 * connection has to detach itself (e.g. `setsid`/`nohup` with output redirected) - adbd only
 * signals its direct child.
 */
class ShellProcess internal constructor(
    private val connection: AdbConnection,
    private val stream: AdbStream,
) : Closeable {
    private val lock = Object()
    private var exitCode: Int? = null
    private var ended = false
    private var endFailure: AdbException? = null

    private val stdoutQueue = ChunkInput()
    private val stderrQueue = ChunkInput()

    /** The process's standard output. Returns -1 at end of stream. Blocking (use from an I/O thread). */
    val stdout: InputStream get() = stdoutQueue

    /** The process's standard error. */
    val stderr: InputStream get() = stderrQueue

    private val pump = Thread({ pumpLoop() }, "tapir-adb-shell-${stream.localId}").apply {
        isDaemon = true
        start()
    }

    private fun pumpLoop() {
        val parser = ShellV2.Parser()
        var first = true
        try {
            while (true) {
                val chunk = stream.readBlocking() ?: break
                parser.feed(chunk) { id, data ->
                    when (id) {
                        ShellV2.ID_STDOUT -> stdoutQueue.offer(data)
                        ShellV2.ID_STDERR -> stderrQueue.offer(data)
                        ShellV2.ID_EXIT -> synchronized(lock) {
                            exitCode = if (data.isNotEmpty()) data[0].toInt() and 0xff else 0
                            connection.traceEvent(AdbStage.STREAM_EXIT, "process exited with status $exitCode")
                        }
                        else -> Unit
                    }
                    if (first && (id == ShellV2.ID_STDOUT || id == ShellV2.ID_STDERR)) {
                        first = false
                        connection.traceEvent(AdbStage.STREAM_OUTPUT, "process produced output")
                    }
                }
            }
        } catch (e: AdbException) {
            synchronized(lock) { endFailure = e }
        } catch (_: InterruptedException) {
        } finally {
            stdoutQueue.finish()
            stderrQueue.finish()
            synchronized(lock) {
                ended = true
                lock.notifyAll()
            }
        }
    }

    /** Exit status if the process has exited, else null. */
    val exitStatus: Int? get() = synchronized(lock) { exitCode }

    /** True once the stream has ended (process exited, stream or connection closed). */
    val isFinished: Boolean get() = synchronized(lock) { ended }

    /** Writes to the process's stdin. */
    suspend fun writeStdin(data: ByteArray) = runInterruptible(Dispatchers.IO) {
        if (data.isNotEmpty()) stream.writeBlocking(ShellV2.packet(ShellV2.ID_STDIN, data))
    }

    /** Closes the process's stdin (it sees EOF). */
    suspend fun closeStdin() = runInterruptible(Dispatchers.IO) {
        stream.writeBlocking(ShellV2.packet(ShellV2.ID_CLOSE_STDIN, AdbMessage.EMPTY))
    }

    /** Drops all output from now on (for helpers whose output nobody reads). */
    fun discardOutput() {
        stdoutQueue.discard()
        stderrQueue.discard()
    }

    /**
     * Waits for the stream to end and returns the exit status. Throws [AdbException.Timeout] after
     * [timeoutMillis] (<= 0: wait forever) and [AdbException.ConnectionLost] if the stream ended
     * without an exit status.
     */
    suspend fun awaitExit(timeoutMillis: Long = 0): Int = runInterruptible(Dispatchers.IO) {
        val deadline = if (timeoutMillis > 0) System.nanoTime() + timeoutMillis * 1_000_000 else Long.MAX_VALUE
        synchronized(lock) {
            while (!ended) {
                if (timeoutMillis > 0) {
                    val left = (deadline - System.nanoTime()) / 1_000_000
                    if (left <= 0) throw AdbException.Timeout("process still running after $timeoutMillis ms")
                    lock.wait(left)
                } else {
                    lock.wait()
                }
            }
            exitCode ?: throw (endFailure ?: AdbException.ConnectionLost("process stream ended without exit status"))
        }
    }

    /** Closes the stream; adbd then sends SIGHUP to the process. */
    override fun close() {
        stream.close()
        pump.interrupt()
    }

    /** A bounded chunk queue exposed as an InputStream. */
    private class ChunkInput : InputStream() {
        private val lock = Object()
        private val chunks = ArrayDeque<ByteArray>()
        private var size = 0
        private var finished = false
        private var discarding = false
        private var current: ByteArray? = null
        private var pos = 0

        fun offer(data: ByteArray) {
            synchronized(lock) {
                if (discarding || finished) return
                while (size >= LIMIT && !discarding && !finished) lock.wait()
                if (discarding || finished) return
                chunks.addLast(data)
                size += data.size
                lock.notifyAll()
            }
        }

        fun finish() = synchronized(lock) {
            finished = true
            lock.notifyAll()
        }

        fun discard() = synchronized(lock) {
            discarding = true
            chunks.clear()
            size = 0
            lock.notifyAll()
        }

        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            synchronized(lock) {
                var c = current
                if (c == null || pos >= c.size) {
                    while (chunks.isEmpty() && !finished && !discarding) lock.wait()
                    if (chunks.isEmpty()) return -1
                    c = chunks.removeFirst()
                    size -= c.size
                    current = c
                    pos = 0
                    lock.notifyAll()
                }
                val n = minOf(len, c.size - pos)
                System.arraycopy(c, pos, b, off, n)
                pos += n
                return n
            }
        }

        @Throws(IOException::class)
        override fun available(): Int = synchronized(lock) { (current?.let { it.size - pos } ?: 0) }

        override fun close() = discard()

        companion object {
            const val LIMIT = 1024 * 1024
        }
    }
}
