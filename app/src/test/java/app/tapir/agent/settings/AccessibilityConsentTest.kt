package app.tapir.agent.settings

import app.tapir.agent.settings.AccessibilityConsent.Then
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccessibilityConsentTest {
    @Test
    fun choosingDirectControlAsksFirst_andOnlyAgreeRecordsAnything() {
        val store = MemoryFlagStore()
        val c = AccessibilityConsent(store)
        assertFalse(c.agreed.value)
        assertFalse(c.request(Then.USE_DIRECT_CONTROL), "not done before agreeing")
        assertEquals(Then.USE_DIRECT_CONTROL, c.asking.value)

        // "Don't agree", Back or outside: nothing recorded, asked again next time.
        c.decline()
        assertNull(c.asking.value)
        assertNull(store.value)
        assertFalse(AccessibilityConsent(store).agreed.value)
        assertFalse(c.request(Then.OPEN_ACCESSIBILITY_SETTINGS))
        assertEquals(Then.OPEN_ACCESSIBILITY_SETTINGS, c.asking.value)

        assertEquals(Then.OPEN_ACCESSIBILITY_SETTINGS, c.agree(), "what the user was doing continues")
        assertTrue(c.agreed.value)
        assertNull(c.asking.value)
        assertEquals(true, store.value)
    }

    @Test
    fun onceAgreed_itIsKept_andNotAskedAgain() {
        val store = MemoryFlagStore()
        AccessibilityConsent(store).apply {
            request(Then.NOTHING)
            agree()
        }
        val again = AccessibilityConsent(store)
        assertTrue(again.agreed.value)
        assertTrue(again.request(Then.USE_DIRECT_CONTROL))
        assertTrue(again.request(Then.OPEN_ACCESSIBILITY_SETTINGS))
        assertNull(again.asking.value)
    }

    @Test
    fun anInstallThatHadTheServiceOnBeforeTheDisclosureIsAskedAtTheNextAttempt() {
        val c = AccessibilityConsent(MemoryFlagStore())
        assertFalse(c.request(Then.NOTHING))
        assertEquals(Then.NOTHING, c.asking.value)
        assertEquals(Then.NOTHING, c.agree())
        assertTrue(c.agreed.value)
    }
}
