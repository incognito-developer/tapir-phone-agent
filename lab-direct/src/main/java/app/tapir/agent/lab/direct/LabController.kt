package app.tapir.agent.lab.direct

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Process
import android.os.SystemClock
import android.util.Log
import app.tapir.agent.direct.CaptureMode
import app.tapir.agent.direct.DirectControl
import app.tapir.agent.direct.DirectSession
import app.tapir.agent.direct.OverlayMode
import app.tapir.agent.direct.ScrollDirection
import app.tapir.agent.direct.TextMode
import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.model.ElementRole
import app.tapir.agent.direct.model.ScreenElement
import app.tapir.agent.direct.model.ScreenSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Lab state and text commands, shared by LabActivity (buttons) and LabCommandProvider
 * (`adb shell content call ...`). Every command that acts first checks that DummyActivity - this
 * app's own clearly labelled test screen - is in front, and refuses otherwise. Commands that would
 * act outside the dummy (home, recents, launch) need an explicit "confirm" argument and are only
 * for supervised steps.
 */
object LabController {
    const val TAG = "TapirLab"

    private var session: DirectSession? = null
    private val _lastResult = MutableStateFlow("")
    val lastResult: StateFlow<String> = _lastResult.asStateFlow()

    val commands = listOf(
        "status", "settings", "dummy", "open", "windows", "read",
        "tapcounter", "tapcounterxy", "tapcounter10", "longpress", "longpressxy", "tapfield", "type", "typeko",
        "typepassword", "scrolllist", "swipelist", "tapbottom", "tapfiltered", "back",
        "capture", "capturehide", "captureburst", "mode capsule", "mode chat", "mode hidden",
        "launchown", "pause", "resume", "diag", "close",
    )

    suspend fun run(context: Context, cmd: String): String {
        val line = try {
            "$cmd -> ${execute(context.applicationContext, cmd.trim().split(Regex("\\s+")))}"
        } catch (e: Throwable) {
            Log.w(TAG, "command '$cmd' failed: ${e.javaClass.simpleName}")
            "$cmd -> FAILED: ${e.javaClass.simpleName}"
        }
        _lastResult.value = line
        Log.i(TAG, "RESULT $line")
        return line
    }

    private fun s(): DirectSession = session?.takeIf { it.alive.value } ?: error("no open session; run 'open'")

    private fun r(result: DirectResult<*>): String = when (result) {
        is DirectResult.Ok -> "OK ${result.value ?: ""}".trim()
        is DirectResult.Refused -> "REFUSED ${result.refusal}"
        is DirectResult.Failed -> "FAILED ${result.failure} ${result.detail ?: ""}".trim()
    }

    /** Reads the screen and refuses unless the dummy is what is in front. */
    private suspend fun dummySnapshot(ctx: Context): ScreenSnapshot {
        check(DummyActivity.Counters.resumed) { "dummy not resumed; run 'dummy'" }
        val res = s().readScreen()
        val snap = (res as? DirectResult.Ok)?.value ?: error("read: ${r(res)}")
        check(snap.foregroundPackage == ctx.packageName) { "dummy not in front (foreground=${snap.foregroundPackage})" }
        return snap
    }

    private fun ScreenSnapshot.find(pred: (ScreenElement) -> Boolean): ScreenElement =
        elements.firstOrNull(pred) ?: error("element not found")

    private fun ScreenElement.startsWith(prefix: String) = text?.startsWith(prefix) == true

