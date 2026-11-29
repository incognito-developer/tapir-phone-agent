package app.tapir.agent.core

import app.tapir.agent.hand.elements.Bounds
import app.tapir.agent.hand.elements.ElementRole
import app.tapir.agent.hand.elements.ScreenElement
import app.tapir.agent.hand.elements.ScreenElements
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScreenReadingTest {
    @Test
    fun theHandsElementsTakeTheSameShape() {
        val hand = ScreenElements(
            displayId = 6, width = 1080, height = 2340,
            elements = listOf(
                ScreenElement(1, ElementRole.INPUT, "Search", Bounds(0, 0, 1080, 100), editable = true),
                ScreenElement(2, ElementRole.OTHER, "", Bounds(0, 100, 1080, 2000), scrollable = true),
            ),
        )
        val r = hand.toReading(5, "com.example")
        assertEquals(ItemRole.TEXT_FIELD, r.item(1)!!.role)
        assertEquals("Search", r.item(1)!!.text)
        assertEquals(ItemRole.GROUP, r.item(2)!!.role)
        assertNull(r.item(2)!!.text)
        assertNull(r.item(3))
        assertTrue(r.toPromptText().contains("1 field \"Search\""))
        assertFalse(r.toString().contains("Search"))
        assertEquals(2, r.itemAt(500f, 500f) { it.scrollable }!!.number)
        assertNull(r.itemAt(500f, 500f) { it.clickable })
    }

    @Test
    fun bothSurfacesCarryWhatAFieldIsFor() {
        val hand = ScreenElements(
            displayId = 6, width = 1080, height = 2340,
            elements = listOf(
                app.tapir.agent.hand.elements.FieldInput.ADDRESS, app.tapir.agent.hand.elements.FieldInput.EMAIL,
                app.tapir.agent.hand.elements.FieldInput.OTHER, null,
            ).mapIndexed { i, k -> ScreenElement(i + 1, ElementRole.INPUT, "f", Bounds(0, i, 1, i + 1), editable = true, input = k) },
        )
        val kinds = listOf(FieldInput.ADDRESS, FieldInput.EMAIL, FieldInput.OTHER, null)
        assertEquals(kinds, hand.toReading(1, "p").items.map { it.input })
        val s = FakeDirectOps.snapshotOf(1, 1)
        val direct = app.tapir.agent.direct.model.ScreenSnapshot(
            s.id, s.screen, s.foregroundPackage,
            listOf(
                app.tapir.agent.direct.model.FieldInput.ADDRESS, app.tapir.agent.direct.model.FieldInput.EMAIL,
                app.tapir.agent.direct.model.FieldInput.OTHER, null,
            ).mapIndexed { i, k ->
                app.tapir.agent.direct.model.ScreenElement(
                    i + 1, app.tapir.agent.direct.model.ElementRole.TEXT_FIELD, null, null, null,
                    app.tapir.agent.direct.model.IntRect(0, i, 1, i + 1), "p", editable = true, input = k,
                )
            },
            s.truncated, s.uptimeMillis,
        )
        assertEquals(kinds, direct.toReading(2).items.map { it.input })
    }

    @Test
    fun itemAtPrefersTheSmallestEnabledMatch() {
        val snapshot = FakeDirectOps.snapshotOf(1, 1)
        val r = snapshot.toReading(1)
        assertEquals(1, r.itemAt(300f, 150f) { true }!!.number)
        assertNull(r.itemAt(5000f, 150f) { true })
    }
}
