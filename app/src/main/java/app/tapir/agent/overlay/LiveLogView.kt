package app.tapir.agent.overlay

import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tapir.agent.R
import app.tapir.agent.TapirApp
import app.tapir.agent.chat.ResumeOffer
import app.tapir.agent.ui.theme.TapirTheme
import kotlinx.coroutines.delay

/**
 * The live log's content (see [LiveLog]), drawn like cinema subtitles: no box, lines of semibold
 * text with a 3 dp black outline and a soft black shadow, so they read over any screen. Like a
 * chat, what the user said keeps to the right and what the agent said and did to the left of a
 * band [MAX_WIDTH_SHARE] of the screen wide; the waiting line is centred.
 * What the agent said is 18 sp white; the agent's steps are a size smaller (16 sp), in a dimmer
 * grey, behind "▸"; what the user said is in the user's green; the waiting line is the amber of
 * a border that waits for the user, and so is a stopped capsule's status; a hand-over's reason is
 * white and centred above its waiting line. At most two lines per entry, three for a hand-over's
 * reason. Draws nothing when there is nothing to say.
 */
@Composable
internal fun LiveLogPane() {
    val app = TapirApp.from(LocalContext.current)
    val items by app.chat.items.collectAsState()
    val state by app.core.state.collectAsState()
    val pilot by app.pilot.state.collectAsState()
    val openChat = stringResource(R.string.floating_log_needs_answer)
    val yourTurn = stringResource(R.string.floating_log_handover, stringResource(R.string.handover_done))
    // A stopped capsule shows buttons only; its status is said here instead (not for a hand-over).
    val capsuleStatus = statusText(floatingStatus(state, items, pilot))
    val status = capsuleStatus.takeIf { logShowsStatus(ResumeOffer.of(directPaused(state), items)) }
    val line = waitingLine(awaiting(items, pilot), statusShown = status != null)
    val waiting = line != null
    val waitingText = when (line) {
        WaitingLine.HAND_OVER -> yourTurn
        WaitingLine.OPEN_CHAT, null -> openChat
    }
    val question = asksQuestion(pilot)
    val log = remember { LiveLog() }
    var shown by remember { mutableStateOf(Shown(0L, emptyList())) }
    LaunchedEffect(items, waitingText, status, waiting, question) {
        val now = SystemClock.uptimeMillis()
        shown = Shown(now, log.update(items, waitingText, now, status, waiting, question))
    }
    // Wakes up only when a line starts to fade or goes.
    LaunchedEffect(shown) {
        val next = log.nextChange(shown.now) ?: return@LaunchedEffect
        delay((next - SystemClock.uptimeMillis()).coerceAtLeast(0))
        val now = SystemClock.uptimeMillis()
        shown = Shown(now, log.visible(now))
    }
    if (shown.lines.isEmpty()) return
    // The dark palette's green and amber: light enough for the black outline.
    TapirTheme(dark = true) {
        val maxWidth = (LocalConfiguration.current.screenWidthDp * MAX_WIDTH_SHARE).dp
        // As wide as the band always (the window takes no touches), so the sides show.
        Column(
            modifier = Modifier.width(maxWidth).clearAndSetSemantics { },
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for (line in shown.lines) {
                key(line.key) {
                    LogLine(line, fading = log.fading(line, shown.now), Modifier.align(line.side.alignment))
                }
            }
        }
    }
}

private data class Shown(val now: Long, val lines: List<LiveLog.Line>)

private val LiveLog.Side.alignment: Alignment.Horizontal
    get() = when (this) {
        LiveLog.Side.START -> Alignment.Start
        LiveLog.Side.CENTER -> Alignment.CenterHorizontally
        LiveLog.Side.END -> Alignment.End
    }

private val LiveLog.Side.textAlign: TextAlign
    get() = when (this) {
        LiveLog.Side.START -> TextAlign.Start
        LiveLog.Side.CENTER -> TextAlign.Center
        LiveLog.Side.END -> TextAlign.End
    }

@Composable
private fun LogLine(line: LiveLog.Line, fading: Boolean, modifier: Modifier = Modifier) {
    val alpha by animateFloatAsState(if (fading) 0f else 1f, tween(LiveLog.FADE_MILLIS.toInt()), label = "fade")
    val fill = when (line.kind) {
        LiveLog.Kind.USER -> TapirTheme.colors.user
        LiveLog.Kind.WAITING, LiveLog.Kind.STATUS -> TapirTheme.colors.attention
        // Opaque, not white with alpha: the outline under it would show through.
        LiveLog.Kind.STEP -> STEP_FILL
        LiveLog.Kind.AGENT, LiveLog.Kind.HAND_OVER -> Color.White
    }
    val step = line.kind == LiveLog.Kind.STEP
    val base = MaterialTheme.typography.bodyLarge.copy(
        fontSize = if (step) 16.sp else 18.sp,
        lineHeight = if (step) 22.sp else 24.sp,
        fontWeight = FontWeight.SemiBold,
        textAlign = line.side.textAlign,
    )
    val strokePx = with(LocalDensity.current) { OUTLINE_WIDTH.toPx() }
    // The same text twice, exactly on top of each other: the black outline, then the fill with
    // a soft shadow (the stroke is centred on the glyph edge, so it is drawn twice as wide).
    Box(modifier.alpha(alpha), contentAlignment = Alignment.Center) {
        OutlinedLayer(line.shownText, line.maxLines, base.copy(color = Color.Black, drawStyle = Stroke(width = strokePx * 2, join = StrokeJoin.Round)))
        OutlinedLayer(line.shownText, line.maxLines, base.copy(color = fill, shadow = Shadow(Color.Black.copy(alpha = 0.6f), Offset(0f, 2f), blurRadius = 10f)))
    }
}

@Composable
private fun OutlinedLayer(text: String, maxLines: Int, style: TextStyle) {
    Text(text, style = style, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

private val OUTLINE_WIDTH = 3.dp

/** The steps' fill: a light grey, dimmer than the agent's white words. */
private val STEP_FILL = Color(0xFFB9BCC2)
private const val MAX_WIDTH_SHARE = 0.9f
