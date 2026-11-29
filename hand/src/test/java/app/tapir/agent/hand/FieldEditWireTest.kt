package app.tapir.agent.hand

import app.tapir.agent.hand.elements.CursorTo
import app.tapir.agent.hand.elements.EditOutcome
import app.tapir.agent.hand.elements.EditResult
import app.tapir.agent.hand.elements.FieldEdit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class FieldEditWireTest {
    private fun roundTrip(edit: FieldEdit): FieldEdit = FieldEditWire.encode(edit).let { FieldEditWire.decode(it.op, it.find, it.replacement, it.number) }

    @Test fun `every edit crosses unchanged`() {
        val edits = listOf(
            FieldEdit.Replace("a", "b"),
            FieldEdit.Replace("a", "", FieldEdit.Replace.ALL),
            FieldEdit.Replace("서울", "부산", 3),
            FieldEdit.SelectAll,
            FieldEdit.MoveCursor(CursorTo.START),
            FieldEdit.MoveCursor(CursorTo.END),
            FieldEdit.MoveCursor(CursorTo.LEFT, 4),
            FieldEdit.MoveCursor(CursorTo.RIGHT, 2),
            FieldEdit.Delete(7),
        )
        for (e in edits) assertEquals(e, roundTrip(e))
    }

    @Test fun `malformed arguments are refused`() {
        assertThrows(IllegalArgumentException::class.java) { FieldEditWire.decode(IHandService.EDIT_REPLACE, "", "x", 0) }
        assertThrows(IllegalArgumentException::class.java) { FieldEditWire.decode(IHandService.EDIT_REPLACE, null, "x", 0) }
        assertThrows(IllegalArgumentException::class.java) { FieldEditWire.decode(IHandService.EDIT_REPLACE, "a", "x", -2) }
        assertThrows(IllegalArgumentException::class.java) { FieldEditWire.decode(IHandService.EDIT_REPLACE, "a".repeat(5_001), "x", 0) }
        assertThrows(IllegalArgumentException::class.java) { FieldEditWire.decode(IHandService.EDIT_DELETE, null, null, 0) }
        assertThrows(IllegalArgumentException::class.java) { FieldEditWire.decode(IHandService.EDIT_CURSOR_LEFT, null, null, 5_001) }
        assertThrows(IllegalArgumentException::class.java) { FieldEditWire.decode(99, null, null, 1) }
    }

    @Test fun `outcomes cross with their counts and flags`() {
        val outcomes = EditResult.entries.map { EditOutcome(it, matches = 2) } + listOf(
            EditOutcome(EditResult.DONE, matches = 1, looseMatch = true),
            EditOutcome(EditResult.DONE, clipped = true, cursorPlaced = false),
            EditOutcome(EditResult.NOT_FOUND, fieldEmpty = true),
            EditOutcome(EditResult.DONE, selection = true),
        )
        for (o in outcomes) assertEquals(o, FieldEditWire.decode(FieldEditWire.encode(o)))
        assertNull(FieldEditWire.decode(intArrayOf(42, 0, 0)))
        assertNull(FieldEditWire.decode(intArrayOf(0)))
    }

    @Test fun `the log shape has no text`() {
        val shape = FieldEditWire.shape(FieldEdit.Replace("secret words", "other words"))
        assertFalse(shape.contains("secret"))
        assertFalse(shape.contains("other"))
    }
}
