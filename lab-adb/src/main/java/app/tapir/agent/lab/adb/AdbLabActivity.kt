package app.tapir.agent.lab.adb

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.tapir.agent.adb.AdbClient
import app.tapir.agent.adb.AdbException
import app.tapir.agent.adb.AdbLog
import app.tapir.agent.adb.AdbPairing
import app.tapir.agent.adb.AdbStage
import app.tapir.agent.adb.PairingState
import app.tapir.agent.adb.protocol.AdbConnection
import app.tapir.agent.adb.protocol.ShellProcess
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Test host for :adb. Every protocol stage reaches the log through [AdbLog.entries]; the pairing
 * service's state is shown on top. Not shipped; plain Views.
 */
class AdbLabActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var client: AdbClient
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var codeField: EditText
    private lateinit var commandField: EditText
    private val buttons = ArrayList<Button>()

    private val connectionLock = Mutex()
    private var connection: AdbConnection? = null
    private var process: ShellProcess? = null
    private var processJob: Job? = null
    private var busy: Job? = null

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val logLines = ArrayDeque<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        client = AdbClient(this)
        setContentView(buildUi())

        scope.launch {
            AdbLog.entries.collect { e -> appendLog("${timeFormat.format(Date(e.timeMillis))} ${e.stage} ${e.message}") }
        }
        scope.launch {
            AdbPairing.state.collect { s -> status.text = "Pairing: ${describe(s)}" }
        }
        note(
            "lab started; Settings.Global adb_wifi_enabled=${client.wirelessDebuggingEnabled() ?: "unreadable"}, " +
                "development_settings_enabled=${client.developerOptionsEnabled() ?: "unreadable"}, " +
                "notifications=${if (AdbPairing.notificationsEnabled(this)) "on" else "off"}",
        )
    }

    override fun onDestroy() {
        // The pairing service is independent of this screen and keeps running.
        val c = connection
        process?.close()
        scope.cancel()
        c?.close()
        super.onDestroy()
    }

    // ---- actions ----

    private fun showIdentity() = action("identity") {
        val id = client.identity()
        note("identity: storage=${id.storage}, sha256=${id.fingerprintSha256}, md5=${id.fingerprintMd5}")
        note("identity: creation self-test: ${id.selfTestDetail}")
        note("identity: self-test now: ${client.selfTest()}")
    }

    private fun startPairing() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
        }
        note(
            "starting pairing service. Now open Settings > Developer options > Wireless debugging > " +
                "Pair device with pairing code, then type the code into the notification's reply field",
        )
        AdbPairing.start(this)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == REQ_NOTIFICATIONS) {
            val ok = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            note("POST_NOTIFICATIONS ${if (ok) "granted" else "denied: use the in-app code field (e.g. in split screen)"}")
            if (ok) AdbPairing.start(this) // re-post the notification now that it can be shown
        }
    }

    private fun submitCode() {
        val code = codeField.text.toString()
        codeField.text.clear()
        if (code.isBlank()) return
        note("submitting code from the in-app field (${code.count { !it.isWhitespace() }} chars)")
        AdbPairing.submitCode(this, code)
    }

    private fun connectAndRunId() = action("connect + id") {
        // Always a fresh connection: this button tests the whole connect path.
        connectionLock.withLock {
            connection?.close()
            connection = null
        }
        val conn = connected()
        val r = conn.exec("id", timeoutMillis = 15_000)
        note("id -> exit ${r.exitCode}\n${r.stdoutText.trimEnd()}${r.stderrText.takeIf { it.isNotEmpty() }?.let { "\nstderr: ${it.trimEnd()}" } ?: ""}")
    }

    private fun runCommand() = action("run") {
        val cmd = commandField.text.toString().trim()
        if (cmd.isEmpty()) return@action
        val r = connected().exec(cmd, timeoutMillis = 60_000)
        val out = buildString {
            append("$ $cmd -> exit ${r.exitCode}")
            if (r.truncated) append(" (output truncated)")
            if (r.stdout.isNotEmpty()) append("\n").append(r.stdoutText.trimEnd().take(MAX_SHOWN))
            if (r.stderr.isNotEmpty()) append("\nstderr: ").append(r.stderrText.trimEnd().take(MAX_SHOWN))
        }
        note(out)
    }

    /** Starts the command as a long-lived process and streams its stdout into the log. */
    private fun startProcess() = action("start process") {
        val cmd = commandField.text.toString().trim().ifEmpty { "while true; do date; sleep 2; done" }
        process?.close()
        processJob?.cancel()
        val p = connected().openShell(cmd)
        process = p
        note("process started: $ $cmd")
        processJob = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val reader = p.stdout.bufferedReader()
                    while (isActive) {
                        val line = runInterruptible { reader.readLine() } ?: break
                        withContext(Dispatchers.Main) { appendLog("  | $line") }
                    }
                }
                val code = p.awaitExit(5_000)
                note("process exited with $code")
            } catch (e: AdbException) {
                note("process: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun stopProcess() {
        val p = process ?: return note("no process")
        process = null
        p.close()
        processJob?.cancel()
        note("process closed (stream CLSE sent; the remote shell gets SIGHUP)")
    }

    private fun disconnect() {
        scope.launch {
            connectionLock.withLock {
                connection?.close() // non-blocking, fine on the main thread
                connection = null
            }
            note("disconnected")
        }
    }

    private fun resetIdentity() = action("reset identity") {
        connectionLock.withLock {
            connection?.close()
            connection = null
        }
        client.resetIdentity()
        note("identity reset: the next use creates a new key, which must be paired again")
    }

    private suspend fun connected(): AdbConnection = connectionLock.withLock {
        connection?.takeUnless { it.isClosed } ?: client.connect().also {
            connection = it
            note("connected: banner=${it.banner.take(120)} maxPayload=${it.maxPayload} features=${it.features.size}")
        }
    }

    /** Runs one UI action at a time; failures are logged with their type. */
    private fun action(name: String, block: suspend () -> Unit) {
        if (busy?.isActive == true) return note("busy; wait for the previous action")
        busy = scope.launch {
            setButtonsEnabled(false)
            try {
                block()
            } catch (e: AdbException) {
                note("$name failed: ${e.javaClass.simpleName}: ${e.message}")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                note("$name failed unexpectedly: ${e.javaClass.name}: ${e.message}")
            } finally {
                setButtonsEnabled(true)
            }
        }
    }

    // ---- UI ----

    private fun note(message: String) = AdbLog.event(AdbStage.INFO, "lab: $message")

    private fun appendLog(line: String) {
        logLines.addLast(line)
        while (logLines.size > MAX_LOG_LINES) logLines.removeFirst()
        logView.text = logLines.joinToString("\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun setButtonsEnabled(enabled: Boolean) {
        // Pairing controls stay usable: they talk to the service, not to the busy coroutine.
        buttons.forEach { if (it.tag != "always") it.isEnabled = enabled }
    }

    private fun describe(s: PairingState): String = when (s) {
        PairingState.Idle -> "idle"
        is PairingState.Searching -> "searching for the pairing service" + (s.problem?.let { " ($it: ${it.message(this)})" } ?: "")
        is PairingState.AwaitingCode -> "pairing service on port ${s.endpoint.port}; waiting for the code" + (s.problem?.let { " ($it: ${it.message(this)})" } ?: "")
        is PairingState.Pairing -> "pairing with port ${s.endpoint.port}..."
        is PairingState.Paired -> "paired (device ${s.deviceGuid})"
        is PairingState.Failed -> "failed: ${s.problem}: ${s.error.javaClass.simpleName}: ${s.error.message}"
    }

    private fun buildUi(): View {
        val pad = (12 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        // targetSdk 36 is edge-to-edge: keep content out of the system bars and the keyboard.
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.ime())
            v.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom)
            insets
        }

        status = TextView(this).apply { textSize = 15f; setTypeface(typeface, Typeface.BOLD) }
        root.addView(status)

        val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun row(vararg views: View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            views.forEach { addView(it, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) }
            controls.addView(this)
        }
        fun button(label: String, always: Boolean = false, onClick: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            if (always) tag = "always"
            setOnClickListener { onClick() }
            buttons.add(this)
        }

        row(button("Start pairing", always = true) { startPairing() }, button("Stop pairing", always = true) { AdbPairing.stop(this) })
        codeField = EditText(this).apply {
            hint = "pairing code (fallback)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        row(codeField, button("Submit code", always = true) { submitCode() })
        row(button("Connect + run id") { connectAndRunId() }, button("Identity / self-test") { showIdentity() })
        commandField = EditText(this).apply {
            hint = "shell command"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            typeface = Typeface.MONOSPACE
        }
        controls.addView(commandField)
        row(button("Run") { runCommand() }, button("Start as process") { startProcess() }, button("Stop process", always = true) { stopProcess() })
        row(
            button("Disconnect") { disconnect() },
            button("Reset identity") { resetIdentity() },
            button("Clear log", always = true) { logLines.clear(); logView.text = "" },
        )
        root.addView(controls)

        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
        }
        logScroll = ScrollView(this).apply { addView(logView, MATCH_PARENT, WRAP_CONTENT) }
        root.addView(logScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        return root
    }

    private companion object {
        const val REQ_NOTIFICATIONS = 1
        const val MAX_LOG_LINES = 1500
        const val MAX_SHOWN = 20_000
    }
}
