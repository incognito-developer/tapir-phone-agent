package app.tapir.agent.brain

import app.tapir.agent.core.ActionProblem
import app.tapir.agent.core.ActionResult
import app.tapir.agent.hand.elements.CursorTo
import app.tapir.agent.hand.elements.EditOutcome
import app.tapir.agent.hand.elements.EditResult
import app.tapir.agent.hand.elements.FieldEdit
import app.tapir.agent.pilot.CursorTarget
import app.tapir.agent.pilot.DeviceResult
import app.tapir.agent.pilot.Occurrence
import app.tapir.agent.pilot.TextEditRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TextEditingTest {
    private val replace = TextEditRequest.Replace("Seoul", "Busan", Occurrence.Only)

    private fun text(request: TextEditRequest, o: EditOutcome): String = when (val r = TextEditing.result(request, ActionResult.Done(o))) {
        is DeviceResult.Noted -> r.note
        is DeviceResult.Failed -> r.reason
        else -> throw AssertionError("unexpected $r")
    }

    @Test
    fun requestsBecomeTheSurfacesEdits() {
        assertEquals(FieldEdit.Replace("a", "", FieldEdit.Replace.ONLY), TextEditing.fieldEdit(TextEditRequest.Replace("a", "", Occurrence.Only)))
        assertEquals(FieldEdit.Replace("a", "b", FieldEdit.Replace.ALL), TextEditing.fieldEdit(TextEditRequest.Replace("a", "b", Occurrence.All)))
        assertEquals(FieldEdit.Replace("a", "b", 3), TextEditing.fieldEdit(TextEditRequest.Replace("a", "b", Occurrence.Nth(3))))
        assertEquals(FieldEdit.SelectAll, TextEditing.fieldEdit(TextEditRequest.SelectAll))
        assertEquals(FieldEdit.MoveCursor(CursorTo.START), TextEditing.fieldEdit(TextEditRequest.MoveCursor(CursorTarget.START, 9)))
        assertEquals(FieldEdit.MoveCursor(CursorTo.RIGHT, 4), TextEditing.fieldEdit(TextEditRequest.MoveCursor(CursorTarget.RIGHT, 4)))
        assertEquals(FieldEdit.Delete(2), TextEditing.fieldEdit(TextEditRequest.Delete(2)))
    }

    @Test
    fun doneSaysWhatWasDone() {
        assertEquals("replaced 1 match of find", text(replace, EditOutcome(EditResult.DONE, matches = 1)))
        assertEquals("deleted 3 matches of find", text(TextEditRequest.Replace("x", "", Occurrence.All), EditOutcome(EditResult.DONE, matches = 3)))
        assertTrue(TextEditing.LOOSE in text(replace, EditOutcome(EditResult.DONE, matches = 1, looseMatch = true)))
        assertTrue(TextEditing.CURSOR_NOT_PLACED in text(replace, EditOutcome(EditResult.DONE, matches = 1, cursorPlaced = false)))
        assertEquals(TextEditing.SELECTED_ALL, text(TextEditRequest.SelectAll, EditOutcome(EditResult.DONE)))
        assertEquals(TextEditing.SELECT_ALL_UNVERIFIED, text(TextEditRequest.SelectAll, EditOutcome(EditResult.DONE_UNVERIFIED)))
        assertEquals("moved the cursor 1 character left", text(TextEditRequest.MoveCursor(CursorTarget.LEFT, 1), EditOutcome(EditResult.DONE)))
        assertEquals(
            "moved the cursor 5 characters right (it stopped at the end of the text)",
            text(TextEditRequest.MoveCursor(CursorTarget.RIGHT, 5), EditOutcome(EditResult.DONE, clipped = true)),
        )
        assertEquals("moved the cursor to the end of the text", text(TextEditRequest.MoveCursor(CursorTarget.END, 1), EditOutcome(EditResult.DONE)))
        assertEquals("deleted 2 characters before the cursor", text(TextEditRequest.Delete(2), EditOutcome(EditResult.DONE)))
        assertEquals("deleted the selected text", text(TextEditRequest.Delete(2), EditOutcome(EditResult.DONE, selection = true)))
        assertTrue("fewer than 9" in text(TextEditRequest.Delete(9), EditOutcome(EditResult.DONE, clipped = true)))
        assertEquals(TextEditing.CHANGED_BY_FIELD, text(replace, EditOutcome(EditResult.CHANGED_BY_FIELD, matches = 1)))
        // Every success is a note on "done", not a failure.
        assertIs<DeviceResult.Noted>(TextEditing.result(replace, ActionResult.Done(EditOutcome(EditResult.DONE, matches = 1))))
    }

    @Test
    fun nothingChangedIsAFailureThatSaysWhatToDo() {
        val ambiguous = TextEditing.result(replace, ActionResult.Done(EditOutcome(EditResult.AMBIGUOUS, matches = 3)))
        assertEquals(
            DeviceResult.Failed(
                "Nothing changed: find occurs 3 times in the field. Make find longer so that it matches one place only, " +
                    "or send occurrence (a number from 1 to 3, or \"all\").",
            ),
            ambiguous,
        )
        assertEquals(
            "Nothing changed: find occurs only 2 times in the field, so there is no occurrence 5.",
            text(TextEditRequest.Replace("a", "b", Occurrence.Nth(5)), EditOutcome(EditResult.NO_SUCH_OCCURRENCE, matches = 2)),
        )
        assertTrue("once in the field" in text(TextEditRequest.Replace("a", "b", Occurrence.Nth(2)), EditOutcome(EditResult.NO_SUCH_OCCURRENCE, matches = 1)))
        assertEquals(TextEditing.NOT_FOUND, text(replace, EditOutcome(EditResult.NOT_FOUND)))
        assertEquals(TextEditing.NOT_FOUND_EMPTY, text(replace, EditOutcome(EditResult.NOT_FOUND, fieldEmpty = true)))
        assertEquals(TextEditing.NOTHING_TO_DELETE, text(TextEditRequest.Delete(1), EditOutcome(EditResult.NOTHING_TO_DELETE)))
        assertEquals(TextEditing.CURSOR_UNKNOWN, text(TextEditRequest.Delete(1), EditOutcome(EditResult.CURSOR_UNKNOWN)))
        assertEquals(TextEditing.SELECTION_UNSUPPORTED, text(TextEditRequest.SelectAll, EditOutcome(EditResult.SELECTION_UNSUPPORTED)))
        // A fast path that cannot work points elsewhere: not found → the cursor tools, unreadable text → replace.
        assertTrue("delete_text and type_text" in TextEditing.NOT_FOUND)
        assertTrue("type_text with replace" in TextEditing.NOT_FOUND_EMPTY)
    }

    @Test
    fun refusalsAreExplainedPerKindOfEdit() {
        assertEquals(DeviceResult.Failed(TextEditing.EDIT_REFUSED), TextEditing.result(replace, ActionResult.NotDone(ActionProblem.FieldRejectedText)))
        assertEquals(
            DeviceResult.Failed(TextEditing.SELECTION_REFUSED),
            TextEditing.result(TextEditRequest.MoveCursor(CursorTarget.LEFT, 1), ActionResult.NotDone(ActionProblem.FieldRejectedText)),
        )
        assertEquals(
            DeviceResult.SecretField(PilotDevice.PASSWORD_FIELD),
            TextEditing.result(TextEditRequest.Delete(1), ActionResult.NotDone(ActionProblem.PasswordInsertUnsupported)),
        )
        assertEquals(DeviceResult.UserInControl, TextEditing.result(replace, ActionResult.NotDone(ActionProblem.UserInControl)))
        assertEquals(DeviceResult.ScreenGone, TextEditing.result(replace, ActionResult.NotDone(ActionProblem.ScreenGone)))
        assertTrue("Tap the field first" in (TextEditing.result(replace, ActionResult.NotDone(ActionProblem.NoFocusedField)) as DeviceResult.Failed).reason)
        assertTrue("Do not tap the keyboard's keys" in TextEditing.EDIT_REFUSED)
    }

    /** No result ever carries text: not the model's find or replacement, and the field's text never arrives here. */
    @Test
    fun noResultContainsText() {
        val find = "Seoulfindword"
        val with = "Busanwithword"
        val requests = listOf(
            TextEditRequest.Replace(find, with, Occurrence.Only),
            TextEditRequest.Replace(find, "", Occurrence.Nth(2)),
            TextEditRequest.Replace(find, with, Occurrence.All),
            TextEditRequest.SelectAll,
            TextEditRequest.MoveCursor(CursorTarget.LEFT, 2),
            TextEditRequest.MoveCursor(CursorTarget.START, 1),
            TextEditRequest.Delete(3),
        )
        val outcomes = EditResult.entries.flatMap { r ->
            listOf(
                EditOutcome(r, matches = 2),
                EditOutcome(r, matches = 1, looseMatch = true, clipped = true, cursorPlaced = false, fieldEmpty = true, selection = true),
            )
        }
        val problems = listOf(
            ActionProblem.FieldRejectedText, ActionProblem.ActionUnsupported, ActionProblem.NotEditable, ActionProblem.NoFocusedField,
            ActionProblem.PasswordInsertUnsupported, ActionProblem.ScreenReadingBusy, ActionProblem.UnknownScreen,
        )
        for (q in requests) {
            val results = outcomes.map { TextEditing.result(q, ActionResult.Done(it)) } + problems.map { TextEditing.result(q, ActionResult.NotDone(it)) }
            for (r in results) {
                val s = when (r) {
                    is DeviceResult.Noted -> r.note
                    is DeviceResult.Failed -> r.reason
                    else -> r.toString()
                }
                assertFalse("findword" in s || "withword" in s, "$q -> $s")
                assertTrue(s.isNotBlank())
            }
        }
    }
}
