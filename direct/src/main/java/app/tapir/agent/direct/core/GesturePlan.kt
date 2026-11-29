package app.tapir.agent.direct.core

import app.tapir.agent.direct.model.GesturePoint
import app.tapir.agent.direct.model.GestureStroke
import app.tapir.agent.direct.model.ScreenSize

/** Validation and touch-down prediction for gestures. Pure. */
object GesturePlan {
    /** Below the platform limits (20 strokes, 60 s) on purpose. */
    const val MAX_STROKES = 10
    const val MAX_DURATION_MILLIS = 30_000L

    fun tap(x: Float, y: Float, holdMillis: Long = 50) = listOf(GestureStroke(listOf(GesturePoint(x, y)), holdMillis))

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long) =
        listOf(GestureStroke(listOf(GesturePoint(x1, y1), GesturePoint(x2, y2)), durationMillis))

    /** Null if the gesture can be dispatched on a screen of [size]. */
    fun validate(strokes: List<GestureStroke>, size: ScreenSize): Refusal? {
        if (strokes.isEmpty() || strokes.size > MAX_STROKES) return Refusal.OutOfBounds
        for (s in strokes) {
            if (s.points.isEmpty() || s.durationMillis < 1 || s.startMillis < 0) return Refusal.OutOfBounds
            if (s.endMillis > MAX_DURATION_MILLIS) return Refusal.OutOfBounds
            for (p in s.points) {
                if (!p.x.isFinite() || !p.y.isFinite()) return Refusal.OutOfBounds
                if (p.x < 0 || p.y < 0 || p.x >= size.width || p.y >= size.height) return Refusal.OutOfBounds
            }
        }
        return null
    }

    /** The points where a finger goes down; window targeting is decided there. */
    fun downPoints(strokes: List<GestureStroke>): List<GesturePoint> = strokes.map { it.points.first() }

    /**
     * Offsets (ms from gesture start) at which the injected stream begins a new touch sequence,
     * i.e. an ACTION_DOWN, which is what produces an ACTION_OUTSIDE for the watching overlay.
     * A stroke that starts while another is still down only adds a pointer (no ACTION_DOWN).
     * When a stroke starts exactly as another ends, a new DOWN is assumed: expecting a DOWN that
     * never comes is harmless, missing one would look like a user touch.
     */
    fun expectedDownOffsets(strokes: List<GestureStroke>): List<Long> {
        val starts = strokes.map { it.startMillis }.distinct().sorted()
        return starts.filter { s -> strokes.none { it.startMillis < s && it.endMillis > s } }
    }

    fun totalDurationMillis(strokes: List<GestureStroke>): Long = strokes.maxOf { it.endMillis }
}
