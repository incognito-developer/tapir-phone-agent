package app.tapir.agent.hand.screen

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A display that turns with its content: frames keep the natural size with the picture turned in
 * them, the agent and the user get it upright in the logical size, and touches go to logical
 * coordinates as they are.
 */
class DisplayTurnTest {
    private val w = 1080
    private val h = 2400

    /** Applies Matrix.setValues values to a point. */
    private fun FloatArray.map(x: Float, y: Float) = (this[0] * x + this[1] * y + this[2]) to (this[3] * x + this[4] * y + this[5])

    private fun near(expected: Pair<Float, Float>, actual: Pair<Float, Float>, what: String) {
        assertEquals(expected.first, actual.first, 0.001f, "$what x")
        assertEquals(expected.second, actual.second, 0.001f, "$what y")
    }

    @Test
    fun theLogicalSizeTurnsSidewaysOnly() {
        assertEquals(1080 to 2400, DisplayTurn.logical(w, h, 0))
        assertEquals(2400 to 1080, DisplayTurn.logical(w, h, 1))
        assertEquals(1080 to 2400, DisplayTurn.logical(w, h, 2))
        assertEquals(2400 to 1080, DisplayTurn.logical(w, h, 3))
        assertTrue((0..3).all(DisplayTurn::valid))
        assertFalse(DisplayTurn.valid(4))
        assertFalse(DisplayTurn.valid(-1))
    }

    /**
     * Where the platform puts the picture in the frame (a physical screen held turned: at ROTATION_90
     * the picture's top is at the frame's right edge, its left at the frame's top), and that the
     * upright picture undoes exactly that for every rotation.
     */
    @Test
    fun theUprightPictureUndoesTheTurnInTheFrame() {
        // The picture's top-left corner (logical 0,0) in the frame, per rotation.
        near(0f to 0f, DisplayTurn.toFrame(0f, 0f, w, h, 0), "r0")
        near(w.toFloat() to 0f, DisplayTurn.toFrame(0f, 0f, w, h, 1), "r1")
        near(w.toFloat() to h.toFloat(), DisplayTurn.toFrame(0f, 0f, w, h, 2), "r2")
        near(0f to h.toFloat(), DisplayTurn.toFrame(0f, 0f, w, h, 3), "r3")
        for (r in 0..3) {
            val (lw, lh) = DisplayTurn.logical(w, h, r)
            for ((x, y) in listOf(0f to 0f, lw.toFloat() to 0f, 0f to lh.toFloat(), 100f to 300f, lw / 2f to lh / 3f)) {
                val inFrame = DisplayTurn.toFrame(x, y, w, h, r)
                assertTrue(inFrame.first in 0f..w.toFloat() && inFrame.second in 0f..h.toFloat(), "r$r in the frame")
                near(x to y, DisplayTurn.toUpright(inFrame.first, inFrame.second, w, h, r), "r$r round trip")
                near(x to y, DisplayTurn.uprightMatrix(w, h, r).map(inFrame.first, inFrame.second), "r$r matrix")
            }
        }
    }

    /**
     * Touches are injected in logical coordinates, which are the upright picture's own pixels: a
     * tap where the upright picture shows something is injected at that same point, and the
     * platform shows that point at the frame position the picture was turned from.
     */
    @Test
    fun aTapOnTheUprightPictureIsInjectedWhereItPoints() {
        for (r in 0..3) {
            val (lw, lh) = DisplayTurn.logical(w, h, r)
            // A button drawn by the app at logical (2000, 500) in landscape / (500, 2000) upright.
            val button = if (lw > lh) 2000f to 500f else 500f to 2000f
            val framePixel = DisplayTurn.toFrame(button.first, button.second, w, h, r)
            val onPicture = DisplayTurn.toUpright(framePixel.first, framePixel.second, w, h, r)
            near(button, onPicture, "r$r")
            // The hand clamps within the logical size, never the natural one.
            near(button, DisplayTurn.clamp(onPicture.first, onPicture.second, lw, lh), "r$r clamp")
        }
        near(2399f to 1079f, DisplayTurn.clamp(5000f, 5000f, 2400, 1080), "clamped landscape")
        near(0f to 0f, DisplayTurn.clamp(-3f, -3f, 2400, 1080), "clamped low")
    }

    @Test
    fun theDegreesTurnTheFrameUpright() {
        // Matrix.setRotate(deg) maps (x, y) to (x cos - y sin, x sin + y cos); Bitmap.createBitmap then moves the result to 0,0.
        for (r in 0..3) {
            val rad = Math.toRadians(DisplayTurn.uprightDegrees(r).toDouble())
            val c = Math.cos(rad).toFloat()
            val s = Math.sin(rad).toFloat()
            fun rot(x: Float, y: Float) = (x * c - y * s) to (x * s + y * c)
            val corners = listOf(0f to 0f, w.toFloat() to 0f, 0f to h.toFloat(), w.toFloat() to h.toFloat()).map { rot(it.first, it.second) }
            val minX = corners.minOf { it.first }
            val minY = corners.minOf { it.second }
            for ((bx, by) in listOf(0f to 0f, 100f to 300f, w.toFloat() to h.toFloat())) {
                val turned = rot(bx, by).let { (it.first - minX) to (it.second - minY) }
                near(DisplayTurn.toUpright(bx, by, w, h, r), turned, "r$r")
            }
        }
    }

    @Test
    fun theViewMatrixScalesTheUprightPictureIntoItsRectangle() {
        // Landscape picture in a 1000x450 rectangle at (40, 600).
        val m = DisplayTurn.uprightMatrix(w, h, 1, left = 40f, top = 600f, width = 1000f, height = 450f)
        near(40f to 600f, m.map(w.toFloat(), 0f), "top-left")
        near(1040f to 1050f, m.map(0f, h.toFloat()), "bottom-right")
        val portrait = DisplayTurn.uprightMatrix(w, h, 0, left = 10f, top = 20f, width = 540f, height = 1200f)
        near(550f to 1220f, portrait.map(w.toFloat(), h.toFloat()), "portrait")
    }

    @Test
    fun theSizeBookkeepingFollowsTheTurn() {
        val start = ScreenTurn(ScreenSize(w, h, 420), rotation = 0)
        assertEquals(ScreenSize(w, h, 420), start.logical)
        val turned = start.turnedTo(1, now = 5_000)
        assertEquals(ScreenSize(2400, 1080, 420), turned.logical)
        assertEquals(5_000, turned.turnedAt)
        assertSame(turned, turned.turnedTo(1, now = 9_000)) // no turn: when it turned stays
        assertSame(turned, turned.turnedTo(7, now = 9_000)) // no rotation: kept
        val back = turned.turnedTo(0, now = 9_000)
        assertEquals(ScreenSize(w, h, 420), back.logical)
        // A resize keeps the rotation; the logical size follows the new natural size.
        assertEquals(ScreenSize(1600, 720, 320), turned.copy(natural = ScreenSize(720, 1600, 320)).logical)
        // What capture delivers (the frame turned by uprightDegrees) has the logical size.
        for (r in 0..3) {
            val sideways = DisplayTurn.uprightDegrees(r) % 180f != 0f
            val delivered = if (sideways) h to w else w to h
            assertEquals(delivered, DisplayTurn.logical(w, h, r), "r$r")
        }
    }
}
