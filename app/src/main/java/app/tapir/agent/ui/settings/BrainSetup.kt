package app.tapir.agent.ui.settings

import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tapir.agent.R
import app.tapir.agent.ui.chat.IconTap
import app.tapir.agent.ui.chat.Tag
import app.tapir.agent.ui.chat.TapirButton
import app.tapir.agent.ui.components.TapirIcons
import app.tapir.agent.ui.components.TapirSpinner
import app.tapir.agent.ui.theme.TapirTheme

/** Where Tapir's thinking is done. */
enum class BrainProvider {
    /** Anthropic's Claude, called in its own format. */
    Claude,

    /** OpenAI's own service; the address is fixed. */
    OpenAi,

    /** Google's Gemini, called in its own format; the address is fixed. */
    Gemini,

    /** The user's own or another server that speaks the OpenAI API format; the user gives its address. */
    OpenAiCompatible,

    /** A model file on this phone; nothing leaves the device. */
    Local,
}

/** Something to pick: a model or a reasoning level. [id] goes back to the app, [label] is shown. */
@Immutable
data class BrainOption(val id: String, val label: String)

enum class BrainCheckState { None, Checking, Ok, Failed }

/**
 * Whether the key (for the OpenAI-compatible server: the server) has answered. Model and
 * reasoning are locked until [Verified]. For the settings screen only; it never stops a task.
 */
enum class BrainAccess { NeedsKey, NeedsAddress, Verifying, Verified, Failed }

/** The result of "Check connection". [message] says what is wrong when it failed. */
@Immutable
data class BrainCheck(val state: BrainCheckState = BrainCheckState.None, val message: String? = null)

/**
 * For [BrainProvider.Local] only [provider] matters: the models are drawn by the `local` slot of
 * [BrainSetup] (see [LocalModels]).
 *
 * @param keyTail the last characters of the saved key, so the user can tell which key it is.
 *   The key itself never comes back to the screen.
 * @param baseUrl the server address; used by [BrainProvider.OpenAiCompatible] only.
 * @param addressNote a warning about the address, e.g. that it is not encrypted, or why it was
 *   not accepted.
 * @param keySaved for [BrainProvider.OpenAiCompatible] a key is optional: some servers need none.
 * @param models what the server offers. Empty when it has no list: the user types a model name.
 * @param reasoningOptions what this model lets the user choose; empty hides the row. Tapir shows
 *   only what the model really has.
 * @param access how far verification got; [accessProblem] says why it failed.
 * @param modelListOffered false when the compatible server answered but has no model list.
 */
@Immutable
data class BrainSetupState(
    val provider: BrainProvider,
    val keySaved: Boolean,
    val keyTail: String? = null,
    val baseUrl: String = "",
    val addressNote: String? = null,
    val model: String? = null,
    val models: List<BrainOption> = emptyList(),
    val modelsLoading: Boolean = false,
    val reasoning: String? = null,
    val reasoningOptions: List<BrainOption> = emptyList(),
    val check: BrainCheck = BrainCheck(),
    val access: BrainAccess = BrainAccess.NeedsKey,
    val accessProblem: String? = null,
    val modelListOffered: Boolean = true,
)

/**
 * Connecting a model: which service, the user's own key, which model, how hard it reasons.
 * The key is typed here and nowhere else; once saved only its tail is shown.
 *
 * @param local what to draw when the on-device choice is selected, normally [LocalModels].
 * @param onBaseUrlChange the compatible server's address as it is typed (to validate it live).
 * @param onReloadModels "Try again" after the key (or server) could not be verified.
 */
