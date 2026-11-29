package app.tapir.agent.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.tapir.agent.R
import app.tapir.agent.ui.components.TapirIcons
import app.tapir.agent.ui.theme.TapirTheme

/** The two ways Tapir can work. */
enum class WorkMode {
    /** A background screen the agent works on while the user keeps using the phone. */
    VirtualScreen,

    /** The agent operates the real screen; a floating chat stays on top. */
    DirectControl,
}

/**
 * @param label short status shown as a tag, e.g. "Connected" or "Needs accessibility permission".
 * @param ready whether the mode can be used right now.
 */
@Immutable
data class WorkModeStatus(val label: String, val ready: Boolean)

/**
 * Lets the user choose how Tapir works. The choice is always the user's: Tapir may say a
 * mode is unavailable, but it never switches by itself, because direct control takes over
 * the real screen.
 */
@Composable
fun WorkModePicker(
    selected: WorkMode,
    virtualScreen: WorkModeStatus,
    directControl: WorkModeStatus,
    onSelect: (WorkMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TapirTheme.colors
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            stringResource(R.string.mode_title),
            style = MaterialTheme.typography.titleMedium,
            color = colors.textPrimary,
        )
        ModeOption(
            icon = TapirIcons.Screen,
            title = stringResource(R.string.mode_virtual_title),
            body = stringResource(R.string.mode_virtual_body),
            status = virtualScreen,
            selected = selected == WorkMode.VirtualScreen,
            onClick = { onSelect(WorkMode.VirtualScreen) },
        )
        ModeOption(
            icon = TapirIcons.Touch,
            title = stringResource(R.string.mode_direct_title),
            body = stringResource(R.string.mode_direct_body),
            status = directControl,
            selected = selected == WorkMode.DirectControl,
            onClick = { onSelect(WorkMode.DirectControl) },
        )
        Text(
            stringResource(R.string.mode_note),
            style = MaterialTheme.typography.bodySmall,
            color = colors.textMuted,
        )
    }
}

@Composable
private fun ModeOption(
    icon: ImageVector,
    title: String,
    body: String,
    status: WorkModeStatus,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = TapirTheme.colors
    val shape = RoundedCornerShape(22.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface)
            .border(if (selected) 2.dp else 1.dp, if (selected) colors.textPrimary else colors.outline, shape)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, tint = colors.textPrimary, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
            Text(title, style = MaterialTheme.typography.labelLarge, color = colors.textPrimary, modifier = Modifier.weight(1f))
            RadioMark(selected)
        }
        Text(body, style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
        Text(
            status.label,
            style = MaterialTheme.typography.labelSmall,
            color = if (status.ready) colors.user else colors.idle,
            modifier = Modifier
                .clip(CircleShape)
                .background(if (status.ready) colors.userSoft else colors.idleSoft)
                .padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun RadioMark(selected: Boolean) {
    val colors = TapirTheme.colors
    Box(
        Modifier
            .size(22.dp)
            .clip(CircleShape)
            .then(
                if (selected) Modifier.background(colors.userBubble)
                else Modifier.border(1.5.dp, colors.outline, CircleShape),
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(TapirIcons.Check, contentDescription = null, tint = colors.onUserBubble, modifier = Modifier.size(14.dp))
        }
    }
}
