package app.tapir.agent.ui.history

import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tapir.agent.R
import app.tapir.agent.chat.ConversationHeader
import app.tapir.agent.ui.chat.IconTap
import app.tapir.agent.ui.chat.Tag
import app.tapir.agent.ui.components.TapirIcons
import app.tapir.agent.ui.setup.EmptyTab
import app.tapir.agent.ui.theme.TapirTheme
import java.time.ZoneId

/**
 * The conversations, newest first: title, when it last changed, and its tasks, tokens and
 * estimated cost. A tap opens one, to read or continue; the open one is marked. The bin button
 * at the row's end, a long press or the accessibility action "Delete conversation" asks
 * [onDelete], which confirms first.
 */
@Composable
internal fun HistorySection(
    conversations: List<ConversationHeader>,
    current: String,
    onOpen: (String) -> Unit,
    onDelete: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (conversations.isEmpty()) {
        EmptyTab(R.string.history_empty_title, R.string.history_empty_body, modifier)
        return
    }
    val resources = LocalContext.current.resources
    val locale = LocalConfiguration.current.locales[0]
    val words = remember(resources, locale) { ResourceConversationWords(resources) }
    val zone = remember { ZoneId.systemDefault() }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(conversations, key = { it.id }) { h ->
            ConversationRow(
                header = h,
                time = historyDateTime(h.updatedAtMillis, locale, zone),
                meta = conversationMeta(h, words),
                isCurrent = h.id == current,
                onOpen = { onOpen(h.id) },
                onDelete = { onDelete(h.id) },
            )
        }
    }
}

@Composable
private fun ConversationRow(
    header: ConversationHeader,
    time: String?,
    meta: String,
    isCurrent: Boolean,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = TapirTheme.colors
    val shape = RoundedCornerShape(20.dp)
    val deleteLabel = stringResource(R.string.conversation_delete)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, if (isCurrent) colors.textMuted else colors.outline, shape)
            .combinedClickable(
                role = Role.Button,
                onClickLabel = stringResource(R.string.conversation_open),
                onLongClickLabel = deleteLabel,
                onLongClick = onDelete,
                onClick = onOpen,
            )
            .semantics { customActions = listOf(CustomAccessibilityAction(deleteLabel) { onDelete(); true }) }
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            Modifier
                .weight(1f)
                .padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.Top) {
                Text(
                    header.title.ifEmpty { stringResource(R.string.conversation_untitled) },
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (isCurrent) {
                    Spacer(Modifier.width(10.dp))
                    Tag(stringResource(R.string.conversation_current), colors.agent, colors.agentSoft)
                }
            }
            if (time != null) Text(time, style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
            Text(meta, style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
        }
        Spacer(Modifier.width(4.dp))
        // Its own control (consumes its tap, so the row never opens too) with the same question
        // as the long press. TalkBack: a separate "Delete conversation, button" after the row;
        // the row keeps its custom action for those who use the actions menu.
        IconTap(TapirIcons.Trash, deleteLabel, onDelete, tint = colors.textMuted)
    }
}

private class ResourceConversationWords(private val r: Resources) : ConversationWords {
    override fun tasks(n: Int): String = r.getQuantityString(R.plurals.conversation_tasks, n, n)
    override fun noTasks(): String = r.getString(R.string.conversation_no_tasks)
    override fun tokens(compact: String): String = r.getString(R.string.history_tokens, compact)
    override fun estimatedCost(usd: String): String = r.getString(R.string.history_cost, usd)
}
