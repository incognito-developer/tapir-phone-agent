package app.tapir.agent.hand

import app.tapir.agent.hand.elements.CursorTo
import app.tapir.agent.hand.elements.EditOutcome
import app.tapir.agent.hand.elements.EditResult
import app.tapir.agent.hand.elements.FieldEdit

/** How a [FieldEdit] and its [EditOutcome] cross binder (IHandService.editFocusedText). Pure, shared, unit-tested. */
internal object FieldEditWire {
    const val MAX_CHARS = 5_000
    const val MAX_COUNT = 5_000

    /** The call's arguments. */
    class Args(val op: Int, val find: String, val replacement: String, val number: Int)

    fun encode(edit: FieldEdit): Args = when (edit) {
        is FieldEdit.Replace -> Args(IHandService.EDIT_REPLACE, edit.find, edit.replaceWith, edit.occurrence)
        FieldEdit.SelectAll -> Args(IHandService.EDIT_SELECT_ALL, "", "", 0)
        is FieldEdit.MoveCursor -> when (edit.to) {
            CursorTo.START -> Args(IHandService.EDIT_CURSOR_START, "", "", 0)
            CursorTo.END -> Args(IHandService.EDIT_CURSOR_END, "", "", 0)
            CursorTo.LEFT -> Args(IHandService.EDIT_CURSOR_LEFT, "", "", edit.count)
            CursorTo.RIGHT -> Args(IHandService.EDIT_CURSOR_RIGHT, "", "", edit.count)
        }
        is FieldEdit.Delete -> Args(IHandService.EDIT_DELETE, "", "", edit.count)
    }

    /** The edit the arguments name; IllegalArgumentException (message without text) when they are malformed. */
    fun decode(op: Int, find: String?, replacement: String?, number: Int): FieldEdit {
        fun count(): Int {
            require(number in 1..MAX_COUNT) { "count $number outside 1..$MAX_COUNT" }
            return number
        }
        return when (op) {
            IHandService.EDIT_REPLACE -> {
                require(find != null && replacement != null) { "find or replacement is null" }
                require(find.length in 1..MAX_CHARS) { "find has ${find.length} chars (1..$MAX_CHARS)" }
                require(replacement.length <= MAX_CHARS) { "replacement has ${replacement.length} chars (max $MAX_CHARS)" }
                require(number == IHandService.EDIT_OCCURRENCE_ONLY || number == IHandService.EDIT_OCCURRENCE_ALL || number in 1..MAX_COUNT) {
                    "bad occurrence $number"
                }
                FieldEdit.Replace(find, replacement, number)
            }
            IHandService.EDIT_SELECT_ALL -> FieldEdit.SelectAll
            IHandService.EDIT_CURSOR_START -> FieldEdit.MoveCursor(CursorTo.START)
            IHandService.EDIT_CURSOR_END -> FieldEdit.MoveCursor(CursorTo.END)
            IHandService.EDIT_CURSOR_LEFT -> FieldEdit.MoveCursor(CursorTo.LEFT, count())
            IHandService.EDIT_CURSOR_RIGHT -> FieldEdit.MoveCursor(CursorTo.RIGHT, count())
            IHandService.EDIT_DELETE -> FieldEdit.Delete(count())
            else -> throw IllegalArgumentException("bad edit op $op")
        }
    }

    fun encode(o: EditOutcome): IntArray = intArrayOf(
        when (o.result) {
            EditResult.DONE -> IHandService.EDIT_DONE
            EditResult.DONE_UNVERIFIED -> IHandService.EDIT_DONE_UNVERIFIED
            EditResult.CHANGED_BY_FIELD -> IHandService.EDIT_CHANGED_BY_FIELD
            EditResult.NOT_FOUND -> IHandService.EDIT_NOT_FOUND
            EditResult.AMBIGUOUS -> IHandService.EDIT_AMBIGUOUS
            EditResult.NO_SUCH_OCCURRENCE -> IHandService.EDIT_NO_SUCH_OCCURRENCE
            EditResult.NOTHING_TO_DELETE -> IHandService.EDIT_NOTHING_TO_DELETE
            EditResult.CURSOR_UNKNOWN -> IHandService.EDIT_CURSOR_UNKNOWN
            EditResult.SELECTION_UNSUPPORTED -> IHandService.EDIT_SELECTION_UNSUPPORTED
        },
        o.matches,
        (if (o.looseMatch) IHandService.EDIT_FLAG_LOOSE_MATCH else 0) or
            (if (o.clipped) IHandService.EDIT_FLAG_CLIPPED else 0) or
            (if (o.cursorPlaced) 0 else IHandService.EDIT_FLAG_CURSOR_NOT_PLACED) or
            (if (o.fieldEmpty) IHandService.EDIT_FLAG_FIELD_EMPTY else 0) or
            (if (o.selection) IHandService.EDIT_FLAG_SELECTION else 0),
    )

    /** The outcome in [wire]; null when it is malformed or names a result this client does not know. */
    fun decode(wire: IntArray?): EditOutcome? {
        if (wire == null || wire.size < 3) return null
        val result = when (wire[0]) {
            IHandService.EDIT_DONE -> EditResult.DONE
            IHandService.EDIT_DONE_UNVERIFIED -> EditResult.DONE_UNVERIFIED
            IHandService.EDIT_CHANGED_BY_FIELD -> EditResult.CHANGED_BY_FIELD
            IHandService.EDIT_NOT_FOUND -> EditResult.NOT_FOUND
            IHandService.EDIT_AMBIGUOUS -> EditResult.AMBIGUOUS
            IHandService.EDIT_NO_SUCH_OCCURRENCE -> EditResult.NO_SUCH_OCCURRENCE
            IHandService.EDIT_NOTHING_TO_DELETE -> EditResult.NOTHING_TO_DELETE
            IHandService.EDIT_CURSOR_UNKNOWN -> EditResult.CURSOR_UNKNOWN
            IHandService.EDIT_SELECTION_UNSUPPORTED -> EditResult.SELECTION_UNSUPPORTED
            else -> return null
        }
        val flags = wire[2]
        return EditOutcome(
            result = result,
            matches = wire[1].coerceAtLeast(0),
            looseMatch = flags and IHandService.EDIT_FLAG_LOOSE_MATCH != 0,
            clipped = flags and IHandService.EDIT_FLAG_CLIPPED != 0,
            cursorPlaced = flags and IHandService.EDIT_FLAG_CURSOR_NOT_PLACED == 0,
            fieldEmpty = flags and IHandService.EDIT_FLAG_FIELD_EMPTY != 0,
            selection = flags and IHandService.EDIT_FLAG_SELECTION != 0,
        )
    }

    /** For logs: the op and lengths, never text. */
    fun shape(edit: FieldEdit): String = when (edit) {
        is FieldEdit.Replace -> "replace find=${edit.find.length} with=${edit.replaceWith.length} occurrence=${edit.occurrence}"
        FieldEdit.SelectAll -> "select-all"
        is FieldEdit.MoveCursor -> "cursor ${edit.to.name.lowercase()} count=${edit.count}"
        is FieldEdit.Delete -> "delete count=${edit.count}"
    }
}
