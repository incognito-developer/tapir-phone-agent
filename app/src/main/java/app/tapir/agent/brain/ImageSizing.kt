package app.tapir.agent.brain

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Screenshot sizing for a model. Pure (unit-tested). */
internal object ImageSizing {
    /** Claude: visual tokens are about width * height / 750. */
    const val PIXELS_PER_VISUAL_TOKEN = 750L

    /** JPEG quality of every screenshot: high enough for small text, fixed so equal frames encode equally. */
    const val JPEG_QUALITY = 92

    /**
     * @param maxLongEdge the long edge the model takes without downscaling it itself.
     * @param maxPixels width * height the model takes (from its visual-token budget).
     * @param maxBytes the encoded size the API accepts.
     */
    data class Limits(val maxLongEdge: Int, val maxPixels: Long? = null, val maxBytes: Long? = null)

    /**
     * The size to send: the original unless it breaks [limits]; otherwise scaled down just
     * enough (one factor for both axes, so positions keep their proportions).
     */
    fun fit(width: Int, height: Int, limits: Limits?): Pair<Int, Int> {
        require(width > 0 && height > 0)
        if (limits == null) return width to height
        val long = max(width, height)
        var f = 1.0
        if (long > limits.maxLongEdge) f = limits.maxLongEdge.toDouble() / long
        val pixels = limits.maxPixels
        if (pixels != null && pixels > 0 && width.toLong() * height > pixels) {
            f = minOf(f, sqrt(pixels.toDouble() / (width.toLong() * height)))
        }
        if (f >= 1.0) return width to height
        return scaled(width, height, f)
    }

    /** [width] x [height] times [factor], rounded down so no limit is exceeded, at least 1 px. */
    fun scaled(width: Int, height: Int, factor: Double): Pair<Int, Int> =
        floor(width * factor).toInt().coerceAtLeast(1) to floor(height * factor).toInt().coerceAtLeast(1)

    /** The next, smaller size to try when an encoded frame is over [Limits.maxBytes]. */
    fun smaller(width: Int, height: Int): Pair<Int, Int> = scaled(width, height, 0.85)

    /**
     * A screen point for a point in a screenshot that was scaled from the screen: what `:pilot`
     * does with a model's pixel position (fraction of the image, times the screen size).
     */
    fun toScreen(imageX: Float, imageY: Float, image: Pair<Int, Int>, screen: Pair<Int, Int>): Pair<Float, Float> =
        imageX / image.first * screen.first to imageY / image.second * screen.second

    /** Pixel steps for the black-frame check: about 32 x 32 samples. */
    fun sampleStep(extent: Int): Int = (extent / 32.0).roundToInt().coerceAtLeast(1)
}
