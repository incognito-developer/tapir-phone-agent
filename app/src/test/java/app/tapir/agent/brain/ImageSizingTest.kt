package app.tapir.agent.brain

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ImageSizingTest {
    private val claude = ImageSizing.Limits(maxLongEdge = 1568, maxPixels = 1568L * 750, maxBytes = 3_750_000)

    @Test
    fun originalSizeWhenItFits() {
        assertEquals(1000 to 1000, ImageSizing.fit(1000, 1000, claude))
        assertEquals(1080 to 2340, ImageSizing.fit(1080, 2340, null))
    }

    @Test
    fun scaledMinimallyWithOneFactor() {
        val (w, h) = ImageSizing.fit(1080, 2340, claude)
        // Long edge and visual tokens within the limits ...
        assertTrue(maxOf(w, h) <= 1568)
        assertTrue(w.toLong() * h <= 1568L * 750)
        // ... and only just (1568 / 2340 of the original, rounded down).
        assertEquals(723 to 1567, w to h)
        // Proportions kept.
        assertTrue(abs(w.toDouble() / h - 1080.0 / 2340) < 0.002)
    }

    @Test
    fun longEdgeAloneCanDecide() {
        val l = ImageSizing.Limits(maxLongEdge = 1000)
        assertEquals(500 to 1000, ImageSizing.fit(1000, 2000, l))
    }

    @Test
    fun smallerStepsDownByFifteenPercent() {
        assertEquals(850 to 1700, ImageSizing.smaller(1000, 2000))
        assertEquals(1 to 1, ImageSizing.scaled(1, 1, 0.1))
    }

    @Test
    fun aPointOnAScaledScreenshotMapsBackToTheScreen() {
        val screen = 1080 to 2340
        val image = ImageSizing.fit(screen.first, screen.second, claude)
        // The centre of a button at screen (540, 1170) as the model sees it in the smaller image.
        val ix = 540f * image.first / screen.first
        val iy = 1170f * image.second / screen.second
        val (sx, sy) = ImageSizing.toScreen(ix, iy, image, screen)
        assertEquals(540f, sx, 0.5f)
        assertEquals(1170f, sy, 0.5f)
    }

    @Test
    fun blackCheckSamplesAboutThirtyTwoTimes() {
        assertEquals(34, ImageSizing.sampleStep(1080))
        assertEquals(1, ImageSizing.sampleStep(10))
    }
}
