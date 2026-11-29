package app.tapir.agent.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import app.tapir.agent.R
import app.tapir.agent.ui.chat.TapirButton
import app.tapir.agent.ui.setup.SettingsEntry
import app.tapir.agent.ui.theme.TapirTheme
import java.util.Locale

/**
 * The per-task token budget: a title, one sentence, a number field the user types into (saved on
 * Done or when the field loses focus; empty or 0 = no limit) and the old chips as quick presets
 * that fill it. Under it one muted line restating the value in words, and a muted warning for a
 * very small budget (still accepted).
 *
 * @param tokens the saved budget; null = no limit.
 */
@Composable
fun TokenBudgetPicker(tokens: Long?, onChange: (Long?) -> Unit, modifier: Modifier = Modifier) {
    val colors = TapirTheme.colors
    var typed by rememberSaveable(tokens) { mutableStateOf(tokens?.toString().orEmpty()) }
    val shown = TokenAmounts.parse(typed)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.budget_title), style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
        Text(stringResource(R.string.budget_body), style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
        TokenAmountField(
            digits = typed,
            onDigits = { typed = it },
            onCommit = { if (TokenAmounts.parse(typed) != tokens) onChange(TokenAmounts.parse(typed)) },
            label = stringResource(R.string.budget_title),
        )
        OptionChips(
            options = listOf(
                BrainOption(PRESET_500K.toString(), stringResource(R.string.budget_500k)),
                BrainOption(PRESET_1M.toString(), stringResource(R.string.budget_1m)),
                BrainOption(PRESET_3M.toString(), stringResource(R.string.budget_3m)),
                BrainOption(NO_LIMIT, stringResource(R.string.budget_none)),
            ),
            selected = shown?.toString() ?: NO_LIMIT,
            onSelect = { id -> onChange(id.toLongOrNull()) },
        )
        TokenWordsLine(shown)
        if (shown != null && shown < TokenAmounts.LOW_TASK_BUDGET) {
            Text(stringResource(R.string.budget_low_warning), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
        }
    }
}

private const val PRESET_500K = 500_000L
private const val PRESET_1M = 1_000_000L
private const val PRESET_3M = 3_000_000L
private const val NO_LIMIT = "none"

/** "1M tokens" / "100만 토큰", "About 1.2M tokens", or "No limit" for null. */
@Composable
internal fun TokenWordsLine(tokens: Long?) {
    val colors = TapirTheme.colors
    val locale = LocalConfiguration.current.locales[0]
    val text = if (tokens == null) {
        stringResource(R.string.budget_none)
    } else {
        val w = TokenAmounts.words(tokens, locale)
        stringResource(if (w.approximate) R.string.budget_words_about else R.string.budget_words, w.number)
    }
    Text(text, style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
}

/**
 * A field for a token count: digits only (number keyboard), shown with the locale's grouping
 * (1,000,000), "tokens" after it. [onCommit] runs on Done and when the field loses focus.
 */
@Composable
internal fun TokenAmountField(
    digits: String,
    onDigits: (String) -> Unit,
    onCommit: () -> Unit,
    label: String,
    modifier: Modifier = Modifier,
) {
    val locale = LocalConfiguration.current.locales[0]
    AmountInput(
        text = digits,
        onText = { onDigits(TokenAmounts.digits(it, digits)) },
        onCommit = onCommit,
        label = label,
        suffix = stringResource(R.string.budget_tokens_suffix),
        keyboard = KeyboardType.Number,
        transformation = remember(locale) { GroupingTransformation(locale) },
        modifier = modifier,
    )
}

/** The input box shared by the number fields in settings (the same look as the key field). */
@Composable
internal fun AmountInput(
    text: String,
    onText: (String) -> Unit,
    onCommit: () -> Unit,
    label: String,
    suffix: String?,
    keyboard: KeyboardType,
    transformation: VisualTransformation = VisualTransformation.None,
    placeholder: String = stringResource(R.string.budget_none),
    modifier: Modifier = Modifier,
) {
    val colors = TapirTheme.colors
    val focus = LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surfaceMuted)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).padding(vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
            if (text.isEmpty()) {
                Text(placeholder, color = colors.textMuted, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
            }
            BasicTextField(
                value = text,
                onValueChange = onText,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.textPrimary),
                cursorBrush = SolidColor(colors.textPrimary),
                visualTransformation = transformation,
                keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = ImeAction.Done, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onDone = {
                    onCommit()
                    focus.clearFocus()
                }),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = label }
                    .onFocusChanged { f ->
                        if (focused && !f.isFocused) onCommit()
                        focused = f.isFocused
                    },
            )
        }
        if (suffix != null) {
            Spacer(Modifier.width(8.dp))
            Text(suffix, style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary, maxLines = 1)
        }
    }
}

/** Shows a digits-only field with the locale's grouping; the cursor follows the digits. */
private class GroupingTransformation(private val locale: Locale) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val n = TokenAmounts.parse(text.text) ?: return TransformedText(text, OffsetMapping.Identity)
        if (n.toString() != text.text) return TransformedText(text, OffsetMapping.Identity)
        val shown = TokenAmounts.group(n, locale)
        return TransformedText(
            AnnotatedString(shown),
            object : OffsetMapping {
                override fun originalToTransformed(offset: Int) = TokenAmounts.toShown(shown, offset)
                override fun transformedToOriginal(offset: Int) = TokenAmounts.toDigits(shown, offset).coerceAtMost(text.length)
            },
        )
    }
}

/**
 * Deleting the conversation and the local task records, with a confirmation step (the same card
 * and buttons as forgetting the pairing). [onDelete] returns false while a task runs or is
 * paused: the card then says to stop the task first.
 *
 * @param records e.g. "12 task records".
 */
@Composable
fun DeleteConversationEntry(records: String, onDelete: () -> Boolean) {
    val colors = TapirTheme.colors
    var confirming by rememberSaveable { mutableStateOf(false) }
    var blocked by rememberSaveable { mutableStateOf(false) }
    if (!confirming) {
        SettingsEntry(
            title = stringResource(R.string.data_delete_title),
            body = stringResource(R.string.data_delete_body, records),
        ) {
            TapirButton(
                stringResource(R.string.data_delete_title),
                {
                    blocked = false
                    confirming = true
                },
                Modifier.fillMaxWidth(),
            )
        }
    } else {
        SettingsEntry(
            title = stringResource(R.string.data_delete_confirm_title),
            body = stringResource(R.string.data_delete_confirm_body),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (blocked) {
                    Text(stringResource(R.string.data_delete_busy), style = MaterialTheme.typography.bodySmall, color = colors.stopped)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TapirButton(
                        stringResource(R.string.data_delete_confirm),
                        {
                            if (onDelete()) {
                                confirming = false
                                blocked = false
                            } else {
                                blocked = true
                            }
                        },
                        Modifier.weight(1f),
                        filled = true,
                    )
                    TapirButton(stringResource(R.string.setup_cancel), { confirming = false }, Modifier.weight(1f))
                }
            }
        }
    }
}
