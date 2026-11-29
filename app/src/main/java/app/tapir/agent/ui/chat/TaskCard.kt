package app.tapir.agent.ui.chat

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tapir.agent.R
import app.tapir.agent.ui.components.TapirIcons
import app.tapir.agent.ui.components.TapirSpinner
import app.tapir.agent.ui.theme.TapirTheme

/** How many of the latest steps a running task shows. Older ones are still there after it ends. */
private const val VISIBLE_RUNNING_STEPS = 3

/**
 * A task in the conversation.
 *
 * Running: the latest steps as sentences, the current one marked as in progress, and beside
 * them a small live picture of the agent's screen when [preview] is given. Tapping it opens
 * the agent screen.
 *
 * Finished: one quiet line. Tapping it unfolds every step, so the user can see what was done.
 *
 * Folding ([foldsToLatest], the floating panel over the real screen): running or finished, it
 * shows only its latest step, and a tap shows them all (and folds them again).
 *
 * @param preview the live agent screen, drawn small. Null when there is no screen to show
 *   (direct control, where the real screen is the agent's screen).
 */
@Composable
fun TaskCard(
    task: ChatItem.Task,
    modifier: Modifier = Modifier,
    onOpen: (() -> Unit)? = null,
    preview: (@Composable BoxScope.() -> Unit)? = null,
    foldsToLatest: Boolean = false,
) {
    val colors = TapirTheme.colors
    var unfolded by rememberSaveable(task.id) { mutableStateOf(false) }
    val shape = RoundedCornerShape(20.dp)
    val click: (() -> Unit)? = if (task.running && !foldsToLatest) onOpen else ({ unfolded = !unfolded })
    val folds = foldsToLatest || !task.running

    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, if (task.running) colors.agent.copy(alpha = 0.45f) else colors.outline, shape)
            .then(if (click != null) Modifier.clickable(role = Role.Button, onClick = click) else Modifier)
            .animateContentSize()
            .padding(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        if (task.running && preview != null) {
            Box(
                Modifier
                    .width(58.dp)
                    .aspectRatio(9f / 19.5f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.surfaceMuted)
                    .border(1.5.dp, colors.agent, RoundedCornerShape(10.dp)),
                content = preview,
            )
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!task.running) {
                    Icon(TapirIcons.Check, contentDescription = null, tint = colors.textMuted, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    task.title,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (task.running) colors.textPrimary else colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (folds && task.steps.isNotEmpty()) {
                    if (!task.running) {
                        Text(
                            pluralStringResource(R.plurals.task_steps, task.steps.size, task.steps.size),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.textMuted,
                        )
                        Spacer(Modifier.width(2.dp))
                    }
                    Icon(
                        if (unfolded) TapirIcons.ChevronUp else TapirIcons.ChevronDown,
                        contentDescription = null,
                        tint = colors.textMuted,
                        modifier = Modifier.size(18.dp),
                    )
                } else if (task.running && onOpen != null) {
                    Icon(TapirIcons.ChevronRight, contentDescription = null, tint = colors.textMuted, modifier = Modifier.size(18.dp))
                }
            }
            shownSteps(task, unfolded, foldsToLatest).forEach { StepLine(it, running = task.running) }
            if (!task.running && unfolded && task.footnote != null) {
                Text(task.footnote, style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
            }
        }
    }
}

/**
 * The steps a task card shows. In the conversation: a running task its latest
 * [VISIBLE_RUNNING_STEPS], a finished one none until [unfolded]. Folding to the latest
 * ([foldsToLatest]): the latest step until [unfolded], then all. Pure (unit-tested).
 */
internal fun shownSteps(task: ChatItem.Task, unfolded: Boolean, foldsToLatest: Boolean): List<TaskStep> = when {
    unfolded && (foldsToLatest || !task.running) -> task.steps
    foldsToLatest -> task.steps.takeLast(1)
    task.running -> task.steps.takeLast(VISIBLE_RUNNING_STEPS)
    else -> emptyList()
}

@Composable
private fun StepLine(step: TaskStep, running: Boolean) {
    val colors = TapirTheme.colors
    val current = running && !step.done
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
            if (current) {
                TapirSpinner(colors.agent, size = 13.dp)
            } else {
                Icon(TapirIcons.Check, contentDescription = null, tint = colors.textMuted, modifier = Modifier.size(13.dp))
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            step.text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (current) colors.textPrimary else colors.textSecondary,
        )
    }
}
