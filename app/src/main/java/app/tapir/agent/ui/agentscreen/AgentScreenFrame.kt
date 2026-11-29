package app.tapir.agent.ui.agentscreen

import kotlin.math.ceil
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.geometry.Rect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.DisposableEffect
import android.view.View
import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.tapir.agent.ui.theme.TapirTheme
import kotlinx.coroutines.delay
import kotlin.math.hypot

/**
 * Marks where the agent just touched. Positions are fractions (0..1) of the screen content,
 * so callers do not need to know the frame's pixel size.
 */
@Stable
class AgentPings {
    internal class Ping(val id: Long, val position: Offset)

    internal val items = mutableStateListOf<Ping>()
    private var nextId = 0L

    fun ping(xFraction: Float, yFraction: Float) {
        items += Ping(nextId++, Offset(xFraction.coerceIn(0f, 1f), yFraction.coerceIn(0f, 1f)))
    }
}

/**
 * Tapir's signature: a border in the state colour, with a light that travels around it only
 * while the agent is acting. Drawn over the content's edge; the content itself is untouched.
 */
@Composable
private fun Modifier.agentBorder(state: AgentScreenState, cornerRadius: Dp, borderWidth: Dp): Modifier {
    val tone = state.tone()
    val color by animateColorAsState(tone.strong, tween(350), label = "borderColor")
    val sweepStrength by animateFloatAsState(
        targetValue = if (state == AgentScreenState.AgentActing) 1f else 0f,
        animationSpec = tween(450),
        label = "sweepStrength",
    )
    val angle by rememberInfiniteTransition(label = "sweep").animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(2800, easing = LinearEasing)),
        label = "sweepAngle",
    )
    return drawWithCache {
        val bw = borderWidth.toPx()
        val r = cornerRadius.toPx()
        val outer = Path().apply {
            addRoundRect(RoundRect(0f, 0f, size.width, size.height, CornerRadius(r)))
        }
        val inner = Path().apply {
            addRoundRect(
                RoundRect(bw, bw, size.width - bw, size.height - bw, CornerRadius((r - bw).coerceAtLeast(0f))),
            )
        }
        val ring = Path.combine(PathOperation.Difference, outer, inner)
        val reach = hypot(size.width, size.height)
        val head = lerp(color, Color.White, 0.6f)
        val sweep = Brush.sweepGradient(
            0.00f to Color.Transparent,
            0.58f to Color.Transparent,
            0.86f to color,
            0.97f to head,
            1.00f to Color.Transparent,
        )
        onDrawWithContent {
            drawContent()
            // Resting border: dimmer while the light is travelling so the light reads.
            drawPath(ring, color, alpha = 1f - 0.55f * sweepStrength)
            if (sweepStrength > 0f) {
                clipPath(ring) {
                    rotate(angle) {
                        drawCircle(sweep, radius = reach, alpha = sweepStrength)
                    }
                }
            }
        }
    }
}

/**
 * The agent's screen is never drawn edge to edge. It always sits inside this frame so it
 * cannot be mistaken for the real app: an inset rounded panel whose border carries the
 * state colour, with a light that travels around the border only while the agent is acting.
 *
 * [content] is the live screen itself (the virtual display view); the frame draws nothing
 * over it except touch pings.
 */
@Composable
fun AgentScreenFrame(
    state: AgentScreenState,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 24.dp,
    borderWidth: Dp = 3.dp,
    pings: AgentPings = remember { AgentPings() },
    content: @Composable BoxScope.() -> Unit,
) {
    val color = state.tone().strong
    Box(modifier.agentBorder(state, cornerRadius, borderWidth)) {
        Box(
            Modifier
                .fillMaxSize()
                .padding(borderWidth)
                .clip(RoundedCornerShape((cornerRadius - borderWidth).coerceAtLeast(0.dp)))
                .background(TapirTheme.colors.surfaceMuted),
        ) {
            content()
            PingLayer(pings, color)
        }
    }
}

