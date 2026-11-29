package app.tapir.agent.ui.chat

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tapir.agent.R
import app.tapir.agent.ui.components.TapirIcons
import app.tapir.agent.ui.theme.TapirTheme

/**
 * The agent's reasoning for one step. Folded it is a single quiet word, so the conversation
 * stays about what was done; tapping it shows the reasoning itself.
 */
@Composable
fun ThoughtLine(thought: ChatItem.Thought, modifier: Modifier = Modifier) {
    val colors = TapirTheme.colors
    var open by rememberSaveable(thought.id) { mutableStateOf(false) }
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Button) { open = !open }
            .animateContentSize()
            .padding(vertical = 2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (open) TapirIcons.ChevronUp else TapirIcons.ChevronDown,
                contentDescription = null,
                tint = colors.textMuted,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.thought_label), style = MaterialTheme.typography.labelMedium, color = colors.textMuted)
        }
        if (open) {
            Row(Modifier.padding(start = 7.dp, top = 6.dp, end = 28.dp)) {
                Box(Modifier.width(2.dp).heightIn(min = 18.dp).background(colors.outline, CircleShape))
                Spacer(Modifier.width(13.dp))
                Text(thought.text, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
            }
        }
    }
}

/**
 * The agent asks before doing something that cannot be taken back. The card shows the piece
 * of the agent screen it is about to tap, framed in the agent's colour like the agent screen
 * itself, and what it wants to do in one sentence. Once answered it folds to a line.
 */
@Composable
fun ConfirmCard(
    confirm: ChatItem.Confirm,
    onAnswer: (ConfirmAnswer) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TapirTheme.colors
    val answer = confirm.answer
    if (answer != null) {
        FoldedLine(
            mark = if (answer == ConfirmAnswer.Denied) colors.stopped else colors.textMuted,
            label = stringResource(ConfirmButtons.answeredLabel(answer)),
            text = confirm.action,
            modifier = modifier,
        )
        return
    }
    val shape = RoundedCornerShape(20.dp)
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface)
            .border(1.5.dp, colors.agent, shape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Tag(stringResource(R.string.confirm_label), colors.agent, colors.agentSoft)
            if (confirm.appLabel != null) {
                Spacer(Modifier.width(8.dp))
                Text(
                    confirm.appLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (confirm.target != null) {
            val frame = RoundedCornerShape(12.dp)
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 150.dp)
                    .clip(frame)
                    .background(colors.surfaceMuted)
                    .border(1.5.dp, colors.agent.copy(alpha = 0.55f), frame),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = confirm.target,
                    contentDescription = stringResource(R.string.confirm_target_description),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.heightIn(max = 150.dp),
                )
            }
        }
        Text(confirm.action, style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
        if (confirm.reason != null) {
            Text(confirm.reason, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
        }
        ConfirmAnswerButtons(confirm, onAnswer)
        // Only while it waits: an answered card folds to a line above.
        ButtonsOnlyNote(stringResource(R.string.confirm_buttons_only))
    }
}

/**
 * The agent has stopped and the screen is the user's: a login, a fingerprint, a protected
 * screen. Drawn in the attention amber, the colour of everything that waits for the user.
 *
 * @param onOpen opens the agent screen so the user can act there. Null where the agent screen
 *   is the real screen (direct control): the user is already looking at it.
 */
@Composable
fun HandOverCard(
    handOver: ChatItem.HandOver,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    onOpen: (() -> Unit)? = null,
) {
    val colors = TapirTheme.colors
    if (!handOver.waiting) {
        FoldedLine(
            mark = colors.textMuted,
            label = stringResource(R.string.handover_done_label),
            text = handOver.title,
            modifier = modifier,
        )
        return
    }
    val shape = RoundedCornerShape(20.dp)
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface)
            .border(1.5.dp, colors.attention, shape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(TapirIcons.Touch, contentDescription = null, tint = colors.attention, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Tag(stringResource(R.string.handover_label), colors.attention, colors.attentionSoft)
        }
        Text(handOver.title, style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
        Text(handOver.body, style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
        Text(stringResource(R.string.handover_privacy), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
        Spacer(Modifier.height(2.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (onOpen != null) {
                TapirButton(stringResource(R.string.handover_open), onOpen, Modifier.weight(1f), icon = TapirIcons.Screen)
            }
            TapirButton(stringResource(R.string.handover_done), onDone, Modifier.weight(1f), filled = true)
        }
    }
}

/**
 * The bar fixed above the chat's input while a task is paused and only needs a go-ahead: why it
 * paused (at most two lines), then Continue and End task. Amber, like everything that waits for
 * the user.
 */
@Composable
fun PauseBarView(reason: String, onContinue: () -> Unit, onEnd: () -> Unit, modifier: Modifier = Modifier) {
    val colors = TapirTheme.colors
    val shape = RoundedCornerShape(20.dp)
    Column(
        modifier
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .fillMaxWidth()
            .clip(shape)
            .background(colors.attentionSoft)
            .border(1.5.dp, colors.attention, shape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            reason,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.textPrimary,
            maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TapirButton(stringResource(R.string.chat_task_stop), onEnd, Modifier.weight(1f))
            TapirButton(stringResource(R.string.chat_task_continue), onContinue, Modifier.weight(1f), filled = true)
        }
    }
}

/** A small rounded label; colour pairs come from who is driving. */
@Composable
internal fun Tag(text: String, color: Color, soft: Color, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        maxLines = 1,
        modifier = modifier
            .clip(CircleShape)
            .background(soft)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

/** What a card becomes once it has been dealt with: a tick, a short label and what it was about. */
@Composable
private fun FoldedLine(mark: Color, label: String, text: String, modifier: Modifier = Modifier) {
    val colors = TapirTheme.colors
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(TapirIcons.Check, contentDescription = null, tint = mark, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, color = mark)
        Spacer(Modifier.width(8.dp))
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = colors.textMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}
