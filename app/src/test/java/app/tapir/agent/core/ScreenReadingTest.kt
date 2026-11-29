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
    fun itemAtPrefersTheSmallestEnabledMatch() {
        val snapshot = FakeDirectOps.snapshotOf(1, 1)
        val r = snapshot.toReading(1)
        assertEquals(1, r.itemAt(300f, 150f) { true }!!.number)
        assertNull(r.itemAt(5000f, 150f) { true })
    }
}
