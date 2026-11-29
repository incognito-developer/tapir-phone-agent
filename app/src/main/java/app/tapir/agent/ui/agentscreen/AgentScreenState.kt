package app.tapir.agent.ui.agentscreen

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import app.tapir.agent.R
import app.tapir.agent.ui.theme.TapirTheme

/**
 * Who is driving the agent's virtual screen right now. Its tone: the agent colour while acting,
 * neutral while standing by, amber while the user holds the screen (the agent waits for it back),
 * red once stopped. Direct control's border uses [BorderSignal] in the same colours.
 *
 * @property label full wording, shown above the agent screen.
 * @property shortLabel compact wording for the pill on the chat screen.
 */
enum class AgentScreenState(
    @param:StringRes val label: Int,
    @param:StringRes val shortLabel: Int,
) {
    /** The agent is tapping and typing. The frame's light sweeps. */
    AgentActing(R.string.screen_state_acting, R.string.screen_state_acting_short),

    /** A screen exists but nothing is driving it. */
    Idle(R.string.screen_state_idle, R.string.screen_state_idle_short),

    /** The user took over; the agent is paused until they hand it back. */
    UserControl(R.string.screen_state_user, R.string.screen_state_user_short),

    /** The task was stopped. */
    Stopped(R.string.screen_state_stopped, R.string.screen_state_stopped_short),
}

@Immutable
data class StateTone(val strong: Color, val soft: Color)

@Composable
@ReadOnlyComposable
fun AgentScreenState.tone(): StateTone {
    val c = TapirTheme.colors
    return when (this) {
        AgentScreenState.AgentActing -> StateTone(c.agent, c.agentSoft)
        AgentScreenState.Idle -> StateTone(c.idle, c.idleSoft)
        // Amber like every "the agent waits for you" (green is the user's own words, not a status).
        AgentScreenState.UserControl -> StateTone(c.attention, c.attentionSoft)
        AgentScreenState.Stopped -> StateTone(c.stopped, c.stoppedSoft)
    }
}

/**
 * What direct control's border and capsule signal. Movement means the agent is working; colour
 * appears only when the user is needed. See app.tapir.agent.overlay.directSignal.
 */
enum class BorderSignal {
    /** A task runs (also while the model thinks): one light travels round the edge, agent colour. */
    RUNNING,

    /** The agent waits for the user (confirmation, question, hand-over, any pause): amber, slowly brightening and dimming. */
    NEEDS_USER,

    /** The agent cannot see the screen: red, slow pulse. */
    BLOCKED,

    /** No task: no border, a neutral capsule. */
    NONE,
}

@Composable
@ReadOnlyComposable
fun BorderSignal.tone(): StateTone {
    val c = TapirTheme.colors
    return when (this) {
        BorderSignal.RUNNING -> StateTone(c.agent, c.agentSoft)
        BorderSignal.NEEDS_USER -> StateTone(c.attention, c.attentionSoft)
        BorderSignal.BLOCKED -> StateTone(c.stopped, c.stoppedSoft)
        BorderSignal.NONE -> StateTone(c.idle, c.idleSoft)
    }
}
