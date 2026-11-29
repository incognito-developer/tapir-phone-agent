package app.tapir.agent.core

import app.tapir.agent.direct.FieldChange
import app.tapir.agent.direct.FieldChangeOutcome
import app.tapir.agent.direct.FieldContent
import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.core.Failure
import app.tapir.agent.direct.core.Refusal
import app.tapir.agent.hand.elements.EditOutcome
import app.tapir.agent.hand.elements.EditResult
import app.tapir.agent.hand.elements.FieldEdit
import app.tapir.agent.hand.elements.FieldEdits

/**
 * Direct control's side of one edit of the focused field: the planner the module runs on the
 * field's content (the same [FieldEdits] the hand runs for the virtual screen), and the module's
 * answer turned into the same [EditOutcome] the hand gives, so both modes report alike. The
 * field's content is seen only inside [plan] and kept nowhere. Pure; unit-tested.
 */
internal class DirectFieldEdit(private val edit: FieldEdit) {
    /** What the planner decided (set on the module's worker thread, read after the call returns). */
    @Volatile
    private var planned: FieldEdits.Plan? = null

    /** For DirectSession.editFocusedText. */
    fun plan(content: FieldContent): FieldChange? {
        val p = FieldEdits.plan(FieldEdits.Field(content.text, content.selectionStart, content.selectionEnd), edit)
        planned = p
        return (p as? FieldEdits.Plan.Write)?.let { FieldChange(it.text, it.selectionStart, it.selectionEnd) }
    }

    /**
     * As the hand's ScreenReader.editText: a selection the field does not report back is
     * DONE_UNVERIFIED, a text the field altered CHANGED_BY_FIELD, a cursor it did not take
     * cursorPlaced = false; a cursor-only change in a field without set-selection is
     * SELECTION_UNSUPPORTED, one the field refused is FieldRejectedText. Refusals pass on.
     */
    fun outcome(r: DirectResult<FieldChangeOutcome>): ActionResult<EditOutcome> {
        val p = planned
        val selectionOnly = p is FieldEdits.Plan.Write && p.text == null
        return when (r) {
            is DirectResult.Ok -> when (p) {
                null -> ActionResult.NotDone(ActionProblem.Failed)
                is FieldEdits.Plan.Stop -> ActionResult.Done(p.outcome)
                is FieldEdits.Plan.Write -> {
                    val o = r.value
                    ActionResult.Done(
                        when {
                            !o.written -> p.outcome
                            selectionOnly -> p.outcome.copy(result = if (o.selectionPlaced) EditResult.DONE else EditResult.DONE_UNVERIFIED)
                            else -> p.outcome.copy(
                                result = if (o.exact) p.outcome.result else EditResult.CHANGED_BY_FIELD,
                                cursorPlaced = o.selectionPlaced,
                            )
                        },
                    )
                }
            }
            is DirectResult.Refused ->
                if (selectionOnly && r.refusal == Refusal.ActionUnsupported) {
                    ActionResult.Done(EditOutcome(EditResult.SELECTION_UNSUPPORTED, fieldEmpty = (p as FieldEdits.Plan.Write).outcome.fieldEmpty))
                } else {
                    ActionResult.NotDone(problemFor(r.refusal))
                }
            is DirectResult.Failed ->
                if (selectionOnly && r.failure == Failure.NODE_ACTION_FAILED) {
                    ActionResult.NotDone(ActionProblem.FieldRejectedText)
                } else {
                    ActionResult.NotDone(problemFor(r.failure))
                }
        }
    }
}
