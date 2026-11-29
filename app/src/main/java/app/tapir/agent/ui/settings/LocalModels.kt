package app.tapir.agent.ui.settings

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tapir.agent.R
import app.tapir.agent.ui.chat.TapirButton
import app.tapir.agent.ui.components.TapirIcons
import app.tapir.agent.ui.components.TapirSpinner
import app.tapir.agent.ui.theme.TapirTheme

/** Where a model file stands on this phone. */
enum class LocalModelStatus { NotDownloaded, Transferring, Installed, Failed }

/** How well a model fits this phone's memory. */
enum class LocalModelFit { Comfortable, Tight, NotAdvised, Unknown }

/**
 * One on-device model.
 *
 * @param detail one line of facts, e.g. "3.66 GB · checked".
 * @param progress 0..1 while [LocalModelStatus.Transferring]; null when the size is not known.
 * @param problem what went wrong, when [LocalModelStatus.Failed].
 * @param inMemory the model is loaded right now.
 */
@Immutable
data class LocalModelRow(
    val id: String,
    val name: String,
    val detail: String,
    val status: LocalModelStatus,
    val fit: LocalModelFit,
    val active: Boolean,
    val progress: Float? = null,
    val problem: String? = null,
    val inMemory: Boolean = false,
)

/**
 * @param reasoningOptions what the chosen model's own template offers (on/off, or levels);
 *   empty hides the row.
 * @param storage one line, e.g. "Models 3.66 GB · 226 GB free".
 */
@Immutable
data class LocalModelsState(
    val models: List<LocalModelRow>,
    val storage: String,
    val reasoning: String? = null,
    val reasoningOptions: List<BrainOption> = emptyList(),
    val addProblem: String? = null,
)

/**
 * The on-device models: get one, choose one, delete one. Deleting matters as much as getting:
 * each file is gigabytes. The memory note is plain about what a loaded model costs, because on
 * a phone with little memory Android closes the model or the app it is working in.
 */
