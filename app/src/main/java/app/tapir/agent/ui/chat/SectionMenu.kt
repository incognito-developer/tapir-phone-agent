package app.tapir.agent.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import app.tapir.agent.R
import app.tapir.agent.ui.components.TapirIcons
import app.tapir.agent.ui.theme.TapirTheme

/** The section's name, as in the menu and the top bar. */
val TapirTab.label: Int
    get() = when (this) {
        TapirTab.Chat -> R.string.tab_chat
        TapirTab.History -> R.string.tab_history
        TapirTab.Notifications -> R.string.tab_notifications
        TapirTab.Settings -> R.string.tab_settings
    }

private val TapirTab.icon: ImageVector
    get() = when (this) {
        TapirTab.Chat -> TapirIcons.Chat
        TapirTab.History -> TapirIcons.History
        TapirTab.Notifications -> TapirIcons.Bell
        TapirTab.Settings -> TapirIcons.Settings
    }

/**
 * The menu button at the top left and the small panel it opens under itself: one row per
 * section, the current one highlighted, under a "New conversation" row when [onNewConversation]
 * is given. A dot on the button (and a count on the Notifications row) while there are unread
 * notifications. Closes on an outside tap, on Back, or on a choice.
 */
@Composable
internal fun SectionMenu(current: TapirTab, unread: Int, onSection: (TapirTab) -> Unit, onNewConversation: (() -> Unit)? = null) {
    val colors = TapirTheme.colors
    var open by remember { mutableStateOf(false) }
    val description = if (unread > 0) {
        pluralStringResource(R.plurals.cd_menu_unread, unread, unread)
    } else {
        stringResource(R.string.cd_menu)
    }
    Box {
        IconTap(TapirIcons.Menu, description, onClick = { open = true })
        if (unread > 0) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 11.dp, end = 10.dp)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(colors.agent),
            )
        }
        if (open) {
            val below = with(LocalDensity.current) { 52.dp.roundToPx() }
            Popup(
                alignment = Alignment.TopStart,
                offset = IntOffset(0, below),
                onDismissRequest = { open = false },
                properties = PopupProperties(focusable = true),
            ) {
                val shape = RoundedCornerShape(20.dp)
                Column(
                    Modifier
                        .widthIn(min = 220.dp)
                        .clip(shape)
                        .background(colors.surface)
                        .border(1.dp, colors.outline, shape)
                        .padding(6.dp)
                        .selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (onNewConversation != null) {
                        ActionRow(TapirIcons.NewChat, stringResource(R.string.new_conversation)) {
                            open = false
                            onNewConversation()
                        }
                        Box(
                            Modifier
                                .padding(horizontal = 12.dp, vertical = 4.dp)
                                .width(196.dp)
                                .height(1.dp)
                                .background(colors.outline),
                        )
                    }
                    TapirTab.entries.forEach { section ->
                        MenuRow(
                            section = section,
                            selected = section == current,
                            count = if (section == TapirTab.Notifications) unread else 0,
                            onClick = {
                                open = false
                                onSection(section)
                            },
                        )
                    }
                }
            }
        }
    }
}

/** A menu row that does something (not a section): same size and look as a section row. */
@Composable
private fun ActionRow(icon: ImageVector, label: String, onClick: () -> Unit) {
    val colors = TapirTheme.colors
    Row(
        Modifier
            .width(220.dp)
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surface)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = colors.textSecondary, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = colors.textSecondary, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun MenuRow(section: TapirTab, selected: Boolean, count: Int, onClick: () -> Unit) {
    val colors = TapirTheme.colors
    val tint = if (selected) colors.textPrimary else colors.textSecondary
    val label = stringResource(section.label)
    Row(
        Modifier
            .width(220.dp)
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) colors.surfaceMuted else colors.surface)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(section.icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = tint, modifier = Modifier.weight(1f))
        if (count > 0) {
            val spoken = pluralStringResource(R.plurals.cd_unread_count, count, count)
            Text(
                if (count > 99) "99+" else count.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = colors.surface,
                maxLines = 1,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(colors.agent)
                    .padding(horizontal = 8.dp, vertical = 2.dp)
                    .semantics { contentDescription = spoken },
            )
        }
    }
}
