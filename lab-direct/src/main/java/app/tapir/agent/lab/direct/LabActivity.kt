package app.tapir.agent.lab.direct

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.tapir.agent.direct.DirectControl
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Lab UI: state, buttons (each a LabController command), last result. This window is on the deny
 * list (own package, not the test target), so the agent can never act on it; act commands first
 * bring up DummyActivity.
 */
class LabActivity : Activity() {
    private val scope = MainScope()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val banner = TextView(this).apply {
            text = "TAPIR DIRECT LAB — direct control acts on the REAL screen. Automated checks act only on the test dummy."
            setTypeface(typeface, Typeface.BOLD)
            setBackgroundColor(Color.rgb(255, 214, 0))
            setTextColor(Color.BLACK)
            setPadding(16, 12, 16, 12)
        }
        val status = TextView(this).apply { textSize = 12f }
        val result = TextView(this).apply { textSize = 12f; maxLines = 12 }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        LabController.commands.chunked(3).forEach { row ->
            buttons.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                row.forEach { cmd ->
                    addView(Button(this@LabActivity).apply {
                        text = cmd
                        isAllCaps = false
                        setOnClickListener { scope.launch { LabController.run(this@LabActivity, cmd) } }
                    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                }
            })
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(banner, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(result, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(ScrollView(this@LabActivity).apply { addView(buttons) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        })
        scope.launch {
            combine(DirectControl.state, DirectControl.overlay) { s, o -> "service: enabled=${s.enabledInSettings} connected=${s.connected}\nsession: ${s.session} lastStop=${s.lastStop}\noverlay: $o" }
                .collect { status.text = it }
        }
        scope.launch { LabController.lastResult.collect { result.text = it } }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