    private suspend fun execute(ctx: Context, a: List<String>): String = withContext(Dispatchers.Main) {
        val c = DummyActivity.Counters
        when (a[0]) {
            "status" -> "state=${DirectControl.state.value} overlay=${DirectControl.overlay.value} " +
                "session=${session?.id} alive=${session?.alive?.value} | dummy: ${c.line()} | panel: sent=${LabOverlay.messagesSent} lifecycleOwner=${LabOverlay.lifecycleOwnerFound}"
            "settings" -> "opened=${DirectControl.openAccessibilitySettings(ctx)} (enable 'Tapir direct control' by hand)"
            "dummy" -> {
                ctx.startActivity(Intent(ctx, DummyActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "started DummyActivity"
            }
            "open" -> when (val res = DirectControl.openSession()) {
                is DirectResult.Ok -> { session = res.value; "OK session ${res.value.id}" }
                else -> r(res)
            }
            "windows" -> when (val res = s().windows()) {
                is DirectResult.Ok -> res.value.joinToString("\n", prefix = "\n") {
                    "#${it.id} ${it.kind} layer=${it.layer} ${it.bounds} pkg=${it.packageName} active=${it.active} focused=${it.focused} readable=${it.readable} denied=${it.deniedCategory}"
                }
                else -> r(res)
            }
            "read" -> when (val res = s().readScreen()) {
                is DirectResult.Ok -> {
                    val snap = res.value
                    if (snap.elements.all { it.packageName == ctx.packageName }) "\n" + snap.toPromptText()
                    // Not the dummy: print shapes only, never other apps' text.
                    else "\n" + snap.elements.joinToString("\n") { "${it.number} ${it.role.label} ${it.bounds} pkg=${it.packageName}" }
                }
                else -> r(res)
            }
            "tapcounter", "tapcounterxy" -> {
                val before = c.taps
                val snap = dummySnapshot(ctx)
                val el = snap.find { it.startsWith("counter:") }
                val res = if (a[0] == "tapcounter") s().tapElement(snap, el.number)
                else s().tap(el.bounds.centerX.toFloat(), el.bounds.centerY.toFloat())
                delay(300)
                "${r(res)} taps $before->${c.taps} phase=${DirectControl.state.value.session}"
            }
            "tapcounter10" -> {
                val before = c.taps
                val el = dummySnapshot(ctx).find { it.startsWith("counter:") }
                var last = ""
                repeat(10) {
                    last = r(s().tap(el.bounds.centerX.toFloat(), el.bounds.centerY.toFloat()))
                    delay(150)
                }
                delay(300)
                "last=$last taps $before->${c.taps} (expect +10) phase=${DirectControl.state.value.session} diag=${DirectControl.diagnostics()}"
            }
            "longpress", "longpressxy" -> {
                val before = c.longPresses
                val snap = dummySnapshot(ctx)
                val el = snap.find { it.startsWith("long presses:") }
                val res = if (a[0] == "longpress") s().longPressElement(snap, el.number)
                else s().longPress(el.bounds.centerX.toFloat(), el.bounds.centerY.toFloat())
                delay(300)
                "${r(res)} longPresses $before->${c.longPresses}"
            }
            "tapfield" -> {
                val snap = dummySnapshot(ctx)
                val el = snap.find { it.role == ElementRole.TEXT_FIELD && !it.password }
                "${r(s().tapElement(snap, el.number))}"
            }
            "type" -> {
                dummySnapshot(ctx)
                val res = s().enterText("tapir test 123", TextMode.INSERT)
                delay(200)
                "${r(res)} textLength=${c.textLength}"
            }
            "typeko" -> {
                val snap = dummySnapshot(ctx)
                val el = snap.find { it.role == ElementRole.TEXT_FIELD && !it.password }
                val res = s().setElementText(snap, el.number, DummyActivity.KOREAN_SAMPLE, TextMode.REPLACE)
                delay(200)
                "${r(res)} textMatchesKorean=${c.textMatchesKorean} textLength=${c.textLength}"
            }
            "typepassword" -> {
                val snap = dummySnapshot(ctx)
                val el = snap.find { it.password }
                val res = s().setElementText(snap, el.number, "lab-pw-1", TextMode.REPLACE)
                delay(200)
                val after = dummySnapshot(ctx)
                val leaked = after.toPromptText().contains("lab-pw-1")
                "${r(res)} passwordLength=${c.passwordLength} (expect 8) textInElementList=$leaked (expect false)"
            }
            "scrolllist", "swipelist" -> {
                val before = c.firstVisibleRow
                val snap = dummySnapshot(ctx)
                val el = snap.find { it.role == ElementRole.LIST }
                val res = if (a[0] == "scrolllist") s().scrollElement(snap, el.number, ScrollDirection.DOWN)
                else s().swipe(el.bounds.centerX.toFloat(), (el.bounds.top + el.bounds.height * 0.8f), el.bounds.centerX.toFloat(), (el.bounds.top + el.bounds.height * 0.2f), 400)
                delay(800)
                "${r(res)} firstVisibleRow $before->${c.firstVisibleRow}"
            }
            "tapbottom" -> {
                // The bottom button lies under Tapir's panel: the tap must pass through the panel.
                val before = c.bottomTaps
                val sent = LabOverlay.messagesSent
                val el = dummySnapshot(ctx).find { it.startsWith("bottom taps:") }
                val res = s().tap(el.bounds.centerX.toFloat(), (el.bounds.bottom - el.bounds.height / 4).toFloat())
                delay(300)
                "${r(res)} bottomTaps $before->${c.bottomTaps} panelMessages $sent->${LabOverlay.messagesSent} " +
                    "phase=${DirectControl.state.value.session} passThroughSetupMs=${DirectControl.diagnostics().lastPassThroughSetupMillis}"
            }
            "tapfiltered" -> {
                val before = c.filteredTaps
                val obscured = c.obscuredDowns
                val el = dummySnapshot(ctx).find { it.startsWith("filtered taps:") }
                val res = s().tap(el.bounds.centerX.toFloat(), el.bounds.centerY.toFloat())
                delay(300)
                "${r(res)} filteredTaps $before->${c.filteredTaps} obscuredDowns $obscured->${c.obscuredDowns} lastDownFlags=0x${Integer.toHexString(c.lastDownFlags)}"
            }
            "back" -> {
                dummySnapshot(ctx)
                val before = c.backs
                val res = s().back()
                delay(300)
                "${r(res)} backs $before->${c.backs}"
            }
            "capture", "capturehide" -> {
                dummySnapshot(ctx)
                val t0 = SystemClock.uptimeMillis()
                val res = s().capture(if (a[0] == "capture") CaptureMode.AUTO else CaptureMode.HIDE_OVERLAY)
                val ms = SystemClock.uptimeMillis() - t0
                when (res) {
                    is DirectResult.Ok -> {
                        val f = res.value
                        val stats = describe(f.bitmap)
                        f.bitmap.recycle()
                        "OK ${f.method} in $ms ms masked=${f.maskedRects} $stats hiddenMs=${DirectControl.diagnostics().lastOverlayHiddenMillis}"
                    }
                    else -> r(res)
                }
            }
            "captureburst" -> {
                dummySnapshot(ctx)
                val out = (1..6).map {
                    val t0 = SystemClock.uptimeMillis()
                    val res = s().capture(if (a.getOrNull(1) == "hide") CaptureMode.HIDE_OVERLAY else CaptureMode.AUTO)
                    val ms = SystemClock.uptimeMillis() - t0
                    (res as? DirectResult.Ok)?.value?.let { f -> f.bitmap.recycle(); "${f.method}:${ms}ms" } ?: r(res)
                }
                "$out hiddenMs=${DirectControl.diagnostics().lastOverlayHiddenMillis}"
            }
            "mode" -> {
                val m = OverlayMode.valueOf(a.getOrElse(1) { "capsule" }.uppercase())
                DirectControl.setOverlayMode(m)
                "mode=$m"
            }
            "launchown" -> r(s().launchApp(ctx.packageName)) + " (expect REFUSED DeniedPackage TAPIR_OWN)"
            "home" -> if (a.getOrNull(1) == "confirm") r(s().home()) else "needs 'home confirm' (acts outside the dummy)"
            "recents" -> if (a.getOrNull(1) == "confirm") r(s().recents()) else "needs 'recents confirm' (acts outside the dummy)"
            "launch" -> if (a.getOrNull(2) == "confirm") r(s().launchApp(a[1])) else "needs 'launch <pkg> confirm' (acts outside the dummy)"
            "pause" -> { s().pause(); "phase=${DirectControl.state.value.session}" }
            "resume" -> "${r(s().resume())} phase=${DirectControl.state.value.session}"
            "diag" -> "${DirectControl.diagnostics()}"
            "close" -> { session?.close(); session = null; "closed; lastStop=${DirectControl.state.value.lastStop}" }
            // Optional supervised step: the process dies mid-session; the system rebinds the service.
            "crash" -> if (a.getOrNull(1) == "confirm") { Process.killProcess(Process.myPid()); "unreachable" } else "needs 'crash confirm'"
            else -> "unknown command"
        }
    }

    /** Fractions of marker colours, sampled on a grid: dummy label (yellow), lab panel (magenta), border (orange). */
    private fun describe(b: Bitmap): String {
        var n = 0
        var yellow = 0
        var magenta = 0
        var orangeEdge = 0
        var edge = 0
        var black = 0
        for (y in 0 until b.height step 8) for (x in 0 until b.width step 8) {
            val px = b.getPixel(x, y)
            val r = Color.red(px); val g = Color.green(px); val bl = Color.blue(px)
            n++
            if (r > 230 && g in 190..235 && bl < 40) yellow++
            if (r > 230 && g < 40 && bl > 230) magenta++
            if (r + g + bl < 30) black++
            val atEdge = x < 16 || y < 16 || x >= b.width - 16 || y >= b.height - 16
            if (atEdge) {
                edge++
                if (r > 230 && g in 100..140 && bl < 30) orangeEdge++
            }
        }
        return "size=${b.width}x${b.height} yellow=${pct(yellow, n)} magenta(panel)=${pct(magenta, n)} " +
            "orangeEdge(border)=${pct(orangeEdge, edge)} black=${pct(black, n)}"
    }

    private fun pct(a: Int, b: Int) = if (b == 0) "-" else "%.1f%%".format(100.0 * a / b)
}
