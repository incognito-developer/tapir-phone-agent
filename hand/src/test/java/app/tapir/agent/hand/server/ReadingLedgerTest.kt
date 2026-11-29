package app.tapir.agent.hand.server

import app.tapir.agent.hand.elements.Bounds
import app.tapir.agent.hand.elements.ElementRole
import app.tapir.agent.hand.elements.ElementSource
import app.tapir.agent.hand.elements.ScreenElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ReadableDisplayTest {
    @Test
    fun mainDisplayCannotBeRead() {
        // Even if 0 were (wrongly) in the owned set, it is refused.
        assertFailsWith<IllegalArgumentException> { ReadableDisplay.of(0, setOf(0, 5)) }
        assertFailsWith<IllegalArgumentException> { ReadableDisplay.of(-1, setOf(-1)) }
        assertFailsWith<IllegalArgumentException> { ReadableDisplay.of(7, setOf(5)) }
        assertEquals(5, ReadableDisplay.of(5, setOf(5)).id)
    }

    @Test
    fun selectionAsksOnlyForTheTargetAndDropsStrayWindows() {
        val byDisplay = mapOf(0 to listOf("main-a" to 0, "main-b" to 0), 5 to listOf("ours" to 5, "stray" to 0))
        val asked = ArrayList<Int>()
        val picked = WindowSelection.forDisplay(ReadableDisplay.of(5, setOf(5)), { id -> asked += id; byDisplay[id] }, { it.second })
        assertEquals(listOf(5), asked)
        assertEquals(listOf("ours"), picked.map { it.first })
    }
}

class ReadingLedgerTest {
    private val el = listOf(ScreenElement(1, ElementRole.BUTTON, "", Bounds(0, 0, 10, 10)), ScreenElement(2, ElementRole.TEXT, "", Bounds(0, 10, 10, 20)))
    private val src = listOf(ElementSource(1, listOf(0), "b", Bounds(0, 0, 10, 10)), ElementSource(1, listOf(1), "t", Bounds(0, 10, 10, 20)))

    @Test
    fun currentUntilAnything() {
        val l = ReadingLedger()
        val t = l.begin(5)
        assertTrue(l.record(t, el, src))
        assertIs<ReadingLedger.Lookup.Found>(l.lookup(5, t.readingId, 2))
        assertEquals(ReadingLedger.Lookup.NoSuchElement(3), l.lookup(5, t.readingId, 3))
        assertEquals(ReadingLedger.Lookup.Stale, l.lookup(6, t.readingId, 1)) // another display
        l.recordAction(5)
        assertEquals(ReadingLedger.Lookup.Stale, l.lookup(5, t.readingId, 1))
    }

    @Test
    fun newerReadingWinsAndRacingActionMakesItBornStale() {
        val l = ReadingLedger()
        val a = l.begin(5); l.record(a, el, src)
        val b = l.begin(5); l.record(b, el, src)
        assertEquals(ReadingLedger.Lookup.Stale, l.lookup(5, a.readingId, 1))
        assertIs<ReadingLedger.Lookup.Found>(l.lookup(5, b.readingId, 1))
        val c = l.begin(5)
        l.recordAction(5) // input while c was being built
        assertFalse(l.record(c, el, src))
        assertEquals(ReadingLedger.Lookup.Stale, l.lookup(5, c.readingId, 1))
        assertTrue(a.readingId != b.readingId && b.readingId != c.readingId)
    }
}
