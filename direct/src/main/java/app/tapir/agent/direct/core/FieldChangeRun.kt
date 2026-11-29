package app.tapir.agent.direct.core

import app.tapir.agent.direct.FieldChange
import app.tapir.agent.direct.FieldChangeOutcome
import app.tapir.agent.direct.FieldContent

/**
 * Edits the focused field in place: reads it, lets the caller's planner decide, writes the change
 * through set-text and set-selection, and checks the field afterwards. Pure over [Field] (node
 * actions on the device), so the rules are tested. The field's text stays here and in the
 * planner; nothing of it is returned.
 */
object FieldChangeRun {
    /** One focused field. */
    interface Field {
        val editable: Boolean
        val password: Boolean
        val supportsSetText: Boolean
        val supportsSetSelection: Boolean

        /** The current content (fresh from the field after [refresh]). */
        fun content(): FieldContent
        fun setText(text: String): Boolean
        fun setSelection(start: Int, end: Int): Boolean
        fun refresh()
    }

    /**
     * Refused: not editable (NotEditable), a password field (PasswordInsertUnsupported: masked
     * content is never edited), a text change without set-text or one the field refused or kept
     * (FieldRejectedText), a selection-only change without set-selection (ActionUnsupported).
     * [beforeWrite] runs once, just before the first write (the session's action bookkeeping);
     * a refusal from it is passed on.
     */
    fun run(field: Field, plan: (FieldContent) -> FieldChange?, beforeWrite: () -> Refusal? = { null }): DirectResult<FieldChangeOutcome> {
        if (!field.editable) return DirectResult.Refused(Refusal.NotEditable)
        if (field.password) return DirectResult.Refused(Refusal.PasswordInsertUnsupported)
        val before = field.content()
        val change = plan(before) ?: return DirectResult.Ok(FieldChangeOutcome(written = false))
        fun select() = field.supportsSetSelection && field.setSelection(change.selectionStart, change.selectionEnd)
        val target = change.text
        if (target == null) {
            if (!field.supportsSetSelection) return DirectResult.Refused(Refusal.ActionUnsupported)
            beforeWrite()?.let { return DirectResult.Refused(it) }
            if (!select()) return DirectResult.Failed(Failure.NODE_ACTION_FAILED, "the field did not take the selection")
            field.refresh()
            val now = field.content()
            val s = minOf(now.selectionStart, now.selectionEnd)
            val e = maxOf(now.selectionStart, now.selectionEnd)
            return DirectResult.Ok(FieldChangeOutcome(written = true, selectionPlaced = s == change.selectionStart && e == change.selectionEnd))
        }
        if (!field.supportsSetText) return DirectResult.Refused(Refusal.FieldRejectedText)
        beforeWrite()?.let { return DirectResult.Refused(it) }
        if (!field.setText(target)) return DirectResult.Refused(Refusal.FieldRejectedText)
        val placed = select()
        field.refresh()
        val now = field.content().text
        return when {
            now == target -> DirectResult.Ok(FieldChangeOutcome(written = true, selectionPlaced = placed))
            target != before.text && now == before.text -> DirectResult.Refused(Refusal.FieldRejectedText)
            else -> DirectResult.Ok(FieldChangeOutcome(written = true, exact = false, selectionPlaced = placed))
        }
    }
}
