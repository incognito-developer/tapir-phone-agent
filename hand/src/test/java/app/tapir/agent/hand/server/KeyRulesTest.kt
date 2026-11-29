package app.tapir.agent.hand.server

import android.view.KeyEvent
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class KeyRulesTest {
    private val max = 300

    @Test
    fun enterAndBackArePressedAndReleasedButPowerKeysNever() {
        for (code in listOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BACK)) {
            assertNull(KeyRules.problem(KeyEvent.ACTION_DOWN, code, max))
            assertNull(KeyRules.problem(KeyEvent.ACTION_UP, code, max))
        }
        for (code in listOf(KeyEvent.KEYCODE_POWER, KeyEvent.KEYCODE_SLEEP, KeyEvent.KEYCODE_WAKEUP, KeyEvent.KEYCODE_SOFT_SLEEP)) {
            assertNotNull(KeyRules.problem(KeyEvent.ACTION_DOWN, code, max))
        }
        assertNotNull(KeyRules.problem(KeyEvent.ACTION_MULTIPLE, KeyEvent.KEYCODE_ENTER, max))
        assertNotNull(KeyRules.problem(KeyEvent.ACTION_DOWN, 0, max))
        assertNotNull(KeyRules.problem(KeyEvent.ACTION_DOWN, max + 1, max))
    }
}
