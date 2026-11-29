package app.tapir.agent.lab.hand

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewTreeObserver
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import app.tapir.agent.hand.client.HandConnection
import app.tapir.agent.hand.client.HandState
import app.tapir.agent.hand.screen.VirtualScreen
import app.tapir.agent.hand.screen.VirtualScreenView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Test host UI: status, buttons (each a LabController command), a banner, and the live view.
 * Commands can also be sent while this activity is in the background, see LabCommandProvider.
 */
class LabActivity : Activity() {
    private val scope: CoroutineScope = MainScope()
    private lateinit var status: TextView
    private lateinit var result: TextView
    private lateinit var banner: TextView
    private lateinit var view: VirtualScreenView
    private var aliveJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply { textSize = 12f }
        result = TextView(this).apply { textSize = 12f; maxLines = 4 }
        banner = TextView(this).apply {
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.rgb(255, 214, 0))
            setPadding(16, 12, 16, 12)
        }
        view = VirtualScreenView(this).apply {
            setBackgroundColor(Color.DKGRAY)
            onAgentTouchListener = VirtualScreenView.OnAgentTouchListener { _, _, x, y ->
                LabController.agentTouches++
                Log.i(LabController.TAG, "agent touch at view (%.0f, %.0f)".format(x, y))
            }
            onUserTouchListener = VirtualScreenView.OnUserTouchListener { e, forwarded ->
                if (e.actionMasked == MotionEvent.ACTION_DOWN) Log.i(LabController.TAG, "user touch down, forwarded=$forwarded")
            }
        }
        view.viewTreeObserver.addOnDrawListener(ViewTreeObserver.OnDrawListener { LabController.viewDrawCount++ })

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        LabController.commands.forEach { cmd ->
            buttons.addView(Button(this).apply {
                text = cmd
                isAllCaps = false
                setOnClickListener { scope.launch { LabController.run(this@LabActivity, cmd) } }
            })
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(result, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(HorizontalScrollView(this@LabActivity).apply { addView(buttons) })
            addView(banner, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(view, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        })

        scope.launch {
            HandConnection.state.collect { s ->
                status.text = when (s) {
                    is HandState.Connected -> "hand: CONNECTED pid=${s.pid} sdk=${s.sdkInt}"
                    is HandState.Starting -> "hand: STARTING"
                    is HandState.Disconnected -> "hand: DISCONNECTED (${s.reason ?: "never started"})"
                }
                Log.i(LabController.TAG, "STATE ${status.text}")
            }
        }
        scope.launch { LabController.lastResult.collect { result.text = it } }
        scope.launch { LabController.forwarding.collect { view.isTouchForwardingEnabled = it } }
        scope.launch { LabController.screen.collect { show(it) } }
    }

    private fun show(s: VirtualScreen?) {
        aliveJob?.cancel()
        view.screen = s
        updateBanner(s)
        if (s != null) aliveJob = scope.launch { s.alive.collect { updateBanner(s) } }
    }

    /** Plain label so nobody mistakes the mirrored picture for the phone's own screen. */
    private fun updateBanner(s: VirtualScreen?) {
        banner.text = if (s != null && s.alive.value) {
            "VIRTUAL DISPLAY ${s.displayId} — test view, not your real screen"
        } else {
            "No virtual display — nothing of the lab is running off-screen"
        }
    }

    override fun onDestroy() {
        view.screen = null
        scope.cancel()
        super.onDestroy()
    }
}
