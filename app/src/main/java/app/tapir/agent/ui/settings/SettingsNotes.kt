package app.tapir.agent.ui.settings

import androidx.annotation.StringRes
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.tapir.agent.R
import app.tapir.agent.ui.components.TapirIcons
import app.tapir.agent.ui.theme.TapirTheme

/**
 * How the user gets past a login screen once the agent has handed it over.
 * [labs]: shown with the Labs tag ([LabsTag]); the choice works as any other.
 */
enum class LoginMethod(@param:StringRes val title: Int, @param:StringRes val body: Int, val labs: Boolean = false) {
    /** The user's login app (Samsung Pass, a password manager) fills the form. Labs: not yet tried on a phone. */
    LoginApp(R.string.login_app_title, R.string.login_app_body, labs = true),

    /** The user types it. */
    Manual(R.string.login_manual_title, R.string.login_manual_body),
}

/**
 * Logging in is always the user's part: the agent stops at a login screen and hands it over.
 * This only chooses what the hand-over asks the user to do.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LoginMethodPicker(selected: LoginMethod, onSelect: (LoginMethod) -> Unit, modifier: Modifier = Modifier) {
    val colors = TapirTheme.colors
    val shape = RoundedCornerShape(22.dp)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.login_title), style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(colors.surface)
                .border(1.dp, colors.outline, shape)
                .padding(vertical = 6.dp),
        ) {
            LoginMethod.entries.forEach { method ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.RadioButton) { onSelect(method) }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        // The tag wraps below a title that leaves no room beside it (large fonts).
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(stringResource(method.title), style = MaterialTheme.typography.labelLarge, color = colors.textPrimary)
                            if (method.labs) LabsTag()
                        }
                        Text(stringResource(method.body), style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                    }
                    Spacer(Modifier.width(12.dp))
                    Dot(method == selected)
                }
            }
        }
        Text(stringResource(R.string.login_note), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
    }
}

@Composable
private fun Dot(selected: Boolean) {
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
        if (selected) Icon(TapirIcons.Check, contentDescription = null, tint = colors.onUserBubble, modifier = Modifier.size(14.dp))
    }
}

/**
 * Why direct control needs the accessibility permission, in full: what it is for, what it is
 * used for, what it is never used for, and how to turn it off. Folded to its first sentence;
 * the rest opens on tap. Sits above the "Accessibility settings" entry.
 */
@Composable
fun AccessibilityExplainer(modifier: Modifier = Modifier) {
    val colors = TapirTheme.colors
    val shape = MaterialTheme.shapes.large
    var open by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, colors.outline, shape)
            .clickable(role = Role.Button) { open = !open }
            .animateContentSize()
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.a11y_why_title),
                style = MaterialTheme.typography.titleMedium,
                color = colors.textPrimary,
                modifier = Modifier.weight(1f),
            )
            Icon(
                if (open) TapirIcons.ChevronUp else TapirIcons.ChevronDown,
                contentDescription = null,
                tint = colors.textMuted,
                modifier = Modifier.size(20.dp),
            )
        }
        Text(stringResource(R.string.a11y_why_lead), style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
        if (open) {
            Section(R.string.a11y_used_title, stringArrayResource(R.array.a11y_used))
            Section(R.string.a11y_never_title, stringArrayResource(R.array.a11y_never))
            Section(R.string.a11y_off_title, stringArrayResource(R.array.a11y_off))
        }
    }
}

@Composable
private fun Section(@StringRes title: Int, lines: Array<String>) {
    val colors = TapirTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(title), style = MaterialTheme.typography.labelLarge, color = colors.textPrimary)
        lines.forEach { line ->
            Row {
                Box(Modifier.padding(top = 8.dp).size(4.dp).background(colors.textMuted, CircleShape))
                Spacer(Modifier.width(10.dp))
                Text(line, style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
            }
        }
    }
}
