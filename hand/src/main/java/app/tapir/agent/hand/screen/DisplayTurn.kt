package app.tapir.agent.hand.screen

/**
 * How a virtual display that turns with its content (VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT)
 * relates to the frames it renders. Pure (unit-tested).
 *
 * The display keeps its natural (portrait) size; an app that asks for landscape makes the window
 * manager turn it to [rotation] 1 or 3 (Surface.ROTATION_90 / _270). Then:
 *  - its logical size, what apps, accessibility bounds and injected touches use, is the natural
 *    size turned ([logical]): 2400x1080 for a 1080x2400 display;
 *  - the frames keep the natural size, with the picture turned in them as for a physical screen
 *    held turned (LogicalDisplay projection): [toUpright] / [uprightMatrix] turn it back;
 *  - touches are injected in logical coordinates (input injection works in the logical display
 *    space on every release), so a point on the upright picture is injected as it is.
 *
 * Rotations are Surface.ROTATION_* values 0..3; anything else is not a rotation ([valid]).
 */
object DisplayTurn {
    fun valid(rotation: Int): Boolean = rotation in 0..3

    private fun sideways(rotation: Int) = rotation == 1 || rotation == 3

    /** The logical size of a display of natural size [w]x[h] at [rotation]: what apps and touches use. */
    fun logical(w: Int, h: Int, rotation: Int): Pair<Int, Int> = if (sideways(rotation)) h to w else w to h

    /** Where the frame pixel ([bx], [by]) of a [w]x[h] frame is on the upright picture at [rotation]. */
    fun toUpright(bx: Float, by: Float, w: Int, h: Int, rotation: Int): Pair<Float, Float> = when (rotation) {
        1 -> by to w - bx
        2 -> w - bx to h - by
        3 -> h - by to bx
        else -> bx to by
    }

    /** The inverse of [toUpright]: where the upright (logical) point ([x], [y]) is in the frame. */
    fun toFrame(x: Float, y: Float, w: Int, h: Int, rotation: Int): Pair<Float, Float> = when (rotation) {
        1 -> w - y to x
        2 -> w - x to h - y
        3 -> y to h - x
        else -> x to y
    }

    /** Degrees (clockwise) that turn a frame upright at [rotation], for Matrix.setRotate. */
    fun uprightDegrees(rotation: Int): Float = when (rotation) {
        1 -> 270f
        2 -> 180f
        3 -> 90f
        else -> 0f
    }

    /**
     * Matrix.setValues values that map frame pixels of a [w]x[h] frame at [rotation] onto the
     * upright picture, scaled into the rectangle at ([left], [top]) of [width]x[height].
     */
    fun uprightMatrix(w: Int, h: Int, rotation: Int, left: Float = 0f, top: Float = 0f, width: Float? = null, height: Float? = null): FloatArray {
        val (lw, lh) = logical(w, h, rotation)
        val sx = (width ?: lw.toFloat()) / lw
        val sy = (height ?: lh.toFloat()) / lh
        // Upright x' = a*bx + b*by + c, y' = d*bx + e*by + f (see toUpright).
        val (a, b, c, d, e, f) = when (rotation) {
            1 -> Six(0f, 1f, 0f, -1f, 0f, w.toFloat())
            2 -> Six(-1f, 0f, w.toFloat(), 0f, -1f, h.toFloat())
            3 -> Six(0f, -1f, h.toFloat(), 1f, 0f, 0f)
            else -> Six(1f, 0f, 0f, 0f, 1f, 0f)
        }
        return floatArrayOf(a * sx, b * sx, c * sx + left, d * sy, e * sy, f * sy + top, 0f, 0f, 1f)
    }

    private data class Six(val a: Float, val b: Float, val c: Float, val d: Float, val e: Float, val f: Float)

    /** Clamps a logical point to a display of logical size [w]x[h] (the hand's touch fallbacks). */
    fun clamp(x: Float, y: Float, w: Int, h: Int): Pair<Float, Float> =
        x.coerceIn(0f, (w - 1).toFloat()) to y.coerceIn(0f, (h - 1).toFloat())
}
