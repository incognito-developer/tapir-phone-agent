package app.tapir.agent.overlay

import app.tapir.agent.direct.PanelRoom
import kotlin.test.Test
import kotlin.test.assertEquals

class PanelHeightTest {
    // 1080x2340 at 2.625x: a 16 dp margin is 42 px; bars 110 px at the top, 126 at the bottom.
    private val portrait = PanelRoom(screenHeight = 2340, topInset = 110, bottomInset = 126, keyboardTop = null, margin = 42)

    @Test
    fun portraitIsAtMostFortyFivePercentOfTheScreen() {
        assertEquals(1053, PanelHeight.limit(portrait, landscape = false, answerHeight = 400))
        // However large the answer view, not more in portrait.
        assertEquals(1053, PanelHeight.limit(portrait, landscape = false, answerHeight = 1400))
    }

    @Test
    fun withAKeyboardUpItNeverReachesOverIt() {
        // The logcat's keyboard top: 1314. Room above it: 1314 - 42 - 110 = 1162 > 1053.
        assertEquals(1053, PanelHeight.limit(portrait.copy(keyboardTop = 1314), landscape = false, answerHeight = 400))
        // A tall keyboard leaves less: the room wins.
        assertEquals(1000 - 42 - 110, PanelHeight.limit(portrait.copy(keyboardTop = 1000), landscape = false, answerHeight = 400))
        assertEquals(0, PanelHeight.limit(portrait.copy(keyboardTop = 100), landscape = false, answerHeight = 400))
    }

    @Test
    fun landscapeIsThirtyPercentOrWhatTheAnswerNeedsWithinTheRoom() {
        val landscape = PanelRoom(screenHeight = 1080, topInset = 0, bottomInset = 0, keyboardTop = null, margin = 42)
        assertEquals(324, PanelHeight.limit(landscape, landscape = true, answerHeight = 200))
        assertEquals(480, PanelHeight.limit(landscape, landscape = true, answerHeight = 480))
        // Never past the keyboard, even for the answer view.
        assertEquals(600 - 42, PanelHeight.limit(landscape.copy(keyboardTop = 600), landscape = true, answerHeight = 700))
    }

    @Test
    fun theCompactAccessQuestionFitsInLandscape() {
        // Estimated at 2.625x, font scale 1.0 (1.3): handle 22 dp, two lines of question 50 (65),
        // one row of buttons 56 (two rows 112), status row 40, input 44, padding 14: 226 dp = 593 px
        // (633), with two rows 740 px (780). All of it is the answer view, so all of it is allowed.
        val landscape = PanelRoom(screenHeight = 1080, topInset = 0, bottomInset = 0, keyboardTop = null, margin = 42)
        for (answer in listOf(593, 633, 740, 780)) {
            assertEquals(answer, PanelHeight.limit(landscape, landscape = true, answerHeight = answer))
        }
    }

    @Test
    fun theBottomBarCountsWhenNoKeyboardIsUp() {
        val short = PanelRoom(screenHeight = 1000, topInset = 100, bottomInset = 500, keyboardTop = null, margin = 50)
        assertEquals(350, PanelHeight.limit(short, landscape = false, answerHeight = 0))
    }
}
