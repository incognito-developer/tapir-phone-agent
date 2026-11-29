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

/**
 * The pilot's text edits on the surfaces' [FieldEdit], and what they came to as short English
 * sentences for the model. The sentences say done, not found, how many matches, not supported
 * here or refused; they never contain the field's text (there is none to put in: only counts and
 * flags come back) nor the model's own find and replacement. Pure; unit-tested.
 */
internal object TextEditing {
    fun fieldEdit(r: TextEditRequest): FieldEdit = when (r) {
        is TextEditRequest.Replace -> FieldEdit.Replace(
            r.find,
            r.replaceWith,
            when (val o = r.occurrence) {
                Occurrence.Only -> FieldEdit.Replace.ONLY
                Occurrence.All -> FieldEdit.Replace.ALL
                is Occurrence.Nth -> o.n
            },
        )
        TextEditRequest.SelectAll -> FieldEdit.SelectAll
        is TextEditRequest.MoveCursor -> when (r.to) {
            CursorTarget.START -> FieldEdit.MoveCursor(CursorTo.START)
            CursorTarget.END -> FieldEdit.MoveCursor(CursorTo.END)
            CursorTarget.LEFT -> FieldEdit.MoveCursor(CursorTo.LEFT, r.count)
            CursorTarget.RIGHT -> FieldEdit.MoveCursor(CursorTo.RIGHT, r.count)
        }
        is TextEditRequest.Delete -> FieldEdit.Delete(r.count)
    }

    fun result(request: TextEditRequest, r: ActionResult<EditOutcome>): DeviceResult = when (r) {
        is ActionResult.Done -> outcome(request, r.value)
        is ActionResult.NotDone -> problem(request, r.problem)
    }

    private fun outcome(request: TextEditRequest, o: EditOutcome): DeviceResult = when (o.result) {
        EditResult.DONE -> DeviceResult.Noted(done(request, o) + cursorNote(request, o))
        EditResult.DONE_UNVERIFIED -> DeviceResult.Noted(
            if (request == TextEditRequest.SelectAll) SELECT_ALL_UNVERIFIED else CURSOR_UNVERIFIED,
        )
        EditResult.CHANGED_BY_FIELD -> DeviceResult.Noted(CHANGED_BY_FIELD + cursorNote(request, o))
        EditResult.NOT_FOUND -> DeviceResult.Failed(if (o.fieldEmpty) NOT_FOUND_EMPTY else NOT_FOUND)
        EditResult.AMBIGUOUS -> DeviceResult.Failed(
            "Nothing changed: find occurs ${o.matches} times in the field. Make find longer so that it matches one place " +
                "only, or send occurrence (a number from 1 to ${o.matches}, or \"all\").",
        )
        EditResult.NO_SUCH_OCCURRENCE -> {
            val asked = ((request as? TextEditRequest.Replace)?.occurrence as? Occurrence.Nth)?.n
            DeviceResult.Failed(
                "Nothing changed: find occurs only ${times(o.matches)} in the field, so there is no " +
                    (if (asked != null) "occurrence $asked." else "such occurrence."),
            )
        }
        EditResult.NOTHING_TO_DELETE -> DeviceResult.Failed(if (o.fieldEmpty) NOTHING_TO_DELETE_EMPTY else NOTHING_TO_DELETE)
        EditResult.CURSOR_UNKNOWN -> DeviceResult.Failed(CURSOR_UNKNOWN)
        EditResult.SELECTION_UNSUPPORTED -> DeviceResult.Failed(SELECTION_UNSUPPORTED)
    }

