package app.tapir.agent.direct.core

import app.tapir.agent.direct.model.GesturePoint
import app.tapir.agent.direct.model.GestureStroke
import app.tapir.agent.direct.model.ScreenSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GesturePlanTest {
    private val size = ScreenSize(1080, 2340)
    private fun s(start: Long, dur: Long, vararg pts: Pair<Float, Float>) =
        GestureStroke(pts.map { GesturePoint(it.first, it.second) }, dur, start)

    @Test
    fun validatesBoundsDurationsAndCounts() {
        assertNull(GesturePlan.validate(GesturePlan.tap(10f, 10f), size))
        assertNull(GesturePlan.validate(GesturePlan.swipe(0f, 0f, 1079f, 2339f, 300), size))
        assertEquals(Refusal.OutOfBounds, GesturePlan.validate(GesturePlan.tap(1080f, 10f), size))
        assertEquals(Refusal.OutOfBounds, GesturePlan.validate(GesturePlan.tap(-1f, 10f), size))
        assertEquals(Refusal.OutOfBounds, GesturePlan.validate(GesturePlan.tap(Float.NaN, 10f), size))
        assertEquals(Refusal.OutOfBounds, GesturePlan.validate(listOf(s(0, 0, 1f to 1f)), size))
        assertEquals(Refusal.OutOfBounds, GesturePlan.validate(listOf(s(-5, 10, 1f to 1f)), size))
        assertEquals(Refusal.OutOfBounds, GesturePlan.validate(listOf(s(29_990, 20, 1f to 1f)), size))
        assertEquals(Refusal.OutOfBounds, GesturePlan.validate(emptyList(), size))
        assertEquals(Refusal.OutOfBounds, GesturePlan.validate(List(11) { s(0, 10, 1f to 1f) }, size))
        assertEquals(Refusal.OutOfBounds, GesturePlan.validate(listOf(GestureStroke(emptyList(), 10)), size))
    }

    @Test
    fun expectedDownsForSimultaneousOverlappingAndSequentialStrokes() {
        // Pinch: two fingers together -> one ACTION_DOWN.
        assertEquals(listOf(0L), GesturePlan.expectedDownOffsets(listOf(s(0, 300, 1f to 1f), s(0, 300, 5f to 5f))))
        // Second finger joins while the first is down -> POINTER_DOWN only.
        assertEquals(listOf(0L), GesturePlan.expectedDownOffsets(listOf(s(0, 300, 1f to 1f), s(100, 300, 5f to 5f))))
        // Double tap -> two DOWNs.
        assertEquals(listOf(0L, 200L), GesturePlan.expectedDownOffsets(listOf(s(0, 50, 1f to 1f), s(200, 50, 1f to 1f))))
        // Touching ends: a DOWN is assumed (over-expecting is harmless).
        assertEquals(listOf(0L, 50L), GesturePlan.expectedDownOffsets(listOf(s(0, 50, 1f to 1f), s(50, 50, 1f to 1f))))
        // Order of the list does not matter.
        assertEquals(listOf(0L, 200L), GesturePlan.expectedDownOffsets(listOf(s(200, 50, 1f to 1f), s(0, 50, 1f to 1f))))
    }

    @Test
    fun downPointsAndDuration() {
        val strokes = listOf(s(0, 100, 1f to 2f, 3f to 4f), s(50, 200, 5f to 6f))
        assertEquals(listOf(GesturePoint(1f, 2f), GesturePoint(5f, 6f)), GesturePlan.downPoints(strokes))
        assertEquals(250, GesturePlan.totalDurationMillis(strokes))
    }
}
