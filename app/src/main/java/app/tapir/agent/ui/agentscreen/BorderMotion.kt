package app.tapir.agent.ui.agentscreen

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * The numbers behind direct control's border ([AgentScreenBorder]): how often it is drawn, the
 * travelling light's lap and shape, the pulses. Pure (time in, positions and alphas out), so it is
 * unit-tested and easy to tune.
 */
object BorderMotion {
    /**
     * Redraws a second of every border motion (the light and both pulses); one ticker drives them,
     * paced by the display's frames ([framesPerDraw]). The one number to change for a faster rate.
     */
    const val FRAMES_PER_SECOND = 30

    /** One lap of the travelling light round the screen's edge. */
    const val LAP_MILLIS = 8_000L

    /** The light's length as a share of the edge's length: one light going round, not a lit border. */
    const val LIGHT_SHARE = 0.36f

    /**
     * Where along the light (tail end = 0, front = 1) it is brightest: a raised cosine rises from
     * the tail up to here and falls to the front after it, smooth at both ends and at the top.
     */
    const val PEAK = 0.7f

    /** Amber: brightens and dims once in this long, between these alphas. */
    const val ATTENTION_PERIOD_MILLIS = 3_000L
    const val ATTENTION_MIN_ALPHA = 0.25f
    const val ATTENTION_MAX_ALPHA = 0.85f

    /** Red: a slow pulse. */
    const val BLOCKED_PERIOD_MILLIS = 2_000L
    const val BLOCKED_MIN_ALPHA = 0.3f
    const val BLOCKED_MAX_ALPHA = 0.95f

    /** Animations off (animator duration scale 0): a thin static border at these alphas instead of motion. */
    const val STATIC_RUNNING_ALPHA = 0.45f
    const val STATIC_ATTENTION_ALPHA = 0.7f
    const val STATIC_BLOCKED_ALPHA = 0.8f

    /**
     * Draw on every Nth frame of a display refreshing [refreshHz] times a second: evenly spaced,
     * as close to [FRAMES_PER_SECOND] as the display allows (2 at 60 Hz, 3 at 90, 4 at 120); at least 1.
     */
    fun framesPerDraw(refreshHz: Float): Int =
        if (refreshHz.isNaN() || refreshHz <= 0f) 1 else (refreshHz / FRAMES_PER_SECOND).roundToInt().coerceAtLeast(1)

    /** Where the light's front is at [nowMillis], as a share (0 until 1) of the edge from its start. */
    fun headAt(nowMillis: Long): Float = (Math.floorMod(nowMillis, LAP_MILLIS)).toFloat() / LAP_MILLIS

    /** The same from a frame time in nanoseconds (no rounding to whole milliseconds). */
    fun headAtNanos(nowNanos: Long): Float {
        val lap = LAP_MILLIS * 1_000_000L
        return (Math.floorMod(nowNanos, lap).toDouble() / lap).toFloat()
    }

    /** The light's alpha at [u] along it (0 = tail end, 1 = front): 0 at both ends, 1 at [PEAK], no corners. */
    fun lightAlpha(u: Float): Float = when {
        u <= 0f || u >= 1f -> 0f
        u <= PEAK -> (0.5 - 0.5 * cos(PI * u / PEAK)).toFloat()
        else -> (0.5 + 0.5 * cos(PI * (u - PEAK) / (1f - PEAK))).toFloat()
    }

    /** A pulse's alpha at [nowMillis]: starts at [min], up to [max] at half the period, smooth (cosine). */
    fun pulse(nowMillis: Long, periodMillis: Long, min: Float, max: Float): Float {
        val t = Math.floorMod(nowMillis, periodMillis).toDouble() / periodMillis
        return (min + (max - min) * (0.5 - 0.5 * cos(2 * PI * t))).toFloat()
    }
}

/**
 * The border's edge, a rounded rectangle, as four straight sides and four quarter circles,
 * measured clockwise from the left end of the top side; [length] is the whole way round. Pure, so
 * the light can be laid along it at constant speed, corners included: on a side the distance
 * runs straight, on a corner it is the radius times the angle.
 */
class BorderEdge(left: Float, top: Float, right: Float, bottom: Float, radius: Float) {
    sealed interface Piece {
        /** Distance along the edge where it starts, and its length. */
        val start: Float
        val length: Float
    }

    /** From ([x], [y]) in direction ([dx], [dy]) (one of the four axes). */
    data class Side(override val start: Float, override val length: Float, val x: Float, val y: Float, val dx: Float, val dy: Float) : Piece

    /** A quarter circle round ([cx], [cy]), clockwise from [fromDegrees] (0 = right, 90 = down). */
    data class Corner(override val start: Float, override val length: Float, val cx: Float, val cy: Float, val r: Float, val fromDegrees: Float) : Piece {
        fun degreesAt(local: Float): Float = fromDegrees + (local / r) * (180f / PI.toFloat())
    }

    /** The part [from]..[to] (local distances) of [piece]; [u0]..[u1]: where along the light they are. */
    data class Span(val piece: Piece, val from: Float, val to: Float, val u0: Float, val u1: Float)

    val pieces: List<Piece>
    val length: Float

    init {
        val r = radius.coerceIn(0f, minOf(right - left, bottom - top) / 2f)
        val w = (right - left - 2 * r).coerceAtLeast(0f)
        val h = (bottom - top - 2 * r).coerceAtLeast(0f)
        val arc = (PI / 2 * r).toFloat()
        val list = ArrayList<Piece>(8)
        var at = 0f
        fun add(make: (Float) -> Piece) {
            val p = make(at)
            if (p.length > 0f) list += p
            at += p.length
        }
        add { Side(it, w, left + r, top, 1f, 0f) }
        add { Corner(it, arc, right - r, top + r, r, 270f) }
        add { Side(it, h, right, top + r, 0f, 1f) }
        add { Corner(it, arc, right - r, bottom - r, r, 0f) }
        add { Side(it, w, right - r, bottom, -1f, 0f) }
        add { Corner(it, arc, left + r, bottom - r, r, 90f) }
        add { Side(it, h, left, bottom - r, 0f, -1f) }
        add { Corner(it, arc, left + r, top + r, r, 180f) }
        pieces = list
        length = at
    }

    /**
     * The light whose front is at [front] (a share of the edge) and whose length is [share] of
     * the edge, cut into the pieces it lies on, wrapping round the start. The spans follow each
     * other along the light without gaps.
     */
    fun light(front: Float, share: Float): List<Span> {
        if (length <= 0f) return emptyList()
        val lightLength = share * length
        val head = front * length
        val tail = head - lightLength
        val spans = ArrayList<Span>(6)
        for (lap in -1..1) {
            val shift = lap * length
            for (p in pieces) {
                val a = maxOf(tail, p.start + shift)
                val b = minOf(head, p.start + p.length + shift)
                if (b <= a) continue
                spans += Span(p, a - p.start - shift, b - p.start - shift, (a - tail) / lightLength, (b - tail) / lightLength)
            }
        }
        return spans.sortedBy { it.u0 }
    }
}
