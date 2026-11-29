package app.tapir.agent.core

import app.tapir.agent.direct.FieldChangeOutcome
import app.tapir.agent.direct.FieldContent
import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.core.Failure
import app.tapir.agent.direct.core.Refusal
import app.tapir.agent.hand.elements.CursorTo
import app.tapir.agent.hand.elements.EditOutcome
import app.tapir.agent.hand.elements.EditResult
import app.tapir.agent.hand.elements.FieldEdit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Direct control's edits report what the hand's do, from the module's typed answers. */
class DirectFieldEditTest {
    private fun run(edit: FieldEdit, content: FieldContent, answer: (Boolean) -> DirectResult<FieldChangeOutcome>): ActionResult<EditOutcome> {
        val e = DirectFieldEdit(edit)
        val change = e.plan(content)
        return e.outcome(answer(change != null))
    }

    private fun ok(exact: Boolean = true, placed: Boolean = true) = DirectResult.Ok(FieldChangeOutcome(written = true, exact = exact, selectionPlaced = placed))

    @Test
    fun theSharedPlannerDecidesAndAStopWritesNothing() {
        val e = DirectFieldEdit(FieldEdit.Replace("cat", "dog"))
        assertNull(e.plan(FieldContent("cat cat", 0, 0)), "ambiguous: nothing to write")
        assertEquals(ActionResult.Done(EditOutcome(EditResult.AMBIGUOUS, matches = 2)), e.outcome(DirectResult.Ok(FieldChangeOutcome(written = false))))
        val w = DirectFieldEdit(FieldEdit.Replace("cat", "dog")).plan(FieldContent("a cat", 5, 5))!!
        assertEquals("a dog", w.text)
        assertEquals(5 to 5, w.selectionStart to w.selectionEnd)
    }

    @Test
    fun aTextChangeIsDoneChangedByTheFieldOrWithoutItsCursor() {
        val replace = FieldEdit.Replace("Seoul", "Busan")
        val field = FieldContent("to Seoul", 0, 0)
        assertEquals(EditOutcome(EditResult.DONE, matches = 1), run(replace, field) { ok() }.valueOrNull())
        assertEquals(EditOutcome(EditResult.CHANGED_BY_FIELD, matches = 1), run(replace, field) { ok(exact = false) }.valueOrNull())
        assertEquals(EditOutcome(EditResult.DONE, matches = 1, cursorPlaced = false), run(replace, field) { ok(placed = false) }.valueOrNull())
    }

    @Test
    fun aSelectionChangeIsUnverifiedWhenNotReportedAndUnsupportedWithoutSetSelection() {
        val field = FieldContent("hello", 2, 2)
        assertEquals(EditResult.DONE, run(FieldEdit.SelectAll, field) { ok() }.valueOrNull()!!.result)
        assertEquals(EditResult.DONE_UNVERIFIED, run(FieldEdit.MoveCursor(CursorTo.END), field) { ok(placed = false) }.valueOrNull()!!.result)
        assertEquals(
            EditOutcome(EditResult.SELECTION_UNSUPPORTED),
            run(FieldEdit.SelectAll, field) { DirectResult.Refused(Refusal.ActionUnsupported) }.valueOrNull(),
        )
        assertEquals(
            ActionProblem.FieldRejectedText,
            run(FieldEdit.SelectAll, field) { DirectResult.Failed(Failure.NODE_ACTION_FAILED, "x") }.problemOrNull(),
        )
    }

    @Test
    fun refusalsPassOn() {
        val field = FieldContent("hello", 5, 5)
        assertEquals(ActionProblem.FieldRejectedText, run(FieldEdit.Delete(1), field) { DirectResult.Refused(Refusal.FieldRejectedText) }.problemOrNull())
        assertEquals(ActionProblem.PasswordInsertUnsupported, run(FieldEdit.Delete(1), field) { DirectResult.Refused(Refusal.PasswordInsertUnsupported) }.problemOrNull())
        assertEquals(ActionProblem.NoFocusedField, run(FieldEdit.Delete(1), field) { DirectResult.Refused(Refusal.NoFocusedField) }.problemOrNull())
        // Refused before the planner ran (no field content seen at all).
        assertEquals(ActionProblem.NotEditable, DirectFieldEdit(FieldEdit.SelectAll).outcome(DirectResult.Refused(Refusal.NotEditable)).problemOrNull())
        assertEquals(ActionProblem.ActionFailed, run(FieldEdit.Delete(1), field) { DirectResult.Failed(Failure.NODE_ACTION_FAILED, "x") }.problemOrNull())
    }
}
