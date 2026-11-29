package app.tapir.agent.lab.direct

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.window.OnBackInvokedDispatcher

/**
 * The only screen automated direct-control checks act on. Clearly labelled; fixed layout as
 * fractions of the window height:
 *    0-8  label (yellow)             8-22  counter button (tap)
 *   22-30 long-press button          30-37 text field     37-44 password field
 *   44-50 filtered button (filterTouchesWhenObscured)     50-80 list of 100 rows
 *   80-100 bottom button (sits under Tapir's panel: gesture pass-through test)
 * Everything it observes is kept in [Counters] (read by LabController "dummy") and logged with
 * tag TapirDummy as counts and flags only.
 */
class DummyActivity : Activity() {
    object Counters {
        @Volatile var resumed = false
        @Volatile var taps = 0
        @Volatile var longPresses = 0
        @Volatile var filteredTaps = 0
        @Volatile var bottomTaps = 0
        @Volatile var backs = 0
        @Volatile var textLength = 0
        @Volatile var textMatchesKorean = false
        @Volatile var passwordLength = 0
        @Volatile var firstVisibleRow = 0
        @Volatile var lastDownFlags = 0
        @Volatile var downs = 0
        @Volatile var obscuredDowns = 0
        @Volatile var a11yFlaggedDowns = 0

        fun line() = "resumed=$resumed taps=$taps longPresses=$longPresses filteredTaps=$filteredTaps bottomTaps=$bottomTaps " +
            "backs=$backs textLength=$textLength textMatchesKorean=$textMatchesKorean passwordLength=$passwordLength " +
            "firstVisibleRow=$firstVisibleRow downs=$downs obscuredDowns=$obscuredDowns a11yFlaggedDowns=$a11yFlaggedDowns " +
            "lastDownFlags=0x${Integer.toHexString(lastDownFlags)}"
    }

    private var backCallback: Any? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = TITLE
        val label = TextView(this).apply {
            text = "TAPIR DIRECT TEST DUMMY — the agent may act only here"
            textSize = 16f
            gravity = Gravity.CENTER
            setBackgroundColor(LABEL_COLOR)
            setTextColor(Color.BLACK)
        }
        val counter = Button(this).apply {
            textSize = 24f
            isAllCaps = false
            text = "counter: 0"
            setOnClickListener {
                Counters.taps++
                text = "counter: ${Counters.taps}"
                Log.i(TAG, "tap taps=${Counters.taps}")
            }
        }
        val longButton = Button(this).apply {
            isAllCaps = false
            text = "long presses: 0"
            setOnLongClickListener {
                Counters.longPresses++
                text = "long presses: ${Counters.longPresses}"
                Log.i(TAG, "longPress n=${Counters.longPresses}")
                true
            }
        }
        val field = EditText(this).apply {
            hint = "test text field"
            setSingleLine()
            addTextChangedListener(watcher { s ->
                Counters.textLength = s.length
                Counters.textMatchesKorean = s.toString() == KOREAN_SAMPLE
                Log.i(TAG, "text length=${s.length} matchesKorean=${Counters.textMatchesKorean}")
            })
        }
        val password = EditText(this).apply {
            hint = "test password field"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            addTextChangedListener(watcher { s ->
                Counters.passwordLength = s.length
                Log.i(TAG, "password length=${s.length}")
            })
        }
        val filtered = Button(this).apply {
            isAllCaps = false
            text = "filtered taps: 0 (filterTouchesWhenObscured)"
            filterTouchesWhenObscured = true
            setOnClickListener {
                Counters.filteredTaps++
                text = "filtered taps: ${Counters.filteredTaps} (filterTouchesWhenObscured)"
            }
        }
        val list = ListView(this).apply {
            adapter = ArrayAdapter(this@DummyActivity, android.R.layout.simple_list_item_1, (1..100).map { "test row $it" })
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView?, state: Int) {
                    if (state == AbsListView.OnScrollListener.SCROLL_STATE_IDLE) {
                        Counters.firstVisibleRow = firstVisiblePosition
                        Log.i(TAG, "firstVisible=$firstVisiblePosition")
                    }
                }
                override fun onScroll(view: AbsListView?, first: Int, visible: Int, total: Int) {
                    Counters.firstVisibleRow = first
                }
            })
        }
        val bottom = Button(this).apply {
            isAllCaps = false
            textSize = 20f
            text = "bottom taps: 0 (under Tapir's panel)"
            setBackgroundColor(Color.rgb(0, 150, 80))
            setTextColor(Color.WHITE)
            setOnClickListener {
                Counters.bottomTaps++
                text = "bottom taps: ${Counters.bottomTaps} (under Tapir's panel)"
                Log.i(TAG, "bottom tap n=${Counters.bottomTaps}")
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            fitsSystemWindows = true
            addView(label, LinearLayout.LayoutParams(-1, 0, 8f))
            addView(counter, LinearLayout.LayoutParams(-1, 0, 14f))
            addView(longButton, LinearLayout.LayoutParams(-1, 0, 8f))
            addView(field, LinearLayout.LayoutParams(-1, 0, 7f))
            addView(password, LinearLayout.LayoutParams(-1, 0, 7f))
            addView(filtered, LinearLayout.LayoutParams(-1, 0, 6f))
            addView(list, LinearLayout.LayoutParams(-1, 0, 30f))
            addView(bottom, LinearLayout.LayoutParams(-1, 0, 20f))
        })
        if (Build.VERSION.SDK_INT >= 33) {
            val cb = android.window.OnBackInvokedCallback { countBack() }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
            backCallback = cb
        }
        Log.i(TAG, "created")
    }

    private fun countBack() {
        Counters.backs++
        Log.i(TAG, "back n=${Counters.backs}")
    }

    @Deprecated("API 31-32 path")
    override fun onBackPressed() = countBack() // stays open: back is counted, not acted on

    /** Records the flags of every touch-down this window receives (user or agent). */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            Counters.downs++
            Counters.lastDownFlags = ev.flags
            val obscured = ev.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
            if (obscured != 0) Counters.obscuredDowns++
            if (ev.flags and 0x800 != 0) Counters.a11yFlaggedDowns++
            Log.i(TAG, "down flags=0x${Integer.toHexString(ev.flags)} obscured=${obscured != 0}")
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onResume() {
        super.onResume()
        Counters.resumed = true
        Log.i(TAG, "resumed")
    }

    override fun onPause() {
        Counters.resumed = false
        Log.i(TAG, "paused")
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        Log.i(TAG, "windowFocus=$hasFocus")
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= 33) {
            (backCallback as? android.window.OnBackInvokedCallback)?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
        }
        Counters.resumed = false
        super.onDestroy()
    }

    private fun watcher(after: (Editable) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable) = after(s)
    }

    companion object {
        const val TAG = "TapirDummy"
        /** Window title = the lab's test target. */
        const val TITLE = "Tapir direct test dummy"
        val LABEL_COLOR = Color.rgb(255, 214, 0)
        const val KOREAN_SAMPLE = "안녕하세요 타피르 123 😀"
    }
}
