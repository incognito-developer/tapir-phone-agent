package app.tapir.agent.lab.hand

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.util.Log
import app.tapir.agent.hand.client.HandConnection
import app.tapir.agent.hand.client.HandLauncher
import app.tapir.agent.hand.screen.VirtualScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Process-wide lab state and text commands, shared by LabActivity (buttons) and
 * LabCommandProvider (`adb shell content call ...`, works with the activity in the background or
 * the phone locked). Automated tests only ever target DummyActivity, this app's own test screen.
 */
object LabController {
    const val TAG = "TapirLab"

    val scope = MainScope()
    private val _screen = MutableStateFlow<VirtualScreen?>(null)
    val screen: StateFlow<VirtualScreen?> = _screen.asStateFlow()
    private val _lastResult = MutableStateFlow("")
    val lastResult: StateFlow<String> = _lastResult.asStateFlow()

    /** Updated by LabActivity (draws of the live view) and VirtualScreenView's agent-touch callback. */
    @Volatile var viewDrawCount = 0L
    @Volatile var agentTouches = 0

    val commands = listOf(
        "prepare", "create", "create unlocked", "dummy", "tapcounter", "tapfield", "type", "swipelist", "back",
        "capture", "forward on", "forward off", "fps", "probe", "selftest", "diag", "resize 720 1560 320",
        "errors", "racerelease", "idle", "release", "shutdown", "status",
    ) + LabElements.commands

    /** Touch forwarding is a property of the view; the activity applies this value. */
    val forwarding = MutableStateFlow(false)

    init {
        scope.launch {
            HandConnection.state.collect { if (it !is app.tapir.agent.hand.client.HandState.Connected) setScreen(null) }
        }
    }

    private fun setScreen(s: VirtualScreen?) {
        _screen.value = s
        if (s != null) scope.launch { s.alive.collect { alive -> if (!alive && _screen.value === s) _screen.value = null } }
    }

    /** Runs a command; returns the result line (also logged as "RESULT ..."). */
    suspend fun run(context: Context, cmd: String): String {
        val line = try {
            "$cmd -> ${execute(context.applicationContext, cmd.trim().split(Regex("\\s+")))}"
        } catch (e: Throwable) {
            Log.w(TAG, "command '$cmd' failed", e)
            val code = (e as? app.tapir.agent.hand.client.HandError)?.code
            "$cmd -> FAILED${if (code != null) " [code $code ${e.javaClass.simpleName}]" else ""}: $e"
        }
        _lastResult.value = line
        Log.i(TAG, "RESULT $line")
        return line
    }

    private fun requireScreen() = _screen.value ?: error("no screen; run 'create' first")
    private fun w(s: VirtualScreen) = s.size.value.width.toFloat()
    private fun h(s: VirtualScreen) = s.size.value.height.toFloat()

