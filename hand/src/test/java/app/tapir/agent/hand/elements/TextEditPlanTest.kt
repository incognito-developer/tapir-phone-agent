package app.tapir.agent.hand.elements

import kotlin.test.Test
import kotlin.test.assertEquals

class TextEditPlanTest {
    @Test
    fun aPasswordFieldIsNeverWritten_emptyOrNot_insertOrReplace() {
        for (mode in TextMode.entries) {
            assertEquals(TextEdit.Plan.PasswordField, TextEdit.plan(mode, password = true, current = null, selectionStart = -1, selectionEnd = -1, text = "x"))
            assertEquals(TextEdit.Plan.PasswordField, TextEdit.plan(mode, password = true, current = "Password", selectionStart = 0, selectionEnd = 0, text = "x", showingHint = true))
            assertEquals(TextEdit.Plan.PasswordField, TextEdit.plan(mode, password = true, current = "•••", selectionStart = 3, selectionEnd = 3, text = "x"))
        }
        assertEquals(TextEdit.Plan.PasswordField, TextEdit.plan(TextMode.REPLACE, password = true, current = "•••", selectionStart = 3, selectionEnd = 3, text = ""))
    }

    @Test
    fun otherFieldsInsertAtTheCursorOrAreReplacedWhole() {
        assertEquals(TextEdit.Plan.Write("a한c", 2), TextEdit.plan(TextMode.INSERT, false, "abc", 1, 2, "한"))
        assertEquals(TextEdit.Plan.Write("한", 1), TextEdit.plan(TextMode.INSERT, false, "Search", 0, 0, "한", showingHint = true))
        assertEquals(TextEdit.Plan.Write("new", -1), TextEdit.plan(TextMode.REPLACE, false, "abc", 1, 1, "new"))
    }
}
