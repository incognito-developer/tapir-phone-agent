package app.tapir.agent.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TermsConsentTest {
    @Test
    fun theScreenIsDueOnlyWhileTheAgreedVersionIsOlder() {
        assertEquals(2, TermsConsent.TERMS_VERSION)
        assertTrue(TermsConsent.needsConsent(0, 1), "never agreed")
        assertTrue(TermsConsent.needsConsent(1, 2), "the terms changed")
        assertFalse(TermsConsent.needsConsent(1, 1), "an update that keeps the terms asks nothing")
        assertFalse(TermsConsent.needsConsent(3, 2), "a newer agreement (after a downgrade) stands")
    }

    @Test
    fun theLeadSaysFirstTimeOrChanged() {
        assertEquals(TermsConsent.Lead.FIRST_TIME, TermsConsent.leadFor(0))
        assertEquals(TermsConsent.Lead.CHANGED, TermsConsent.leadFor(1))
        assertEquals(TermsConsent.Lead.FIRST_TIME, TermsConsent(MemoryVersionStore()).lead)
        val changed = TermsConsent(MemoryVersionStore(1), current = 2)
        assertEquals(TermsConsent.Lead.CHANGED, changed.lead)
        assertFalse(changed.accepted.value)
    }

    @Test
    fun notAgreeingStoresNothing_andItIsAskedAgain() {
        val store = MemoryVersionStore()
        val first = TermsConsent(store)
        assertFalse(first.accepted.value)
        assertEquals(0, first.agreedVersion)
        // "Don't agree" closes the app without touching the consent: nothing is written.
        assertNull(store.value)
        assertFalse(TermsConsent(store).accepted.value, "the next launch asks again")
    }

    @Test
    fun agreeingStoresTheCurrentVersion() {
        val store = MemoryVersionStore()
        val consent = TermsConsent(store)
        consent.accept()
        assertEquals(TermsConsent.TERMS_VERSION, store.value)
        assertTrue(consent.accepted.value)
        assertTrue(TermsConsent(store).accepted.value, "not asked again at the next launch")
        // Raised terms: asked again, and the new version is what gets stored.
        val raised = TermsConsent(store, current = TermsConsent.TERMS_VERSION + 1)
        assertFalse(raised.accepted.value)
        raised.accept()
        assertEquals(TermsConsent.TERMS_VERSION + 1, store.value)
    }

    @Test
    fun aBrokenStoredValueCountsAsNeverAgreed() {
        assertFalse(TermsConsent(MemoryVersionStore(-4)).accepted.value)
        assertEquals(TermsConsent.Lead.FIRST_TIME, TermsConsent(MemoryVersionStore(-4)).lead)
    }
}
