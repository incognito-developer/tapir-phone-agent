package app.tapir.agent.lab.direct

import android.content.Context
import android.graphics.Color
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import app.tapir.agent.direct.DirectOverlayContent
import app.tapir.agent.direct.OverlayMode
import app.tapir.agent.direct.PanelController
import app.tapir.agent.direct.PlainOverlay
import androidx.lifecycle.findViewTreeLifecycleOwner
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Plain-View stand-in for the designer's Compose panel. Solid magenta background so a capture
 * check can tell whether the panel leaked into a frame (LabController "capture").
 */
object LabOverlay : DirectOverlayContent {
    val PANEL_COLOR = Color.rgb(255, 0, 255)

    @Volatile var messagesSent = 0
    @Volatile var lifecycleOwnerFound: String? = null

    override fun createPanel(context: Context, controller: PanelController): View {
        val scope = MainScope()
        val status = TextView(context).apply {
            text = "Tapir lab · agent active"
            setTextColor(Color.WHITE)
            textSize = 14f
        }
        val log = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            maxLines = 3
        }
        val field = EditText(context).apply {
            hint = "message to agent (lab)"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEND
            minWidth = PlainOverlay.dp(context, 220)
        }
        val send = Button(context).apply {
            text = "Send"
            isAllCaps = false
        }
        fun sendMessage() {
            val n = field.text.length
            messagesSent++
            log.text = "sent message #$messagesSent ($n chars)"
            Log.i(LabController.TAG, "panel message sent chars=$n")
            field.text.clear()
        }
        send.setOnClickListener { sendMessage() }
        field.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEND) { sendMessage(); true } else false }
        val chatRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(field)
            addView(send)
        }
        val modes = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            for (m in OverlayMode.entries) addView(Button(context).apply {
                text = m.name.lowercase()
                isAllCaps = false
                setOnClickListener { controller.setMode(m) }
            })
        }
        // Drag handle: drags the panel (module clamps it to the screen).
        val handle = TextView(context).apply {
            text = "≡ drag"
            setTextColor(Color.WHITE)
            var lastX = 0f
            var lastY = 0f
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { lastX = e.rawX; lastY = e.rawY }
                    MotionEvent.ACTION_MOVE -> {
                        controller.moveBy((e.rawX - lastX).toInt(), (e.rawY - lastY).toInt())
                        lastX = e.rawX; lastY = e.rawY
                    }
                }
                true
            }
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            setBackgroundColor(PANEL_COLOR)
            val pad = PlainOverlay.dp(context, 10)
            setPadding(pad, pad, PlainOverlay.dp(context, 90), pad) // room for the stop control
            addView(handle)
            addView(status)
            addView(log)
            addView(chatRow)
            addView(modes)
        }
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                lifecycleOwnerFound = v.findViewTreeLifecycleOwner()?.lifecycle?.currentState?.name
            }
            override fun onViewDetachedFromWindow(v: View) = scope.cancel()
        })
        scope.launch {
            controller.state.collect { s ->
                val chat = s.mode == OverlayMode.CHAT
                log.visibility = if (chat) View.VISIBLE else View.GONE
                chatRow.visibility = if (chat) View.VISIBLE else View.GONE
                modes.visibility = if (chat) View.VISIBLE else View.GONE
                status.text = when {
                    s.pausedBecause != null -> "Tapir lab · paused (${s.pausedBecause})"
                    s.inputFocused -> "Tapir lab · typing"
                    else -> "Tapir lab · agent active · tap to chat"
                }
            }
        }
        status.setOnClickListener { controller.setMode(OverlayMode.CHAT) }
        return root
    }
}