@Composable
fun LocalModels(
    state: LocalModelsState,
    onUse: (id: String) -> Unit,
    onDownload: (id: String) -> Unit,
    onCancel: () -> Unit,
    onDelete: (id: String) -> Unit,
    onUnload: () -> Unit,
    onAddAddress: (String) -> Unit,
    onPickFile: () -> Unit,
    onReasoning: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TapirTheme.colors
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        state.models.forEach { row ->
            ModelCard(row, onUse, onDownload, onCancel, onDelete, onUnload)
        }
        if (state.reasoningOptions.isNotEmpty()) {
            Text(stringResource(R.string.brain_reasoning_label), style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
            OptionChips(state.reasoningOptions, state.reasoning, onReasoning)
        }
        AddModel(state.addProblem, onAddAddress, onPickFile)
        Text(state.storage, style = MaterialTheme.typography.labelMedium, color = colors.textMuted)
        Text(stringResource(R.string.local_memory_note), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
    }
}

@Composable
private fun ModelCard(
    row: LocalModelRow,
    onUse: (String) -> Unit,
    onDownload: (String) -> Unit,
    onCancel: () -> Unit,
    onDelete: (String) -> Unit,
    onUnload: () -> Unit,
) {
    val colors = TapirTheme.colors
    val shape = RoundedCornerShape(22.dp)
    var confirmDelete by rememberSaveable(row.id) { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface)
            .border(if (row.active) 2.dp else 1.dp, if (row.active) colors.textPrimary else colors.outline, shape)
            .animateContentSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                row.name,
                style = MaterialTheme.typography.labelLarge,
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (row.active) {
                Spacer(Modifier.width(8.dp))
                Mark(stringResource(if (row.inMemory) R.string.local_in_memory else R.string.local_in_use), strong = true)
            }
        }
        Text(row.detail, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
        FitLine(row.fit)

        when (row.status) {
            LocalModelStatus.Transferring -> {
                ProgressBar(row.progress)
                TapirButton(stringResource(R.string.setup_cancel), onCancel, Modifier.fillMaxWidth())
            }
            LocalModelStatus.NotDownloaded, LocalModelStatus.Failed -> {
                if (row.problem != null) {
                    Text(row.problem, style = MaterialTheme.typography.bodySmall, color = colors.stopped)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TapirButton(stringResource(R.string.local_download), { onDownload(row.id) }, Modifier.weight(1f), filled = true)
                    if (row.status == LocalModelStatus.Failed) {
                        TapirButton(stringResource(R.string.local_delete), { onDelete(row.id) }, Modifier.weight(1f))
                    }
                }
            }
            LocalModelStatus.Installed -> if (confirmDelete) {
                Text(stringResource(R.string.local_delete_confirm), style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TapirButton(
                        stringResource(R.string.local_delete),
                        {
                            confirmDelete = false
                            onDelete(row.id)
                        },
                        Modifier.weight(1f),
                        filled = true,
                    )
                    TapirButton(stringResource(R.string.setup_cancel), { confirmDelete = false }, Modifier.weight(1f))
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    when {
                        row.inMemory -> TapirButton(stringResource(R.string.local_unload), onUnload, Modifier.weight(1f))
                        !row.active -> TapirButton(stringResource(R.string.local_use), { onUse(row.id) }, Modifier.weight(1f), filled = true)
                    }
                    TapirButton(stringResource(R.string.local_delete), { confirmDelete = true }, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun Mark(text: String, strong: Boolean) {
    val colors = TapirTheme.colors
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = if (strong) colors.onUserBubble else colors.idle,
        maxLines = 1,
        modifier = Modifier
            .clip(CircleShape)
            .background(if (strong) colors.userBubble else colors.idleSoft)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

/** The memory verdict in words. Only "not advised" takes the stop colour; the rest stay quiet. */
@Composable
private fun FitLine(fit: LocalModelFit) {
    val colors = TapirTheme.colors
    val (text, color) = when (fit) {
        LocalModelFit.Comfortable -> stringResource(R.string.local_fit_comfortable) to colors.textSecondary
        LocalModelFit.Tight -> stringResource(R.string.local_fit_tight) to colors.textSecondary
        LocalModelFit.NotAdvised -> stringResource(R.string.local_fit_not_advised) to colors.stopped
        LocalModelFit.Unknown -> return
    }
    Text(text, style = MaterialTheme.typography.bodySmall, color = color)
}

@Composable
private fun ProgressBar(progress: Float?) {
    val colors = TapirTheme.colors
    if (progress == null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TapirSpinner(colors.textMuted, size = 14.dp)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(R.string.local_transferring), style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
        }
        return
    }
    val fraction = progress.coerceIn(0f, 1f)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .weight(1f)
                .height(6.dp)
                .clip(CircleShape)
                .background(colors.surfaceMuted),
        ) {
            Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().clip(CircleShape).background(colors.textPrimary))
        }
        Spacer(Modifier.width(10.dp))
        Text("${(fraction * 100).toInt()}%", style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
    }
}

/** Adding a model: a Hugging Face repository or file address, or a file already on the phone. */
@Composable
private fun AddModel(problem: String?, onAddAddress: (String) -> Unit, onPickFile: () -> Unit) {
    val colors = TapirTheme.colors
    val shape = RoundedCornerShape(22.dp)
    var text by rememberSaveable { mutableStateOf("") }
    val submit = {
        val trimmed = text.trim()
        if (trimmed.isNotEmpty()) {
            onAddAddress(trimmed)
            text = ""
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, colors.outline, shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(stringResource(R.string.local_add_title), style = MaterialTheme.typography.labelLarge, color = colors.textPrimary)
        Text(stringResource(R.string.local_add_body), style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(colors.surfaceMuted)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (text.isEmpty()) {
                Text(
                    stringResource(R.string.local_add_placeholder),
                    color = colors.textMuted,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.textPrimary),
                cursorBrush = SolidColor(colors.textPrimary),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (problem != null) {
            Text(problem, style = MaterialTheme.typography.bodySmall, color = colors.stopped)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TapirButton(stringResource(R.string.local_add_address), submit, Modifier.weight(1f), filled = text.isNotBlank())
            TapirButton(stringResource(R.string.local_add_file), onPickFile, Modifier.weight(1f))
        }
    }
}

@Composable
internal fun OptionChips(options: List<BrainOption>, selected: String?, onSelect: (String) -> Unit) {
    val colors = TapirTheme.colors
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { option ->
            val on = option.id == selected
            Text(
                option.label,
                style = MaterialTheme.typography.labelMedium,
                color = if (on) colors.onUserBubble else colors.textPrimary,
                maxLines = 1,
                modifier = Modifier
                    .heightIn(min = 36.dp)
                    .clip(CircleShape)
                    .then(
                        if (on) Modifier.background(colors.userBubble)
                        else Modifier.border(1.dp, colors.outline, CircleShape),
                    )
                    .clickable(role = Role.RadioButton) { onSelect(option.id) }
                    .padding(horizontal = 14.dp, vertical = 9.dp),
            )
        }
    }
}