    private suspend fun execute(ctx: Context, a: List<String>): String = withContext(Dispatchers.Main) {
        when (a[0]) {
            "prepare" -> {
                // prepare [idleMs]: optional idle timeout for the hand (0 = off).
                val launcher = HandLauncher(ctx)
                val cmd = a.getOrNull(1)?.toLong()?.let { launcher.prepareLaunchCommand(it) } ?: launcher.prepareLaunchCommand()
                File(ctx.filesDir, "launch.sh").writeText(cmd + "\n")
                // The file keeps the real command (app-private, read via run-as); the log never has the token.
                Log.i(TAG, "LAUNCH_CMD ${HandLauncher.redactForLog(cmd)}")
                "launch command written to files/launch.sh"
            }
            "create" -> {
                _screen.value?.release()
                setScreen(null)
                val unlocked = a.getOrNull(1) == "unlocked"
                val nums = a.drop(1).mapNotNull { it.toIntOrNull() }
                val w = nums.getOrNull(0) ?: 1080
                val h = nums.getOrNull(1) ?: 2340
                val dpi = nums.getOrNull(2) ?: 480
                val s = VirtualScreen.create(w, h, dpi, name = "lab", options = VirtualScreen.Options(alwaysUnlocked = unlocked))
                setScreen(s)
                val iso = s.isolation
                "display ${s.displayId} ${w}x$h@$dpi; group=${iso.displayGroupId} mainGroup=${iso.mainDisplayGroupId} " +
                    "ownGroup=${iso.ownDisplayGroup} alwaysUnlocked=${iso.alwaysUnlocked} " +
                    "(requested ${iso.alwaysUnlockedRequested}); ${s.diagnostics()}"
            }
            "dummy" -> { requireScreen().launchOwnActivity(DummyActivity::class.java); "started DummyActivity" }
            // Positions are fractions of the display height matching DummyActivity's fixed layout.
            "tapcounter" -> { val s = requireScreen(); s.tap(w(s) * 0.5f, h(s) * 0.25f); "tapped counter" }
            "tapfield" -> { val s = requireScreen(); s.tap(w(s) * 0.5f, h(s) * 0.45f); "tapped text field" }
            "type" -> { requireScreen().text("tapir test 123"); "typed 'tapir test 123'" }
            "swipelist" -> {
                val s = requireScreen()
                s.swipe(w(s) * 0.5f, h(s) * 0.92f, w(s) * 0.5f, h(s) * 0.58f, 400)
                "swiped list"
            }
            "back" -> { requireScreen().back(); "back" }
            "capture" -> {
                val s = requireScreen()
                val t0 = SystemClock.uptimeMillis()
                val bmp = s.capture()
                val ms = SystemClock.uptimeMillis() - t0
                val file = File(ctx.filesDir, "capture.png")
                withContext(Dispatchers.IO) { file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                "capture ${bmp.width}x${bmp.height} in $ms ms, ${describe(bmp)} -> files/capture.png"
            }
            "forward" -> { forwarding.value = a.getOrNull(1) != "off"; "forwarding=${forwarding.value}" }
            "fps" -> {
                val s = requireScreen()
                val f0 = s.frameCount
                val d0 = viewDrawCount
                val t0 = SystemClock.uptimeMillis()
                // Scroll the dummy's list down and up for ~3 s so the display keeps producing frames.
                s.swipe(w(s) * 0.5f, h(s) * 0.95f, w(s) * 0.5f, h(s) * 0.55f, 1500)
                s.swipe(w(s) * 0.5f, h(s) * 0.55f, w(s) * 0.5f, h(s) * 0.95f, 1500)
                delay(200)
                val secs = (SystemClock.uptimeMillis() - t0) / 1000.0
                "frames received %.1f/s, view draws %.1f/s over %.1f s".format(
                    (s.frameCount - f0) / secs, (viewDrawCount - d0) / secs, secs)
            }
            "probe" -> probeFromOtherUid(ctx)
            "selftest" -> {
                // Same-process call: Binder.getCallingUid() is this app's uid, which must be refused.
                val extras = Bundle().apply { putString("token", "00".repeat(32)); putBinder("hand", Binder()) }
                val reply = ctx.contentResolver.call("${ctx.packageName}.hand", "attach", null, extras)
                "provider call from own uid ${Process.myUid()}: ok=${reply?.getBoolean("ok")} error=${reply?.getString("error")}"
            }
            "diag" -> requireScreen().diagnostics()
            // Typed errors without launching anything: an unknown display id, and a package that
            // does not exist (the hand finds no launch intent, so nothing starts).
            "errors" -> withContext(Dispatchers.IO) {
                val hand = HandConnection.requireService()
                fun outcome(block: () -> Unit) = try {
                    app.tapir.agent.hand.client.HandError.call(block); "no error"
                } catch (e: Exception) {
                    "${e.javaClass.simpleName} code=${(e as? app.tapir.agent.hand.client.HandError)?.code}"
                }
                val unknown = outcome { hand.getDisplayDiagnostics(424242) }
                val notLaunchable = _screen.value?.let { s ->
                    outcome { hand.launchApp(s.displayId, "app.tapir.agent.lab.hand.does.not.exist") }
                } ?: "(no screen)"
                // Hangul cannot be typed as key events; the hand checks every character first and types nothing.
                val hangul = _screen.value?.let { s -> outcome { hand.injectText(s.displayId, "한글") } } ?: "(no screen)"
                "unknownDisplay -> $unknown; missingPackage -> $notLaunchable; hangulText -> $hangul"
            }
            // A 1.5 s swipe on the dummy, released after 300 ms: must fail with ScreenReleased.
            "racerelease" -> {
                val s = requireScreen()
                val swipe = scope.async {
                    runCatching { s.swipe(w(s) * 0.5f, h(s) * 0.9f, w(s) * 0.5f, h(s) * 0.6f, 1500) }
                }
                delay(300)
                s.release(); setScreen(null)
                val r = swipe.await()
                "swipe racing release -> " + (r.exceptionOrNull()?.let { "${it.javaClass.name}: ${it.message}" } ?: "completed")
            }
            // Removes tasks left on displays that no longer exist (only dead displays are touched).
            "cleanup" -> {
                val ids = a.drop(1).map { it.toInt() }.toIntArray()
                val clean = withContext(Dispatchers.IO) { HandConnection.requireService().removeStrandedTasks(ids) }
                "cleanup ${ids.toList()} -> clean ${clean.toList()}"
            }
            "resize" -> { requireScreen().resize(a[1].toInt(), a[2].toInt(), a[3].toInt()); "resized to ${a[1]}x${a[2]}@${a[3]}" }
            "release" -> {
                val id = _screen.value?.displayId
                _screen.value?.release(); setScreen(null)
                "released display $id"
            }
            "shutdown" -> { setScreen(null); HandConnection.shutdown(); "shutdown sent" }
            // idle <ms>: hand idle timeout (0 = off); "idle" alone shows it.
            "idle" -> withContext(Dispatchers.IO) {
                val hand = HandConnection.requireService()
                a.getOrNull(1)?.toLong()?.let { hand.setIdleTimeoutMillis(it) }
                "idle timeout ${hand.idleTimeoutMillis} ms"
            }
            "status" -> {
                val s = _screen.value
                "${HandConnection.state.value} screen=${s?.displayId} alive=${s?.alive?.value} frames=${s?.frameCount} " +
                    "lastFrameAgoMs=${s?.let { SystemClock.uptimeMillis() - it.lastFrameUptimeMillis }} agentTouches=$agentTouches"
            }
            else -> LabElements.run({ requireScreen() }, a) ?: "unknown command"
        }
    }

    /** Mean brightness and fraction of non-black pixels, sampled on a grid. */
    private fun describe(b: Bitmap): String {
        var sum = 0L
        var nonBlack = 0
        var n = 0
        for (y in 0 until b.height step 20) for (x in 0 until b.width step 20) {
            val c = b.getPixel(x, y)
            val l = (Color.red(c) + Color.green(c) + Color.blue(c)) / 3
            sum += l; n++
            if (l > 16) nonBlack++
        }
        return "meanLuma=${sum / n} nonBlack=${100 * nonBlack / n}%"
    }

    private suspend fun probeFromOtherUid(ctx: Context): String {
        val hand = HandConnection.requireService().asBinder()
        var connection: ServiceConnection? = null
        val binder = suspendCancellableCoroutine<IBinder> { cont ->
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder) {
                    if (cont.isActive) cont.resumeWith(Result.success(service))
                }
                override fun onServiceDisconnected(name: ComponentName?) {}
            }
            connection = conn
            ctx.bindService(Intent(ctx, ProbeService::class.java), conn, Context.BIND_AUTO_CREATE)
        }
        return try {
            withContext(Dispatchers.IO) {
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    data.writeStrongBinder(hand)
                    binder.transact(ProbeService.PROBE, data, reply, 0)
                    reply.readString() ?: "no reply"
                } finally {
                    data.recycle(); reply.recycle()
                }
            }
        } finally {
            connection?.let { ctx.unbindService(it) }
        }
    }
}
