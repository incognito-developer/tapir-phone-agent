package app.tapir.agent.ui.settings

import androidx.annotation.StringRes
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tapir.agent.R
import app.tapir.agent.ui.chat.IconTap
import app.tapir.agent.ui.chat.TapirButton
import app.tapir.agent.ui.components.TapirIcons
import app.tapir.agent.ui.theme.TapirTheme

/** How far the agent may go in one app. The user sets it; Tapir never raises it by itself. */
enum class AppLevel(@param:StringRes val title: Int, @param:StringRes val body: Int) {
    /** The agent works here without asking. */
    Allowed(R.string.level_allowed, R.string.level_allowed_body),

    /** The agent asks before every tap. */
    ExtraConfirm(R.string.level_extra, R.string.level_extra_body),

    /** The agent asks before it opens or uses the app. The level of every app not yet decided. */
    AskEveryTime(R.string.level_ask, R.string.level_ask_body),

    /** The agent never works here. */
    Forbidden(R.string.level_forbidden, R.string.level_forbidden_body),
}

/** A sensitive app: it starts [AppLevel.Forbidden], and raising it asks once what that allows. */
enum class SensitiveKind(@param:StringRes val raise: Int) {
    SystemSettings(R.string.levels_raise_settings),
    Installs(R.string.levels_raise_installs),
    System(R.string.levels_raise_system),
    Finance(R.string.levels_raise_finance),
}

/**
 * @param locked the level cannot be changed: only Tapir itself, always [AppLevel.Forbidden].
 * @param sensitive set for system settings, installers, app stores, the permission controller,
 *   device-admin and financial apps: raising them above Forbidden asks for one confirmation.
 * @param startsForbidden still at that default (the user has not chosen): a muted hint says so.
 */
@Immutable
data class AppLevelRow(
    val packageName: String,
    val label: String,
    val level: AppLevel,
    val locked: Boolean = false,
    val icon: ImageBitmap? = null,
    val sensitive: SensitiveKind? = null,
    val startsForbidden: Boolean = false,
)

/** The Settings entry that leads to [AppLevelsScreen]. [summary] e.g. "3 allowed · 2 forbidden". */
@Composable
fun AppLevelsEntry(summary: String, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val colors = TapirTheme.colors
    val shape = MaterialTheme.shapes.large
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, colors.outline, shape)
            .clickable(role = Role.Button, onClick = onOpen)
            .padding(18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.levels_title), style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
            Text(stringResource(R.string.levels_body), style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
            Text(summary, style = MaterialTheme.typography.labelMedium, color = colors.textMuted)
        }
        Spacer(Modifier.width(8.dp))
        Icon(TapirIcons.ChevronRight, contentDescription = null, tint = colors.textMuted, modifier = Modifier.size(20.dp))
    }
}

/**
 * Every app with the level the agent has in it. A row opens to the four levels, each with one
 * sentence saying what it means, so the choice is made with the meaning in view.
 *
 * @param smallWindows the "work around small windows of forbidden apps" switch (direct
 *   control), shown at the top; null hides it.
 */
@Composable
fun AppLevelsScreen(
    rows: List<AppLevelRow>,
    onLevel: (packageName: String, level: AppLevel) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    smallWindows: Boolean? = null,
    onSmallWindows: (Boolean) -> Unit = {},
) {
    val colors = TapirTheme.colors
    var query by rememberSaveable { mutableStateOf("") }
    var openPackage by rememberSaveable { mutableStateOf<String?>(null) }
    val shown = remember(rows, query) {
        val q = query.trim()
        if (q.isEmpty()) rows else rows.filter { it.label.contains(q, ignoreCase = true) }
    }
    Column(modifier.fillMaxSize()) {
        Row(Modifier.padding(start = 4.dp, end = 16.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconTap(TapirIcons.ChevronLeft, stringResource(R.string.cd_back), onBack)
            Text(stringResource(R.string.levels_title), style = MaterialTheme.typography.titleLarge, color = colors.textPrimary)
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "\u0000note") {
                Text(stringResource(R.string.levels_note), style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
            }
            if (smallWindows != null) {
                item(key = "\u0000smallWindows") { SmallWindowsSwitch(smallWindows, onSmallWindows) }
            }
            item(key = "\u0000search") { SearchField(query) { query = it } }
            items(shown, key = { it.packageName }) { row ->
                AppRow(
                    row = row,
                    open = openPackage == row.packageName,
                    onToggle = { openPackage = if (openPackage == row.packageName) null else row.packageName },
                    onLevel = { onLevel(row.packageName, it) },
                )
            }
            if (shown.isEmpty()) {
                item(key = "\u0000empty") {
                    Text(stringResource(R.string.levels_no_match), style = MaterialTheme.typography.bodyMedium, color = colors.textMuted)
                }
            }
        }
    }
}

/**
 * The small-windows option as one card: title, one paragraph, a switch. The whole card toggles
 * (one TalkBack stop, read as a switch with its state).
 */
@Composable
private fun SmallWindowsSwitch(on: Boolean, onChange: (Boolean) -> Unit) {
    val colors = TapirTheme.colors
    val shape = MaterialTheme.shapes.large
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, colors.outline, shape)
            .toggleable(value = on, role = Role.Switch, onValueChange = onChange)
            .padding(18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.levels_small_windows_title), style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
            Text(stringResource(R.string.levels_small_windows_body), style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = on,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = colors.onUserBubble,
                checkedTrackColor = colors.userBubble,
                checkedBorderColor = colors.userBubble,
                uncheckedThumbColor = colors.textMuted,
                uncheckedTrackColor = colors.surfaceMuted,
                uncheckedBorderColor = colors.outline,
            ),
        )
    }
}