@Composable
fun BrainSetup(
    state: BrainSetupState,
    onProvider: (BrainProvider) -> Unit,
    onSaveKey: (String) -> Unit,
    onForgetKey: () -> Unit,
    onSaveBaseUrl: (String) -> Unit,
    onModel: (String) -> Unit,
    onReasoning: (String) -> Unit,
    onCheck: () -> Unit,
    modifier: Modifier = Modifier,
    local: (@Composable () -> Unit)? = null,
    onBaseUrlChange: (String) -> Unit = {},
    onReloadModels: () -> Unit = {},
) {
    val colors = TapirTheme.colors
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.brain_title), style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
        ProviderOption(
            title = stringResource(R.string.brain_claude_title),
            body = stringResource(R.string.brain_claude_body),
            selected = state.provider == BrainProvider.Claude,
            onClick = { onProvider(BrainProvider.Claude) },
        )
        ProviderOption(
            title = stringResource(R.string.brain_openai_title),
            body = stringResource(R.string.brain_openai_body),
            selected = state.provider == BrainProvider.OpenAi,
            onClick = { onProvider(BrainProvider.OpenAi) },
            labs = true,
        )
        ProviderOption(
            title = stringResource(R.string.brain_gemini_title),
            body = stringResource(R.string.brain_gemini_body),
            selected = state.provider == BrainProvider.Gemini,
            onClick = { onProvider(BrainProvider.Gemini) },
            labs = true,
        )
        ProviderOption(
            title = stringResource(R.string.brain_compatible_title),
            body = stringResource(R.string.brain_compatible_body),
            selected = state.provider == BrainProvider.OpenAiCompatible,
            onClick = { onProvider(BrainProvider.OpenAiCompatible) },
            labs = true,
        )
        ProviderOption(
            title = stringResource(R.string.brain_local_title),
            body = stringResource(R.string.brain_local_body),
            selected = state.provider == BrainProvider.Local,
            onClick = { onProvider(BrainProvider.Local) },
            labs = true,
        )

        if (state.provider == BrainProvider.Local) {
            // On-device models have no key, address or connection: [LocalModels] takes this place.
            local?.invoke()
            Text(stringResource(R.string.brain_local_privacy_note), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
            return@Column
        }

        val shape = RoundedCornerShape(22.dp)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(colors.surface)
                .border(1.dp, colors.outline, shape)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (state.provider == BrainProvider.OpenAiCompatible) {
                Labeled(stringResource(R.string.brain_address_label)) {
                    SubmitField(
                        initial = state.baseUrl,
                        placeholder = stringResource(R.string.brain_address_placeholder),
                        action = stringResource(R.string.brain_save),
                        keyboard = KeyboardType.Uri,
                        onSubmit = onSaveBaseUrl,
                        onChange = onBaseUrlChange,
                    )
                    if (state.addressNote != null) {
                        Text(state.addressNote, style = MaterialTheme.typography.bodySmall, color = colors.stopped)
                    }
                }
            }
            Labeled(
                stringResource(
                    if (state.provider == BrainProvider.OpenAiCompatible) R.string.brain_key_label_optional else R.string.brain_key_label,
                ),
            ) {
                if (state.keySaved) {
                    SavedKey(state.keyTail, onForgetKey)
                } else {
                    SubmitField(
                        initial = "",
                        placeholder = stringResource(R.string.brain_key_placeholder),
                        action = stringResource(R.string.brain_save),
                        keyboard = KeyboardType.Password,
                        secret = true,
                        clearOnSubmit = true,
                        onSubmit = onSaveKey,
                    )
                }
                AccessLine(state, onReloadModels)
                Text(stringResource(R.string.brain_key_note), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
            }
            val unlocked = state.access == BrainAccess.Verified
            Labeled(stringResource(R.string.brain_model_label)) {
                if (unlocked) {
                    ModelChoice(state, onModel)
                } else {
                    Text(
                        stringResource(
                            if (state.provider == BrainProvider.OpenAiCompatible) R.string.brain_model_locked_server else R.string.brain_model_locked,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textMuted,
                    )
                    LockedValue(state.models.firstOrNull { it.id == state.model }?.label ?: state.model ?: stringResource(R.string.brain_model_none))
                }
            }
            if (state.reasoningOptions.isNotEmpty()) {
                Labeled(stringResource(R.string.brain_reasoning_label)) {
                    Box(Modifier.alpha(if (unlocked) 1f else LOCKED_ALPHA)) {
                        Chips(state.reasoningOptions, state.reasoning, onReasoning, enabled = unlocked)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TapirButton(stringResource(R.string.brain_check), onCheck, enabled = unlocked && state.model != null)
                Spacer(Modifier.width(12.dp))
                CheckResult(state.check, Modifier.weight(1f))
            }
        }
        Text(stringResource(R.string.brain_privacy_note), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
    }
}

@Composable
private fun ProviderOption(title: String, body: String, selected: Boolean, onClick: () -> Unit, labs: Boolean = false) {
    val colors = TapirTheme.colors
    val shape = RoundedCornerShape(22.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface)
            .border(if (selected) 2.dp else 1.dp, if (selected) colors.textPrimary else colors.outline, shape)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = colors.textPrimary)
            if (labs) LabsTag()
            Text(body, style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
        }
        Spacer(Modifier.width(12.dp))
        RadioDot(selected)
    }
}

/**
 * The one "Labs" tag for every choice not yet tested for real: the provider choices not tested
 * against a real service (all but Claude) and the login app ([LoginMethod.labs]), so the look and
 * wording are identical everywhere.
 */
@Composable
internal fun LabsTag() {
    val colors = TapirTheme.colors
    Tag(stringResource(R.string.brain_labs_tag), colors.agent, colors.agentSoft)
}

@Composable
private fun RadioDot(selected: Boolean) {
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

@Composable
private fun Labeled(label: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = TapirTheme.colors.textSecondary)
        content()
    }
}

