package app.tapir.agent.hand.server

import android.view.KeyEvent

/** Which key events the hand injects (pure; see HandService.injectKey). */
internal object KeyRules {
    /** Null when [keyCode] with [action] may be injected, else why not. */
    fun problem(action: Int, keyCode: Int, maxKeyCode: Int): String? = when {
        action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP -> "action must be ACTION_DOWN or ACTION_UP"
        keyCode !in 1..maxKeyCode -> "bad keyCode $keyCode"
        keyCode in WHOLE_PHONE -> "power keys affect the whole phone and are not allowed"
        else -> null
    }

    private val WHOLE_PHONE = setOf(KeyEvent.KEYCODE_POWER, KeyEvent.KEYCODE_SLEEP, KeyEvent.KEYCODE_WAKEUP, KeyEvent.KEYCODE_SOFT_SLEEP)
}