@Composable
private fun SearchField(query: String, onQuery: (String) -> Unit) {
    val colors = TapirTheme.colors
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .background(colors.surface)
            .border(1.dp, colors.outline, CircleShape)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (query.isEmpty()) {
            Text(stringResource(R.string.levels_search), color = colors.textMuted, style = MaterialTheme.typography.bodyMedium)
        }
        BasicTextField(
            value = query,
            onValueChange = onQuery,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.textPrimary),
            cursorBrush = SolidColor(colors.textPrimary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun AppRow(row: AppLevelRow, open: Boolean, onToggle: () -> Unit, onLevel: (AppLevel) -> Unit) {
    val colors = TapirTheme.colors
    val shape = RoundedCornerShape(20.dp)
    // A sensitive app raised above Forbidden: the chosen level waits for one "Allow" in the row.
    var pending by rememberSaveable(row.packageName) { mutableStateOf<AppLevel?>(null) }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, if (open) colors.textPrimary else colors.outline, shape)
            .animateContentSize(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .then(if (row.locked) Modifier else Modifier.clickable(role = Role.Button, onClick = onToggle))
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon(row)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    row.label,
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (row.startsForbidden && row.level == AppLevel.Forbidden) {
                    Text(stringResource(R.string.level_starts_forbidden), style = MaterialTheme.typography.bodySmall, color = colors.textMuted, maxLines = 1)
                }
            }
            Spacer(Modifier.width(8.dp))
            LevelTag(row.level, row.locked)
        }
        if (open && !row.locked) {
            val waiting = pending
            if (waiting != null) {
                RaiseConfirm(
                    kind = row.sensitive ?: SensitiveKind.System,
                    onAllow = {
                        pending = null
                        onLevel(waiting)
                    },
                    onCancel = { pending = null },
                )
            } else {
                AppLevel.entries.forEach { level ->
                    LevelOption(level, selected = level == row.level, onClick = {
                        if (row.sensitive != null && row.level == AppLevel.Forbidden && level != AppLevel.Forbidden) pending = level
                        else onLevel(level)
                    })
                }
            }
            Spacer(Modifier.size(6.dp))
        }
    }
}

/** What raising a sensitive app allows, with Allow / Cancel (inside the row, not a dialog). */
@Composable
private fun RaiseConfirm(kind: SensitiveKind, onAllow: () -> Unit, onCancel: () -> Unit) {
    val colors = TapirTheme.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(kind.raise), style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary)
        Text(stringResource(R.string.levels_raise_still_asks), style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TapirButton(stringResource(R.string.levels_raise_allow), onAllow, Modifier.weight(1f), filled = true)
            TapirButton(stringResource(R.string.setup_cancel), onCancel, Modifier.weight(1f))
        }
    }
}

@Composable
private fun AppIcon(row: AppLevelRow) {
    val colors = TapirTheme.colors
    val shape = RoundedCornerShape(10.dp)
    if (row.icon != null) {
        Image(row.icon, contentDescription = null, modifier = Modifier.size(36.dp).clip(shape))
    } else {
        Box(Modifier.size(36.dp).clip(shape).background(colors.surfaceMuted), contentAlignment = Alignment.Center) {
            Text(
                row.label.take(1).uppercase(),
                style = MaterialTheme.typography.labelLarge,
                color = colors.textSecondary,
            )
        }
    }
}

/**
 * The level as a tag. Colour keeps its one meaning: the agent's colour where the agent may
 * drive, the stop colour where it may not, grey where it has to ask first.
 */
@Composable
private fun LevelTag(level: AppLevel, locked: Boolean) {
    val colors = TapirTheme.colors
    val (color: Color, soft: Color) = when (level) {
        AppLevel.Allowed -> colors.agent to colors.agentSoft
        AppLevel.Forbidden -> colors.stopped to colors.stoppedSoft
        AppLevel.ExtraConfirm, AppLevel.AskEveryTime -> colors.idle to colors.idleSoft
    }
    Text(
        stringResource(if (locked) R.string.level_locked else level.title),
        style = MaterialTheme.typography.labelSmall,
        color = color,
        maxLines = 1,
        modifier = Modifier
            .clip(CircleShape)
            .background(soft)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

@Composable
private fun LevelOption(level: AppLevel, selected: Boolean, onClick: () -> Unit) {
    val colors = TapirTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(20.dp)
                .clip(CircleShape)
                .then(
                    if (selected) Modifier.background(colors.userBubble)
                    else Modifier.border(1.5.dp, colors.outline, CircleShape),
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) Icon(TapirIcons.Check, contentDescription = null, tint = colors.onUserBubble, modifier = Modifier.size(13.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(stringResource(level.title), style = MaterialTheme.typography.labelLarge, color = colors.textPrimary)
            Text(stringResource(level.body), style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
        }
    }
}
