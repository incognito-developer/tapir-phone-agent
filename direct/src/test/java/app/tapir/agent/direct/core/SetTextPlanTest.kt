package app.tapir.agent.direct.core

import app.tapir.agent.direct.TextMode
import kotlin.test.Test
import kotlin.test.assertEquals

class SetTextPlanTest {
    private fun plan(mode: TextMode, password: Boolean = false, empty: Boolean = false, current: String? = "hello", s: Int = 5, e: Int = 5, text: String = "!") =
        SetTextPlan.plan(mode, password, empty, current, s, e, text)

    @Test fun aPasswordFieldIsNeverWritten_emptyOrNot_insertOrReplace() {
        for (mode in TextMode.entries) {
            for (empty in listOf(true, false)) {
                assertEquals(DirectResult.Refused(Refusal.PasswordInsertUnsupported), plan(mode, password = true, empty = empty, current = if (empty) null else "•••"))
            }
        }
        // Clearing it is not done for the user either.
        assertEquals(DirectResult.Refused(Refusal.PasswordInsertUnsupported), plan(TextMode.REPLACE, password = true, text = ""))
    }

    @Test fun insertGoesAtTheSelectionAndReplaceTakesTheWholeField() {
        assertEquals(DirectResult.Ok(SetTextPlan.Write("hello!", 6)), plan(TextMode.INSERT))
        assertEquals(DirectResult.Ok(SetTextPlan.Write("h!o", 2)), plan(TextMode.INSERT, s = 4, e = 1))
        // An unknown cursor appends; a shown hint is not content.
        assertEquals(DirectResult.Ok(SetTextPlan.Write("hello!", 6)), plan(TextMode.INSERT, s = -1, e = -1))
        assertEquals(DirectResult.Ok(SetTextPlan.Write("!", 1)), plan(TextMode.INSERT, empty = true, current = "Search", s = 0, e = 0))
        assertEquals(DirectResult.Ok(SetTextPlan.Write("new", -1)), plan(TextMode.REPLACE, text = "new"))
    }
}