/**
 * Direct control's border, laid over the whole display (there the real screen is the agent's
 * screen). It draws only the edge and must sit in a window of its own that takes no touches.
 * Movement means the agent is working, colour that the user is needed ([BorderSignal]):
 *
 * - RUNNING: one light travels round the edge in the agent colour at constant speed, corners
 *   included: a continuous gradient [BorderMotion.LIGHT_SHARE] of the edge long, fading in and
 *   out smoothly at both ends ([BorderMotion.lightAlpha]); no static border.
 * - NEEDS_USER: an amber border that slowly brightens and dims. BLOCKED: a red one, slow pulse.
 * - NONE: nothing (and nothing ticks).
 *
 * The light is drawn per piece of the edge it lies on ([BorderEdge]): a linear gradient along a
 * side, a sweep gradient round a corner's centre (on a circle the angle is proportional to the
 * distance), each with colour stops a few pixels apart taken from the light's shape, so there is
 * no step to see and the speed stays the same in the corners.
 *
 * One ticker, paced by the display's frames: it draws on every [BorderMotion.framesPerDraw]th
 * frame (evenly spaced, following the display's refresh rate), sleeping in between rather than
 * waking on every frame, and places everything by the frame's time, so a late frame does not slow
 * the lap. The time is read only while drawing, so a tick redraws the edge and recomposes nothing;
 * it stops when nothing moves: NONE, [ticking] false (the screen is off) or [motion] false (the
 * system's animations are off, which shows a dim thin static border instead).
 *
 * @param cornerRadius should match the display's own rounded corners.
 */
@Composable
fun AgentScreenBorder(
    signal: BorderSignal,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 28.dp,
    strokeWidth: Dp = 3.dp,
    motion: Boolean = true,
    ticking: Boolean = true,
) {
    val color = signal.tone().strong
    val view = LocalView.current
    // The frame time (System.nanoTime base) of the last frame drawn on.
    val clock = remember { mutableLongStateOf(System.nanoTime()) }
    if (signal != BorderSignal.NONE && motion && ticking) {
        // A hint that this window needs only this many frames a second (Android 15 and later;
        // without it the system judges the rate from how often the window draws).
        DisposableEffect(view) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) view.requestedFrameRate = BorderMotion.FRAMES_PER_SECOND.toFloat()
            onDispose {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) view.requestedFrameRate = View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT
            }
        }
        LaunchedEffect(view) {
            var last = withFrameNanos { it }
            clock.longValue = last
            while (true) {
                // Read every time: the display may change its rate.
                val hz = view.display?.refreshRate ?: DEFAULT_REFRESH_HZ
                val period = (1_000_000_000.0 / hz).toLong()
                val target = last + BorderMotion.framesPerDraw(hz) * period
                // Asleep until half a frame before the frame to draw on, then that frame.
                val sleep = (target - period / 2 - System.nanoTime()) / 1_000_000
                if (sleep > 0) delay(sleep)
                last = withFrameNanos { it }
                clock.longValue = last
            }
        }
    }
    Spacer(
        modifier.fillMaxSize().drawWithCache {
            val width = strokeWidth.toPx()
            val thinWidth = minOf(width, STATIC_WIDTH.toPx())
            fun edgeInset(inset: Float) = Path().apply {
                addRoundRect(
                    RoundRect(inset, inset, size.width - inset, size.height - inset, CornerRadius((cornerRadius.toPx() - inset).coerceAtLeast(0f))),
                )
            }
            val inset = width / 2
            val edge = edgeInset(inset)
            val thinEdge = edgeInset(thinWidth / 2)
            val geometry = BorderEdge(inset, inset, size.width - inset, size.height - inset, (cornerRadius.toPx() - inset).coerceAtLeast(0f))
            val paths = List(8) { Path() }
            val stroke = Stroke(width, cap = StrokeCap.Butt)
            val thin = Stroke(thinWidth)
            val stopSpacing = LIGHT_STOP_SPACING.toPx()
            onDrawBehind {
                if (signal == BorderSignal.NONE || geometry.length <= 0f) return@onDrawBehind
                // The one state read per tick: only this draw runs again.
                val nanos = clock.longValue
                val now = nanos / 1_000_000
                when {
                    !motion -> drawPath(thinEdge, color, alpha = staticAlpha(signal), style = thin)
                    signal == BorderSignal.RUNNING -> {
                        val spans = geometry.light(BorderMotion.headAtNanos(nanos), BorderMotion.LIGHT_SHARE)
                        spans.forEachIndexed { i, span ->
                            val path = paths[i % paths.size]
                            drawLightSpan(span, path, color, stroke, stopSpacing)
                        }
                    }
                    signal == BorderSignal.NEEDS_USER -> drawPath(
                        edge, color, style = stroke,
                        alpha = BorderMotion.pulse(now, BorderMotion.ATTENTION_PERIOD_MILLIS, BorderMotion.ATTENTION_MIN_ALPHA, BorderMotion.ATTENTION_MAX_ALPHA),
                    )
                    else -> drawPath(
                        edge, color, style = stroke,
                        alpha = BorderMotion.pulse(now, BorderMotion.BLOCKED_PERIOD_MILLIS, BorderMotion.BLOCKED_MIN_ALPHA, BorderMotion.BLOCKED_MAX_ALPHA),
                    )
                }
            }
        },
    )
}

