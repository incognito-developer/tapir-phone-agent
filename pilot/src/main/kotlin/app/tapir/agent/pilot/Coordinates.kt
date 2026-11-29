package app.tapir.agent.pilot

import kotlin.math.roundToInt

/** A point in fractions of the screen: (0, 0) top left, (1, 1) bottom right. */
internal data class Point(val x: Float, val y: Float)

/**
 * Converts between the model's coordinates and `:pilot`'s fractions. A model value is valid when
 * it lies on the image: 0..width / 0..height pixels, or 0..1000.
 */
internal object Coordinates {
    private const val NORMALISED_MAX = 1000.0

    /** The fraction for one axis, or null when [value] is off the image or not finite. */
    fun toFraction(value: Double, convention: CoordinateConvention, imageExtent: Int): Float? {
        if (!value.isFinite()) return null
        val max = when (convention) {
            CoordinateConvention.PIXELS -> imageExtent.toDouble()
            CoordinateConvention.NORMALISED_1000, CoordinateConvention.BOX_1000 -> NORMALISED_MAX
        }
        if (max <= 0.0 || value < 0.0 || value > max) return null
        return (value / max).toFloat()
    }

    /** The model's value for a fraction (rounded to whole units). */
    fun fromFraction(fraction: Float, convention: CoordinateConvention, imageExtent: Int): Int {
        val f = fraction.coerceIn(0f, 1f).toDouble()
        return when (convention) {
            CoordinateConvention.PIXELS -> (f * imageExtent).roundToInt()
            CoordinateConvention.NORMALISED_1000, CoordinateConvention.BOX_1000 -> (f * NORMALISED_MAX).roundToInt()
        }
    }

    /**
     * The centre of a box `[ymin, xmin, ymax, xmax]` on the 0..1000 scale, or null when a value is
     * off the scale or a minimum exceeds its maximum.
     */
    fun boxCentre(ymin: Double, xmin: Double, ymax: Double, xmax: Double): Point? {
        val v = listOf(ymin, xmin, ymax, xmax)
        if (v.any { !it.isFinite() || it < 0.0 || it > NORMALISED_MAX } || ymin > ymax || xmin > xmax) return null
        return Point(((xmin + xmax) / 2 / NORMALISED_MAX).toFloat(), ((ymin + ymax) / 2 / NORMALISED_MAX).toFloat())
    }

    /** How far a [CoordinateConvention.BOX_1000] swipe moves, as a fraction of the screen. */
    const val BOX_SWIPE_DISTANCE = 0.4f
    private const val EDGE = 0.02f

    /** Where a box swipe from [from] in [direction] (up, down, left, right) ends; null for another direction. */
    fun swipeEnd(from: Point, direction: String): Point? {
        val d = BOX_SWIPE_DISTANCE
        val to = when (direction.lowercase()) {
            "up" -> Point(from.x, from.y - d)
            "down" -> Point(from.x, from.y + d)
            "left" -> Point(from.x - d, from.y)
            "right" -> Point(from.x + d, from.y)
            else -> return null
        }
        return Point(to.x.coerceIn(EDGE, 1 - EDGE), to.y.coerceIn(EDGE, 1 - EDGE))
    }

    /** Screen pixels for a fraction, kept on the screen (0..extent-1). */
    fun toScreen(fraction: Float, screenExtent: Int): Float =
        (fraction * screenExtent).coerceIn(0f, (screenExtent - 1).coerceAtLeast(0).toFloat())
}
