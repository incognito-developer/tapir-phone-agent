package app.tapir.agent.lab.hand

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/**
 * Harmless target for automated tests on the virtual display (started there by the hand via
 * launchHostActivity). Fixed layout as fractions of the window height:
 *   0-10 %  label            10-40 % counter button (tap -> +1, long-press -> +10)
 *   40-50 % text field       50-60 % password field      60-100 % list of 100 rows
 * What it observes is logged with tag TapirDummy so tests can check results in logcat, including
 * which display it is on (so a move to the main display would be visible). Entered text is never
 * logged: only its length and which of the lab's known test strings it equals, if any.
 * Its window title is [TEST_TITLE], which the lab registers as the hand's readable test window.
 */
class DummyActivity : Activity() {
    private var counter = 0
    private lateinit var label: TextView
    private lateinit var button: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = TEST_TITLE
        label = TextView(this).apply {
            textSize = 18f
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(255, 214, 0))
            setTextColor(Color.BLACK)
        }
        button = Button(this).apply {
            textSize = 28f
            isAllCaps = false
            setOnClickListener {
                counter++
                text = "counter: $counter"
                setBackgroundColor(if (counter % 2 == 0) Color.rgb(0, 120, 215) else Color.rgb(220, 60, 60))
                Log.i(TAG, "counter=$counter")
            }
            setOnLongClickListener {
                counter += 10
                text = "counter: $counter"
                Log.i(TAG, "longpress counter=$counter")
                true
            }
            text = "counter: 0"
            setBackgroundColor(Color.rgb(0, 120, 215))
            setTextColor(Color.WHITE)
        }
        val field = EditText(this).apply {
            hint = "test text field"
            setSingleLine()
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) =
                    Log.i(TAG, "text len=${s?.length ?: 0} known=${knownName(s?.toString())}").let { }
            })
        }
        val password = EditText(this).apply {
            hint = "test password"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = Log.i(TAG, "password len=${s?.length ?: 0}").let { }
            })
        }
        val list = ListView(this).apply {
            adapter = ArrayAdapter(this@DummyActivity, android.R.layout.simple_list_item_1, (1..100).map { "test row $it" })
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView?, state: Int) {
                    if (state == AbsListView.OnScrollListener.SCROLL_STATE_IDLE) Log.i(TAG, "firstVisible=$firstVisiblePosition")
                }
                override fun onScroll(view: AbsListView?, first: Int, visible: Int, total: Int) {}
            })
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            addView(label, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(button, LinearLayout.LayoutParams(-1, 0, 3f))
            addView(field, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(password, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(list, LinearLayout.LayoutParams(-1, 0, 4f))
        })
        updateLabel()
        Log.i(TAG, "created display=${display?.displayId}")
    }

    private fun updateLabel() {
        label.text = "TAPIR TEST DUMMY — display ${display?.displayId}"
    }

    override fun onResume() {
        super.onResume()
        updateLabel()
        Log.i(TAG, "resumed display=${display?.displayId}")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateLabel()
        Log.i(TAG, "configuration changed display=${display?.displayId}")
    }

    override fun onDestroy() {
        Log.i(TAG, "destroyed display=${display?.displayId}")
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TapirDummy"
        const val TEST_TITLE = "TAPIR TEST DUMMY"

        /** Test strings the lab types; logs say which one a field holds, never the text itself. */
        val KNOWN_TEXTS = mapOf(
            "tapir test 123" to "ascii",
            "한글 테스트" to "korean",
            "😀👍" to "emoji",
            "한글" to "korean-short",
            "한글😀" to "korean+emoji",
        )

        fun knownName(s: String?): String = when {
            s.isNullOrEmpty() -> "empty"
            else -> KNOWN_TEXTS[s] ?: "other"
        }
    }
}
