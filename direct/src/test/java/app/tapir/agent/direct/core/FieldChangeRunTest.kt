package app.tapir.agent.direct.core

import app.tapir.agent.direct.FieldChange
import app.tapir.agent.direct.FieldChangeOutcome
import app.tapir.agent.direct.FieldContent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FieldChangeRunTest {
    private class FakeField(
        var text: String = "hello",
        var start: Int = 5,
        var end: Int = 5,
        override val editable: Boolean = true,
        override val password: Boolean = false,
        override val supportsSetText: Boolean = true,
        override val supportsSetSelection: Boolean = true,
        /** What the field makes of a set-text (a filter, a length limit); null: refuses it. */
        val accept: (String) -> String? = { it },
        val reportsSelection: Boolean = true,
    ) : FieldChangeRun.Field {
        val writes = mutableListOf<String>()
        override fun content() = FieldContent(text, if (reportsSelection) start else -1, if (reportsSelection) end else -1)
        override fun setText(text: String): Boolean {
            writes += "text"
            this.text = accept(text) ?: return false
            start = this.text.length
            end = start
            return true
        }
        override fun setSelection(start: Int, end: Int): Boolean {
            writes += "selection"
            this.start = start
            this.end = end
            return true
        }
        override fun refresh() = Unit
    }

    @Test fun textChangeIsWrittenThenTheCursorPlaced() {
        val f = FakeField()
        val r = FieldChangeRun.run(f, { FieldChange("help", 3, 3) })
        assertEquals(DirectResult.Ok(FieldChangeOutcome(written = true)), r)
        assertEquals("help", f.text)
        assertEquals(3, f.start)
        assertEquals(listOf("text", "selection"), f.writes)
    }

    @Test fun nothingPlannedWritesNothing() {
        val f = FakeField()
        assertEquals(DirectResult.Ok(FieldChangeOutcome(written = false)), FieldChangeRun.run(f, { null }))
        assertTrue(f.writes.isEmpty())
    }

    @Test fun thePlannerSeesTheContentAndTheHintCountsAsGivenByTheField() {
        var seen: FieldContent? = null
        FieldChangeRun.run(FakeField(text = "abc", start = 1, end = 2), { seen = it; null })
        assertEquals("abc", seen?.text)
        assertEquals(1, seen?.selectionStart)
        assertEquals(2, seen?.selectionEnd)
    }

    @Test fun passwordAndNonEditableFieldsAreRefusedBeforeAnythingIsRead() {
        var planned = false
        assertEquals(DirectResult.Refused(Refusal.PasswordInsertUnsupported), FieldChangeRun.run(FakeField(password = true), { planned = true; null }))
        assertEquals(DirectResult.Refused(Refusal.NotEditable), FieldChangeRun.run(FakeField(editable = false), { planned = true; null }))
        assertFalse(planned)
    }

    @Test fun aSelectionOnlyChangeNeedsSetSelection() {
        val f = FakeField(supportsSetSelection = false)
        assertEquals(DirectResult.Refused(Refusal.ActionUnsupported), FieldChangeRun.run(f, { FieldChange(null, 0, 5) }))
        assertTrue(f.writes.isEmpty())
        val g = FakeField()
        assertEquals(DirectResult.Ok(FieldChangeOutcome(written = true)), FieldChangeRun.run(g, { FieldChange(null, 0, 5) }))
        assertEquals(listOf("selection"), g.writes)
    }

    @Test fun aSelectionTheFieldDoesNotReportBackIsUnverified() {
        val r = FieldChangeRun.run(FakeField(reportsSelection = false), { FieldChange(null, 0, 0) })
        assertEquals(DirectResult.Ok(FieldChangeOutcome(written = true, selectionPlaced = false)), r)
    }

    @Test fun aTextChangeWithoutSetTextOrRefusedIsRejected() {
        assertEquals(DirectResult.Refused(Refusal.FieldRejectedText), FieldChangeRun.run(FakeField(supportsSetText = false), { FieldChange("x", 1, 1) }))
        assertEquals(DirectResult.Refused(Refusal.FieldRejectedText), FieldChangeRun.run(FakeField(accept = { null }), { FieldChange("x", 1, 1) }))
        // Accepted but kept the old content: rejected too.
        assertEquals(DirectResult.Refused(Refusal.FieldRejectedText), FieldChangeRun.run(FakeField(accept = { "hello" }), { FieldChange("x", 1, 1) }))
    }

    @Test fun aFieldThatAltersTheTextOrIgnoresTheCursorIsSaidSo() {
        val altered = FieldChangeRun.run(FakeField(accept = { it.take(2) }), { FieldChange("help", 3, 3) })
        assertEquals(DirectResult.Ok(FieldChangeOutcome(written = true, exact = false)), altered)
        val noCursor = FieldChangeRun.run(FakeField(supportsSetSelection = false), { FieldChange("help", 3, 3) })
        assertEquals(DirectResult.Ok(FieldChangeOutcome(written = true, selectionPlaced = false)), noCursor)
    }

    @Test fun theActionBookkeepingRunsOnlyBeforeAWriteAndCanRefuse() {
        var begun = 0
        FieldChangeRun.run(FakeField(), { null }) { begun++; null }
        assertEquals(0, begun)
        val f = FakeField()
        val r = FieldChangeRun.run(f, { FieldChange("x", 1, 1) }) { begun++; Refusal.PanelHasInputFocus }
        assertEquals(DirectResult.Refused(Refusal.PanelHasInputFocus), r)
        assertEquals(1, begun)
        assertTrue(f.writes.isEmpty())
    }

    @Test fun nothingPrintsTheText() {
        assertFalse(FieldContent("secret", 0, 0).toString().contains("secret"))
        assertFalse(FieldChange("secret", 0, 0).toString().contains("secret"))
    }
}