/** One piece of the light: its stretch of the edge, stroked with a gradient that follows the light's shape. */
private fun DrawScope.drawLightSpan(span: BorderEdge.Span, path: Path, color: Color, stroke: Stroke, stopSpacing: Float) {
    val n = ceil((span.to - span.from) / stopSpacing).toInt().coerceIn(2, MAX_LIGHT_STOPS)
    fun stopColor(k: Int): Color {
        val u = span.u0 + (span.u1 - span.u0) * k / (n - 1)
        return color.copy(alpha = color.alpha * BorderMotion.lightAlpha(u))
    }
    path.reset()
    when (val p = span.piece) {
        is BorderEdge.Side -> {
            val start = Offset(p.x + p.dx * span.from, p.y + p.dy * span.from)
            val end = Offset(p.x + p.dx * span.to, p.y + p.dy * span.to)
            path.moveTo(start.x, start.y)
            path.lineTo(end.x, end.y)
            val stops = Array(n) { k -> k.toFloat() / (n - 1) to stopColor(k) }
            drawPath(path, Brush.linearGradient(*stops, start = start, end = end), style = stroke)
        }
        is BorderEdge.Corner -> {
            val from = p.degreesAt(span.from)
            val to = p.degreesAt(span.to)
            path.arcTo(Rect(Offset(p.cx, p.cy), p.r), from, to - from, forceMoveTo = true)
            // The sweep starts at 3 o'clock and goes clockwise, like the corners' angles.
            val stops = Array(n) { k -> ((from + (to - from) * k / (n - 1)) / 360f).coerceIn(0f, 1f) to stopColor(k) }
            drawPath(path, Brush.sweepGradient(*stops, center = Offset(p.cx, p.cy)), style = stroke)
        }
    }
}

/** Colour stops of the light at most this far apart: no step to see even where it changes fastest. */
private val LIGHT_STOP_SPACING = 6.dp

/** Stops per piece at most (a long side at 6 dp spacing needs fewer than this). */
private const val MAX_LIGHT_STOPS = 160

/** Until the window knows its display. */
private const val DEFAULT_REFRESH_HZ = 60f

/** The static border's width when the system's animations are off. */
private val STATIC_WIDTH = 2.dp

private fun staticAlpha(signal: BorderSignal): Float = when (signal) {
    BorderSignal.RUNNING -> BorderMotion.STATIC_RUNNING_ALPHA
    BorderSignal.NEEDS_USER -> BorderMotion.STATIC_ATTENTION_ALPHA
    BorderSignal.BLOCKED -> BorderMotion.STATIC_BLOCKED_ALPHA
    BorderSignal.NONE -> 0f
}

@Composable
private fun BoxScope.PingLayer(pings: AgentPings, color: Color) {
    pings.items.forEach { ping ->
        key(ping.id) {
            val progress = remember { Animatable(0f) }
            LaunchedEffect(Unit) {
                progress.animateTo(1f, tween(750, easing = FastOutSlowInEasing))
                pings.items.remove(ping)
            }
            Canvas(Modifier.matchParentSize()) {
                val center = Offset(ping.position.x * size.width, ping.position.y * size.height)
                val p = progress.value
                val radius = 9.dp.toPx() + 26.dp.toPx() * p
                drawCircle(color, radius = radius, center = center, alpha = 0.22f * (1f - p))
                drawCircle(color, radius = radius, center = center, alpha = 1f - p, style = Stroke(2.dp.toPx()))
                drawCircle(color, radius = 5.dp.toPx(), center = center, alpha = 1f - p)
            }
        }
    }
}

/**
 * The words that go with the frame: who is driving, and which app is on the screen.
 * The dot breathes while the agent is acting.
 */
@Composable
fun AgentScreenLabel(
    state: AgentScreenState,
    appLabel: String?,
    modifier: Modifier = Modifier,
) {
    val tone = state.tone()
    val breathe by rememberInfiniteTransition(label = "dot").animateFloat(
        initialValue = 1f,
        targetValue = 0.35f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "dotAlpha",
    )
    Row(
        modifier
            .clip(CircleShape)
            .background(tone.soft)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(8.dp)
                .graphicsLayer { alpha = if (state == AgentScreenState.AgentActing) breathe else 1f }
                .background(tone.strong, CircleShape),
        )
        Spacer(Modifier.width(8.dp))
        val text = stringResource(state.label) + if (appLabel != null) " · $appLabel" else ""
        Text(
            text = text,
            color = tone.strong,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
