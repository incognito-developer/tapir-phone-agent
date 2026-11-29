package app.tapir.agent.ui.agentscreen

import androidx.compose.foundation.background
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tapir.agent.R
import app.tapir.agent.ui.chat.IconTap
import app.tapir.agent.ui.chat.TapirButton
import app.tapir.agent.ui.components.TapirIcons
import app.tapir.agent.ui.theme.TapirTheme

/**
 * The agent's screen, opened from the chat pill or the ongoing notification.
 *
 * Three things together say "this is the agent's screen, not the real app": the screen is
 * inset inside a frame, the frame's light travels while the agent acts, and the label on top
 * names who is driving and which app is shown.
 *
 * @param screen the live virtual display. It fills the frame.
 * @param screenAspectRatio width / height of the virtual display.
 * @param blocked why the agent cannot see the screen right now (shown in the stopped tone where
 *   the next action goes, when there is none); null when it can.
 */
@Composable
fun AgentScreen(
    state: AgentScreenState,
    appLabel: String?,
    nextAction: String?,
    onClose: () -> Unit,
    onTakeOver: () -> Unit,
    onHandBack: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    pings: AgentPings = remember { AgentPings() },
    screenAspectRatio: Float = 9f / 19.5f,
    blocked: String? = null,
    screen: @Composable BoxScope.() -> Unit,
) {
    val colors = TapirTheme.colors
    Column(
        modifier
            .fillMaxSize()
            .background(colors.canvas)
            .safeDrawingPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
            IconTap(
                TapirIcons.ChevronDown,
                stringResource(R.string.cd_close_screen),
                onClose,
                Modifier.align(Alignment.CenterStart),
            )
            AgentScreenLabel(
                state,
                appLabel,
                Modifier.align(Alignment.Center).padding(horizontal = 56.dp),
            )
        }

        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 28.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            AgentScreenFrame(
                state = state,
                pings = pings,
                modifier = Modifier.aspectRatio(screenAspectRatio, matchHeightConstraintsFirst = true),
                content = screen,
            )
        }

        Text(
            text = if (nextAction != null) stringResource(R.string.next_action, nextAction) else blocked.orEmpty(),
            color = if (nextAction == null && blocked != null) colors.stopped else colors.textSecondary,
            style = MaterialTheme.typography.labelMedium,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 40.dp)
                .padding(horizontal = 28.dp, vertical = 4.dp),
        )

        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, bottom = 14.dp, top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (state) {
                AgentScreenState.AgentActing, AgentScreenState.Idle -> {
                    TapirButton(
                        stringResource(R.string.action_take_over),
                        onTakeOver,
                        Modifier.weight(1f),
                        icon = TapirIcons.Touch,
                    )
                    TapirButton(
                        stringResource(R.string.action_stop),
                        onStop,
                        Modifier.weight(1f),
                        icon = TapirIcons.Stop,
                    )
                }

                AgentScreenState.UserControl -> {
                    TapirButton(
                        stringResource(R.string.action_hand_back),
                        onHandBack,
                        Modifier.weight(1.6f),
                        filled = true,
                    )
                    TapirButton(
                        stringResource(R.string.action_stop),
                        onStop,
                        Modifier.weight(1f),
                        icon = TapirIcons.Stop,
                    )
                }

                AgentScreenState.Stopped -> {
                    TapirButton(
                        stringResource(R.string.action_close),
                        onClose,
                        Modifier.weight(1f),
                        filled = true,
                    )
                }
            }
        }
    }
}

/**
 * Laid over the live virtual screen while no app is on it, instead of the bare black picture:
 * the same black ground, one centred line in the dark palette's muted text. [compact]: the PiP
 * window's few words. The text shrinks to fit a narrow frame (the viewer turned sideways). Takes
 * no touches: while the user has control they still go to the screen underneath, where nothing
 * is there to take them. A screen reader reads it, and says it when it appears.
 */
@Composable
fun NoAppOnScreen(compact: Boolean, modifier: Modifier = Modifier) {
    val text = stringResource(if (compact) R.string.agent_screen_empty_short else R.string.agent_screen_empty)
    TapirTheme(dark = true) {
        val style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.bodyMedium
        Box(
            modifier
                .fillMaxSize()
                .background(Color.Black)
                .padding(horizontal = if (compact) 6.dp else 20.dp, vertical = if (compact) 4.dp else 16.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = text,
                style = style.copy(color = TapirTheme.colors.textMuted, textAlign = TextAlign.Center),
                autoSize = TextAutoSize.StepBased(
                    minFontSize = if (compact) 8.sp else 11.sp,
                    maxFontSize = style.fontSize,
                    stepSize = 0.5.sp,
                ),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}