    private fun done(request: TextEditRequest, o: EditOutcome): String = when (request) {
        is TextEditRequest.Replace -> {
            val what = if (request.replaceWith.isEmpty()) "deleted" else "replaced"
            "$what ${o.matches} ${if (o.matches == 1) "match" else "matches"} of find" + if (o.looseMatch) LOOSE else ""
        }
        TextEditRequest.SelectAll -> if (o.fieldEmpty) SELECTED_EMPTY else SELECTED_ALL
        is TextEditRequest.MoveCursor -> when (request.to) {
            CursorTarget.START -> "moved the cursor to the start of the text"
            CursorTarget.END -> "moved the cursor to the end of the text"
            CursorTarget.LEFT -> "moved the cursor ${chars(request.count)} left" + if (o.clipped) " (it stopped at the start of the text)" else ""
            CursorTarget.RIGHT -> "moved the cursor ${chars(request.count)} right" + if (o.clipped) " (it stopped at the end of the text)" else ""
        }
        is TextEditRequest.Delete -> when {
            o.selection -> "deleted the selected text"
            o.clipped -> "deleted the characters before the cursor up to the start of the text (fewer than ${request.count})"
            else -> "deleted ${chars(request.count)} before the cursor"
        }
    }

    /** A text change whose cursor position the field did not take. */
    private fun cursorNote(request: TextEditRequest, o: EditOutcome): String =
        if (!o.cursorPlaced && (request is TextEditRequest.Replace || request is TextEditRequest.Delete)) CURSOR_NOT_PLACED else ""

    private fun problem(request: TextEditRequest, p: ActionProblem): DeviceResult {
        val selectionOnly = request == TextEditRequest.SelectAll || request is TextEditRequest.MoveCursor
        return when (p) {
            ActionProblem.FieldRejectedText, ActionProblem.ActionUnsupported ->
                DeviceResult.Failed(if (selectionOnly) SELECTION_REFUSED else EDIT_REFUSED)
            else -> DeviceMapping.result(p)
        }
    }

    private fun chars(n: Int) = if (n == 1) "1 character" else "$n characters"

    private fun times(n: Int) = if (n == 1) "once" else "$n times"

    const val LOOSE = " (matched with runs of spaces and line breaks treated as equal)"
    const val SELECTED_ALL = "selected all text in the field; type_text now replaces it and delete_text deletes it"
    const val SELECTED_EMPTY = "selected all text in the field, but Tapir reads no text in it"
    const val SELECT_ALL_UNVERIFIED =
        "asked the field to select all its text, but it did not confirm the selection; check the screenshot, " +
            "or use type_text with replace instead"
    const val CURSOR_UNVERIFIED = "asked the field to move its cursor, but it did not confirm where the cursor is; check the screenshot"
    const val CHANGED_BY_FIELD =
        "made the change, but the field altered the result (formatting, a length limit or filtering); check the screenshot"
    const val CURSOR_NOT_PLACED = "; the field did not take the cursor position afterwards, so the cursor may not be where the change was"
    const val NOT_FOUND =
        "Nothing changed: find is not in the field's text. Copy it exactly as the screenshot shows it (spaces, punctuation, " +
            "upper and lower case) or use a shorter piece; to edit at one spot instead, tap there and use delete_text and type_text."
    const val NOT_FOUND_EMPTY =
        "Nothing changed: Tapir reads no text in this field, so find was not found. If the screenshot shows text in it, the " +
            "field does not let Tapir read its text: use type_text with replace to write its whole content."
    const val NOTHING_TO_DELETE =
        "Nothing deleted: the cursor is at the start of the text and nothing is selected. Move the cursor (move_cursor) or use edit_text."
    const val NOTHING_TO_DELETE_EMPTY =
        "Nothing deleted: Tapir reads no text in this field. If the screenshot shows text in it, use type_text with replace to " +
            "write its whole content."
    const val CURSOR_UNKNOWN =
        "Nothing changed: this field does not tell Tapir where its cursor is, so the cursor cannot be moved or deleted from. " +
            "Use edit_text, or type_text with replace."
    const val SELECTION_UNSUPPORTED =
        "Nothing changed: this field does not let Tapir place its cursor or select text. Use edit_text, or type_text with replace."
    const val SELECTION_REFUSED =
        "The field did not take the cursor position or selection, so nothing changed. Use edit_text, or type_text with replace."
    const val EDIT_REFUSED =
        "The field refused the change, so nothing changed: it does not take text the way Tapir writes it, and the other text " +
            "tools write the same way. Do not tap the keyboard's keys to edit; ask the user (ask_user) or use hand_over."
}