/**
 * Clipboard text as a key: trimmed, the first line only, without any whitespace; null when
 * nothing is left. Pure.
 */
internal fun cleanPastedKey(raw: CharSequence?): String? {
    val first = raw?.toString()?.trim()?.lineSequence()?.firstOrNull() ?: return null
    return first.filterNot { it.isWhitespace() }.takeIf { it.isNotEmpty() }
}

/** The clipboard's text, or null if it holds none (an image, a link to a file, nothing). */
private fun clipboardText(context: Context): CharSequence? {
    val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    return clip.getItemAt(0).text
}

/**
 * A one-line field with its own action button; nothing is sent anywhere until the button is tapped.
 * A [secret] (the API key) is hidden unless the eye is tapped, can be pasted (that does not save
 * it), shows its length so a pasted key can be checked while hidden, and is never kept in saved
 * screen state.
 */
@Composable
private fun SubmitField(
    initial: String,
    placeholder: String,
    action: String,
    keyboard: KeyboardType,
    onSubmit: (String) -> Unit,
    secret: Boolean = false,
    clearOnSubmit: Boolean = false,
    onChange: (String) -> Unit = {},
) {
    val colors = TapirTheme.colors
    // A secret is never saved with the screen state; an address may be.
    var field by if (secret) {
        remember { mutableStateOf(TextFieldValue(initial)) }
    } else {
        rememberSaveable(initial, stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(initial)) }
    }
    // Plain remember: leaving the screen hides the key again.
    var shown by remember { mutableStateOf(false) }
    var clipboardEmpty by remember { mutableStateOf(false) }
    val text = field.text
    val submit = {
        val trimmed = text.trim()
        if (trimmed.isNotEmpty()) {
            onSubmit(trimmed)
            shown = false
            if (clearOnSubmit) field = TextFieldValue("")
        }
    }
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surfaceMuted)
                    .padding(start = 14.dp, end = if (secret) 0.dp else 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f).padding(vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
                    if (text.isEmpty()) {
                        Text(placeholder, color = colors.textMuted, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    BasicTextField(
                        value = field,
                        onValueChange = {
                            val changed = it.text != field.text
                            field = it
                            if (changed) {
                                clipboardEmpty = false
                                onChange(it.text)
                            }
                        },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.textPrimary),
                        cursorBrush = SolidColor(colors.textPrimary),
                        visualTransformation = if (secret && !shown) PasswordVisualTransformation() else VisualTransformation.None,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = keyboard,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(onDone = { submit() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (secret) {
                    IconTap(
                        if (shown) TapirIcons.EyeOff else TapirIcons.Eye,
                        stringResource(if (shown) R.string.brain_key_hide else R.string.brain_key_show),
                        onClick = { shown = !shown },
                    )
                }
            }
            Spacer(Modifier.width(10.dp))
            TapirButton(action, submit, filled = text.isNotBlank())
        }
        if (secret) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TapirButton(
                    stringResource(R.string.brain_key_paste),
                    onClick = {
                        val pasted = cleanPastedKey(clipboardText(context))
                        clipboardEmpty = pasted == null
                        if (pasted != null) {
                            field = TextFieldValue(pasted, selection = TextRange(pasted.length))
                            onChange(pasted)
                        }
                    },
                    icon = TapirIcons.Paste,
                )
                Spacer(Modifier.width(12.dp))
                val note = when {
                    clipboardEmpty -> stringResource(R.string.brain_key_clipboard_empty)
                    text.isNotEmpty() -> pluralStringResource(R.plurals.brain_key_length, text.length, text.length)
                    else -> null
                }
                if (note != null) {
                    Text(note, style = MaterialTheme.typography.bodySmall, color = colors.textMuted, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun SavedKey(tail: String?, onForget: () -> Unit) {
    val colors = TapirTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(colors.surfaceMuted)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(TapirIcons.Check, contentDescription = null, tint = colors.user, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                if (tail != null) stringResource(R.string.brain_key_saved_tail, tail) else stringResource(R.string.brain_key_saved),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(10.dp))
        TapirButton(stringResource(R.string.brain_key_forget), onForget)
    }
}

/** The chosen model as one row that opens the list; or a field when the server has no list. */
@Composable
private fun ModelChoice(state: BrainSetupState, onModel: (String) -> Unit) {
    val colors = TapirTheme.colors
    if (state.modelsLoading) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 48.dp)) {
            TapirSpinner(colors.textMuted, size = 14.dp)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(R.string.brain_models_loading), style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
        }
        return
    }
    val typed = @Composable {
        SubmitField(
            initial = state.model.orEmpty(),
            placeholder = stringResource(R.string.brain_model_placeholder),
            action = stringResource(R.string.brain_save),
            keyboard = KeyboardType.Ascii,
            onSubmit = onModel,
        )
    }
    if (state.models.isEmpty()) {
        // Only once verified: the server answered but offers no list (or listed nothing).
        if (!state.modelListOffered) {
            Text(stringResource(R.string.brain_models_no_list), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
        }
        typed()
        return
    }
    // The compatible server may run a model it does not list: a small way to type a name instead.
    var typing by rememberSaveable { mutableStateOf(false) }
    if (state.provider == BrainProvider.OpenAiCompatible) {
        Text(
            stringResource(if (typing) R.string.brain_model_pick_instead else R.string.brain_model_type_instead),
            style = MaterialTheme.typography.labelMedium,
            color = colors.textSecondary,
            modifier = Modifier.clickable(role = Role.Button) { typing = !typing }.padding(vertical = 4.dp),
        )
        if (typing) {
            typed()
            return
        }
    }
    var open by rememberSaveable { mutableStateOf(false) }
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surfaceMuted)
            .animateContentSize(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(role = Role.DropdownList) { open = !open }
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val current = state.models.firstOrNull { it.id == state.model }
            Text(
                current?.label ?: state.model ?: stringResource(R.string.brain_model_none),
                style = MaterialTheme.typography.bodyMedium,
                color = if (state.model != null) colors.textPrimary else colors.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Icon(
                if (open) TapirIcons.ChevronUp else TapirIcons.ChevronDown,
                contentDescription = null,
                tint = colors.textMuted,
                modifier = Modifier.size(18.dp),
            )
        }
        if (open) {
            state.models.forEach { option ->
                val selected = option.id == state.model
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .clickable(role = Role.RadioButton) {
                            onModel(option.id)
                            open = false
                        }
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        option.label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (selected) colors.textPrimary else colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (selected) Icon(TapirIcons.Check, contentDescription = null, tint = colors.textPrimary, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

/** The verification status under the key row: checking, verified, or why not with "Try again". */
@Composable
private fun AccessLine(state: BrainSetupState, onRetry: () -> Unit) {
    val colors = TapirTheme.colors
    val server = state.provider == BrainProvider.OpenAiCompatible
    when (state.access) {
        BrainAccess.NeedsKey, BrainAccess.NeedsAddress -> Unit
        BrainAccess.Verifying -> Row(verticalAlignment = Alignment.CenterVertically) {
            TapirSpinner(colors.textMuted, size = 14.dp)
            Spacer(Modifier.width(8.dp))
            Text(
                stringResource(if (server) R.string.brain_access_checking_server else R.string.brain_access_checking_key),
                style = MaterialTheme.typography.labelMedium,
                color = colors.textSecondary,
            )
        }
        BrainAccess.Verified -> Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(TapirIcons.Check, contentDescription = null, tint = colors.user, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                stringResource(if (server) R.string.brain_access_server_ok else R.string.brain_access_key_ok),
                style = MaterialTheme.typography.labelMedium,
                color = colors.user,
            )
        }
        BrainAccess.Failed -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                state.accessProblem ?: stringResource(R.string.brain_access_failed),
                style = MaterialTheme.typography.labelMedium,
                color = colors.stopped,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(10.dp))
            TapirButton(stringResource(R.string.setup_try_again), onRetry)
        }
    }
}

/** A locked control's current value: shown, dimmed, not clickable. */
@Composable
private fun LockedValue(text: String) {
    val colors = TapirTheme.colors
    Box(
        Modifier
            .fillMaxWidth()
            .alpha(LOCKED_ALPHA)
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surfaceMuted)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private const val LOCKED_ALPHA = 0.45f

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Chips(options: List<BrainOption>, selected: String?, onSelect: (String) -> Unit, enabled: Boolean = true) {
    val colors = TapirTheme.colors
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                    .clickable(enabled = enabled, role = Role.RadioButton) { onSelect(option.id) }
                    .padding(horizontal = 14.dp, vertical = 9.dp),
            )
        }
    }
}

@Composable
private fun CheckResult(check: BrainCheck, modifier: Modifier = Modifier) {
    val colors = TapirTheme.colors
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        when (check.state) {
            BrainCheckState.None -> Unit
            BrainCheckState.Checking -> {
                TapirSpinner(colors.textMuted, size = 14.dp)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.brain_check_checking), style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
            }
            BrainCheckState.Ok -> {
                Icon(TapirIcons.Check, contentDescription = null, tint = colors.user, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.brain_check_ok), style = MaterialTheme.typography.labelMedium, color = colors.user)
            }
            BrainCheckState.Failed -> Text(
                check.message ?: stringResource(R.string.brain_check_failed),
                style = MaterialTheme.typography.labelMedium,
                color = colors.stopped,
            )
        }
    }
}
