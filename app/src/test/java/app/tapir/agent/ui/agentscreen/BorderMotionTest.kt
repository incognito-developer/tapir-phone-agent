package app.tapir.agent.ui.agentscreen

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BorderMotionTest {
    @Test
    fun drawsOnEveryNthDisplayFrameForThirtyASecond() {
        assertEquals(30, BorderMotion.FRAMES_PER_SECOND)
        assertEquals(2, BorderMotion.framesPerDraw(60f))
        assertEquals(3, BorderMotion.framesPerDraw(90f))
        assertEquals(4, BorderMotion.framesPerDraw(120f))
        assertEquals(4, BorderMotion.framesPerDraw(119.88f))
        assertEquals(5, BorderMotion.framesPerDraw(144f))
        // Never fewer than every frame, also on slow or unknown displays.
        assertEquals(1, BorderMotion.framesPerDraw(30f))
        assertEquals(1, BorderMotion.framesPerDraw(24f))
        assertEquals(1, BorderMotion.framesPerDraw(0f))
        assertEquals(1, BorderMotion.framesPerDraw(Float.NaN))
    }

    @Test
    fun theLightGoesRoundOnceALapByTheClockNotByTicks() {
        assertEquals(0f, BorderMotion.headAt(0))
        assertEquals(0.5f, BorderMotion.headAt(BorderMotion.LAP_MILLIS / 2))
        assertEquals(0f, BorderMotion.headAt(BorderMotion.LAP_MILLIS * 7))
        assertEquals(BorderMotion.headAt(1_234), BorderMotion.headAt(1_234 + BorderMotion.LAP_MILLIS))
        assertTrue(BorderMotion.headAt(-1) in 0f..1f)
        val ms = 1_000_000L
        assertEquals(BorderMotion.headAt(2_345), BorderMotion.headAtNanos(2_345 * ms), 1e-6f)
        assertEquals(0.25f, BorderMotion.headAtNanos(BorderMotion.LAP_MILLIS * ms * 1_000 + BorderMotion.LAP_MILLIS * ms / 4), 1e-5f)
    }

    @Test
    fun theLightIsOneSmoothRiseAndFallWithNoEdge() {
        assertTrue(BorderMotion.LIGHT_SHARE in 0.35f..0.4f)
        assertEquals(0f, BorderMotion.lightAlpha(0f))
        assertEquals(0f, BorderMotion.lightAlpha(1f))
        assertEquals(1f, BorderMotion.lightAlpha(BorderMotion.PEAK), 1e-6f)
        assertTrue(BorderMotion.PEAK > 0.5f, "brightest nearer the front")
        val n = 1_000
        val a = (0..n).map { BorderMotion.lightAlpha(it.toFloat() / n) }
        val peak = a.indexOf(a.max())
        assertTrue((1..peak).all { a[it] >= a[it - 1] })
        assertTrue((peak + 1..n).all { a[it] <= a[it - 1] })
        // No jump anywhere, and it starts and ends flat (no hard tail or head).
        assertTrue((1..n).all { abs(a[it] - a[it - 1]) < 0.012f })
        assertTrue(a[5] < 0.002f && a[n - 5] < 0.005f)
    }

    @Test
    fun theEdgeIsMeasuredRoundAtConstantSpeedCornersIncluded() {
        val r = 40f
        val e = BorderEdge(0f, 0f, 1_000f, 2_000f, r)
        val arc = (Math.PI / 2 * r).toFloat()
        assertEquals(2 * (920f + 1_920f) + 4 * arc, e.length, 0.01f)
        assertEquals(8, e.pieces.size)
        // Pieces follow each other without gaps.
        for (i in 1 until e.pieces.size) assertEquals(e.pieces[i - 1].start + e.pieces[i - 1].length, e.pieces[i].start, 0.01f)
        val corner = e.pieces[1] as BorderEdge.Corner
        assertEquals(270f, corner.degreesAt(0f), 1e-3f)
        assertEquals(315f, corner.degreesAt(arc / 2), 1e-3f)
        assertEquals(360f, corner.degreesAt(arc), 1e-3f)
        // Square corners: no corner pieces.
        assertEquals(4, BorderEdge(0f, 0f, 10f, 20f, 0f).pieces.size)
    }

    @Test
    fun theLightIsCutIntoSpansThatCoverItWithoutGapsAlsoAcrossTheStart() {
        val e = BorderEdge(0f, 0f, 1_000f, 2_000f, 40f)
        for (front in listOf(0f, 0.05f, 0.3f, 0.5f, 0.99f)) {
            val spans = e.light(front, BorderMotion.LIGHT_SHARE)
            assertEquals(0f, spans.first().u0, 1e-4f)
            assertEquals(1f, spans.last().u1, 1e-4f)
            for (i in 1 until spans.size) assertEquals(spans[i - 1].u1, spans[i].u0, 1e-4f)
            assertEquals(BorderMotion.LIGHT_SHARE * e.length, spans.sumOf { (it.to - it.from).toDouble() }.toFloat(), 0.5f)
            for (s in spans) assertTrue(s.from >= 0f && s.to <= s.piece.length + 1e-3f)
        }
    }
}
