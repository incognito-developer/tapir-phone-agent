package app.tapir.agent.ui.notices

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tapir.agent.R
import app.tapir.agent.notices.NoticeEvent
import app.tapir.agent.notices.NoticeKind
import app.tapir.agent.ui.chat.Tag
import app.tapir.agent.ui.setup.EmptyTab
import app.tapir.agent.ui.theme.TapirTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** Today: the time; earlier: the date. Device language and time zone. Pure. */
internal fun noticeTimeText(millis: Long, nowMillis: Long, locale: Locale, zone: ZoneId): String {
    val at = Instant.ofEpochMilli(millis).atZone(zone)
    val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    val style = if (at.toLocalDate() == today) {
        DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
    } else {
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
    }
    return style.withLocale(locale).format(at)
}

/** The inbox, newest first. A row opens the chat of the conversation the event came from (or the chat as it is). */
@Composable
internal fun NoticesSection(events: List<NoticeEvent>, onOpen: (NoticeEvent) -> Unit, modifier: Modifier = Modifier) {
    if (events.isEmpty()) {
        EmptyTab(R.string.notifications_empty_title, R.string.notifications_empty_body, modifier)
        return
    }
    val locale = LocalConfiguration.current.locales[0]
    val zone = remember { ZoneId.systemDefault() }
    val now = remember(events) { System.currentTimeMillis() }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(events, key = { it.id }) { e ->
            NoticeRow(e, noticeTimeText(e.timeMillis, now, locale, zone)) { onOpen(e) }
        }
    }
}

@Composable
private fun NoticeRow(event: NoticeEvent, time: String, onOpen: () -> Unit) {
    val colors = TapirTheme.colors
    val shape = RoundedCornerShape(20.dp)
    val unreadLabel = stringResource(R.string.cd_unread)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, colors.outline, shape)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.notice_open_chat), onClick = onOpen)
            .padding(16.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!event.read) {
                    Box(
                        Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(colors.agent)
                            .semantics { contentDescription = unreadLabel },
                    )
                    Spacer(Modifier.width(8.dp))
                }
                val (label, strong, soft) = when (event.kind) {
                    NoticeKind.QUESTION -> Triple(R.string.notice_tag_question, colors.agent, colors.agentSoft)
                    NoticeKind.CONFIRM -> Triple(R.string.confirm_label, colors.agent, colors.agentSoft)
                    NoticeKind.APP_ACCESS -> Triple(R.string.notice_tag_app_access, colors.agent, colors.agentSoft)
                    NoticeKind.HAND_OVER -> Triple(R.string.handover_label, colors.agent, colors.agentSoft)
                    NoticeKind.PAUSED -> Triple(R.string.outcome_paused, colors.idle, colors.idleSoft)
                    NoticeKind.DONE -> Triple(R.string.outcome_done, colors.agent, colors.agentSoft)
                    NoticeKind.NOT_DONE -> Triple(R.string.outcome_not_done, colors.stopped, colors.stoppedSoft)
                }
                Tag(stringResource(label), strong, soft)
            }
            Text(
                event.text,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textPrimary,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(10.dp))
        Text(time, style = MaterialTheme.typography.labelSmall, color = colors.textMuted, maxLines = 1)
    }
}
