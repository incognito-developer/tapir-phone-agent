package app.tapir.agent.brain

import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UserLanguageTest {
    @Test
    fun theLocaleIsNamedInEnglishWithItsRegion() {
        assertEquals("Korean (South Korea)", UserLanguage.name(Locale.KOREA))
        assertEquals("English (United States)", UserLanguage.name(Locale.US))
        assertEquals("Korean", UserLanguage.name(Locale.KOREAN))
    }

    @Test
    fun noLanguageGivesNoName() {
        assertNull(UserLanguage.name(null))
        assertNull(UserLanguage.name(Locale.ROOT))
        assertNull(UserLanguage.name(Locale.forLanguageTag("und")))
    }
}
