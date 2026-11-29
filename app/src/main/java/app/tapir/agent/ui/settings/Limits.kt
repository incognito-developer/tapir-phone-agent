package app.tapir.agent.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.tapir.agent.R
import app.tapir.agent.ui.chat.IconTap
import app.tapir.agent.ui.chat.Tag
import app.tapir.agent.ui.chat.TapirButton
import app.tapir.agent.ui.components.TapirIcons
import app.tapir.agent.ui.setup.SettingsEntry
import app.tapir.agent.ui.theme.TapirTheme
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** Tokens and the estimated USD of the calls that had a price; [unpricedTokens] are not in [usd]. */
@Immutable
data class UsageUi(val tokens: Long, val usd: Double, val unpricedTokens: Long)

/** The overall limits as edited; null = none; money in US cents; the cycle start day 1–31. */
@Immutable
data class LimitValues(
    val dailyTokens: Long? = null,
    val dailyCents: Long? = null,
    val cycleTokens: Long? = null,
    val cycleCents: Long? = null,
    val cycleStartDay: Int = 1,
)

/** One price-table row; prices as plain text (USD per million tokens), empty cache price = none. */
@Immutable
data class PriceRowUi(
    val modelId: String,
    val input: String,
    val output: String,
    val cacheRead: String,
    val cacheWrite: String,
    val builtIn: Boolean,
    val overridden: Boolean,
)

/**
 * The "Limits and prices" screen.
 *
 * @param unpricedModel the selected model when it has no price while a money limit is set.
 * @param modelIds the ids of the loaded model list, offered when adding a price.
 */
@Immutable
data class LimitsUiState(
    val taskBudget: Long?,
    val limits: LimitValues,
    val today: UsageUi,
    val cycle: UsageUi,
    val cycleStart: LocalDate,
    val cycleEnd: LocalDate,
    val unpricedModel: String?,
    val prices: List<PriceRowUi>,
    val modelIds: List<String>,
)

/** What the user typed in the price editor. */
data class PriceInputUi(val modelId: String, val input: String, val output: String, val cacheRead: String, val cacheWrite: String)

/** The Settings entry that opens [LimitsScreen] (same pattern as the app-levels entry). */
@Composable
fun LimitsEntry(summary: String, onOpen: () -> Unit, modifier: Modifier = Modifier) {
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
            Text(stringResource(R.string.limits_title), style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
            Text(stringResource(R.string.limits_body), style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
            Text(summary, style = MaterialTheme.typography.labelMedium, color = colors.textMuted)
        }
        Spacer(Modifier.width(8.dp))
        Icon(TapirIcons.ChevronRight, contentDescription = null, tint = colors.textMuted, modifier = Modifier.size(20.dp))
    }
}

/** "12,345 tokens · about $0.42" for a usage. */
@Composable
fun usageText(u: UsageUi): String {
    val locale = LocalConfiguration.current.locales[0]
    return stringResource(R.string.limits_usage, TokenAmounts.group(u.tokens, locale), money(u.usd, locale))
}

private fun money(usd: Double, locale: Locale) = if (usd > 0 && usd < 0.01) "<0.01" else String.format(locale, "%.2f", usd)

/**
 * Per-task budget, daily and monthly limits with current usage, "Reset usage" and the price
 * table. Every number is saved on Done or when its field loses focus.
 */
@Composable
fun LimitsScreen(
    state: LimitsUiState,
    onTaskBudget: (Long?) -> Unit,
    onLimits: (LimitValues) -> Unit,
    onResetUsage: () -> Unit,
    onSavePrice: (PriceInputUi) -> Boolean,
    onDeletePrice: (modelId: String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TapirTheme.colors
    var editing by rememberSaveable { mutableStateOf<String?>(null) } // a model id, or ADDING
    Column(modifier.fillMaxSize()) {
        Row(Modifier.padding(start = 4.dp, end = 16.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconTap(TapirIcons.ChevronLeft, stringResource(R.string.cd_back), onBack)
            Text(stringResource(R.string.limits_title), style = MaterialTheme.typography.titleLarge, color = colors.textPrimary)
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item(key = "note") {
                Text(stringResource(R.string.limits_note), style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
            }
            item(key = "budget") { Card { TokenBudgetPicker(tokens = state.taskBudget, onChange = onTaskBudget) } }
            item(key = "today") { TodayCard(state, onLimits) }
            item(key = "cycle") { CycleCard(state, onLimits) }
            if (state.unpricedModel != null) {
                item(key = "unpriced") {
                    Text(
                        stringResource(R.string.limits_no_price_warning, state.unpricedModel),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.stopped,
                    )
                }
            }
            item(key = "reset") { ResetUsage(onResetUsage) }
            item(key = "prices") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.prices_title), style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
                    Text(stringResource(R.string.prices_body), style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                }
            }
            items(state.prices, key = { "p:" + it.modelId }) { row ->
                if (editing == row.modelId) {
                    PriceEditor(
                        initial = PriceInputUi(row.modelId, row.input, row.output, row.cacheRead, row.cacheWrite),
                        fixedId = true,
                        modelIds = emptyList(),
                        onSave = { input -> onSavePrice(input).also { ok -> if (ok) editing = null } },
                        onCancel = { editing = null },
                    )
                } else {
                    PriceRow(row, onEdit = { editing = row.modelId }, onDelete = { onDeletePrice(row.modelId) })
                }
            }
            item(key = "add") {
                if (editing == ADDING) {
                    PriceEditor(
                        initial = PriceInputUi("", "", "", "", ""),
                        fixedId = false,
                        modelIds = state.modelIds.filter { id -> state.prices.none { it.modelId == id } },
                        onSave = { input -> onSavePrice(input).also { ok -> if (ok) editing = null } },
                        onCancel = { editing = null },
                    )
                } else {
                    TapirButton(stringResource(R.string.prices_add), { editing = ADDING }, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

private const val ADDING = "\u0000add"

@Composable
private fun Card(content: @Composable () -> Unit) {
    val colors = TapirTheme.colors
    val shape = MaterialTheme.shapes.large
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, colors.outline, shape)
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) { content() }
}

@Composable
private fun TodayCard(state: LimitsUiState, onLimits: (LimitValues) -> Unit) {
    val colors = TapirTheme.colors
    val l = state.limits
    Card {
        Text(stringResource(R.string.limits_today_title), style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
        Text(stringResource(R.string.limits_today_body), style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
        TokenLimit(stringResource(R.string.limits_tokens_label), l.dailyTokens) { onLimits(l.copy(dailyTokens = it)) }
        MoneyLimit(stringResource(R.string.limits_money_label), l.dailyCents) { onLimits(l.copy(dailyCents = it)) }
        UsageLines(state.today)
    }
}

@Composable
private fun CycleCard(state: LimitsUiState, onLimits: (LimitValues) -> Unit) {
    val colors = TapirTheme.colors
    val l = state.limits
    val locale = LocalConfiguration.current.locales[0]
    val dates = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)
    Card {
        Text(stringResource(R.string.limits_cycle_title), style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
        Text(
            stringResource(R.string.limits_cycle_body, state.cycleStart.format(dates), state.cycleEnd.format(dates)),
            style = MaterialTheme.typography.bodySmall,
            color = colors.textSecondary,
        )
        TokenLimit(stringResource(R.string.limits_tokens_label), l.cycleTokens) { onLimits(l.copy(cycleTokens = it)) }
        MoneyLimit(stringResource(R.string.limits_money_label), l.cycleCents) { onLimits(l.copy(cycleCents = it)) }
        CycleDay(l.cycleStartDay) { onLimits(l.copy(cycleStartDay = it)) }
        UsageLines(state.cycle)
    }
}

@Composable
private fun UsageLines(u: UsageUi) {
    val colors = TapirTheme.colors
    val locale = LocalConfiguration.current.locales[0]
    Text(stringResource(R.string.limits_used, usageText(u)), style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary)
    if (u.unpricedTokens > 0) {
        Text(
            stringResource(R.string.limits_usage_unpriced, TokenAmounts.group(u.unpricedTokens, locale)),
            style = MaterialTheme.typography.bodySmall,
            color = colors.textMuted,
        )
    }
}

@Composable
private fun TokenLimit(label: String, value: Long?, onChange: (Long?) -> Unit) {
    var typed by rememberSaveable(value) { mutableStateOf(value?.toString().orEmpty()) }
    Labeled(label) {
        TokenAmountField(
            digits = typed,
            onDigits = { typed = it },
            onCommit = { TokenAmounts.parse(typed).let { if (it != value) onChange(it) } },
            label = label,
        )
        TokenWordsLine(TokenAmounts.parse(typed))
    }
}

@Composable
private fun MoneyLimit(label: String, cents: Long?, onChange: (Long?) -> Unit) {
    var typed by rememberSaveable(cents) { mutableStateOf(cents?.let(Decimals::plainCents).orEmpty()) }
    Labeled(label) {
        AmountInput(
            text = typed,
            onText = { typed = Decimals.filter(it, 2, typed) },
            onCommit = { Decimals.cents(typed).let { if (it != cents) onChange(it) } },
            label = label,
            suffix = stringResource(R.string.limits_money_suffix),
            keyboard = KeyboardType.Decimal,
        )
    }
}

@Composable
private fun CycleDay(day: Int, onChange: (Int) -> Unit) {
    val colors = TapirTheme.colors
    val label = stringResource(R.string.limits_cycle_day_label)
    var typed by rememberSaveable(day) { mutableStateOf(day.toString()) }
    Labeled(label) {
        AmountInput(
            text = typed,
            onText = { t -> if (t.length <= 2 && t.all(Char::isDigit)) typed = t },
            onCommit = {
                val d = typed.toIntOrNull()?.takeIf { it in 1..31 }
                if (d == null) typed = day.toString() else if (d != day) onChange(d)
            },
            label = label,
            suffix = null,
            keyboard = KeyboardType.Number,
            placeholder = "1",
        )
        Text(stringResource(R.string.limits_cycle_day_note), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
    }
}

@Composable
private fun Labeled(label: String, content: @Composable () -> Unit) {
    val colors = TapirTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = colors.textSecondary)
        content()
    }
}

@Composable
private fun ResetUsage(onReset: () -> Unit) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    if (!confirming) {
        SettingsEntry(
            title = stringResource(R.string.limits_reset_title),
            body = stringResource(R.string.limits_reset_body),
        ) {
            TapirButton(stringResource(R.string.limits_reset_title), { confirming = true }, Modifier.fillMaxWidth())
        }
    } else {
        SettingsEntry(
            title = stringResource(R.string.limits_reset_confirm_title),
            body = stringResource(R.string.limits_reset_confirm_body),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TapirButton(
                    stringResource(R.string.limits_reset_confirm),
                    {
                        confirming = false
                        onReset()
                    },
                    Modifier.weight(1f),
                    filled = true,
                )
                TapirButton(stringResource(R.string.setup_cancel), { confirming = false }, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun PriceRow(row: PriceRowUi, onEdit: () -> Unit, onDelete: () -> Unit) {
    val colors = TapirTheme.colors
    val same = stringResource(R.string.prices_same_as_input)
    Card {
        Text(row.modelId, style = MaterialTheme.typography.labelLarge, color = colors.textPrimary)
        if (row.builtIn) {
            Tag(
                stringResource(if (row.overridden) R.string.prices_overridden else R.string.prices_built_in),
                colors.agent,
                colors.agentSoft,
            )
        }
        Text(
            stringResource(R.string.prices_line, row.input, row.output, row.cacheRead.ifEmpty { same }.dollars(same), row.cacheWrite.ifEmpty { same }.dollars(same)),
            style = MaterialTheme.typography.bodySmall,
            color = colors.textSecondary,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TapirButton(stringResource(R.string.prices_edit), onEdit, Modifier.weight(1f))
            // A built-in can only go back to its default; the user's own entry is deleted.
            if (!row.builtIn) TapirButton(stringResource(R.string.prices_delete), onDelete, Modifier.weight(1f))
            else if (row.overridden) TapirButton(stringResource(R.string.prices_restore), onDelete, Modifier.weight(1f))
        }
    }
}

/** "$0.5" for a price, the words as they are for "as input". */
private fun String.dollars(words: String) = if (this == words) this else "$$this"

/** [onSave] returns false when the input was not accepted (the editor then says so). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PriceEditor(
    initial: PriceInputUi,
    fixedId: Boolean,
    modelIds: List<String>,
    onSave: (PriceInputUi) -> Boolean,
    onCancel: () -> Unit,
) {
    val colors = TapirTheme.colors
    var id by rememberSaveable { mutableStateOf(initial.modelId) }
    var input by rememberSaveable { mutableStateOf(initial.input) }
    var output by rememberSaveable { mutableStateOf(initial.output) }
    var read by rememberSaveable { mutableStateOf(initial.cacheRead) }
    var write by rememberSaveable { mutableStateOf(initial.cacheWrite) }
    var invalid by rememberSaveable { mutableStateOf(false) }
    val perMillion = stringResource(R.string.prices_per_million)
    @Composable
    fun price(label: String, value: String, set: (String) -> Unit) = Labeled(label) {
        AmountInput(
            text = value,
            onText = { set(Decimals.filter(it, PRICE_DECIMALS, value)) },
            onCommit = {},
            label = label,
            suffix = perMillion,
            keyboard = KeyboardType.Decimal,
            placeholder = "",
        )
    }
    Card {
        if (fixedId) {
            Text(id, style = MaterialTheme.typography.labelLarge, color = colors.textPrimary)
        } else {
            val label = stringResource(R.string.prices_model_label)
            Labeled(label) {
                AmountInput(
                    text = id,
                    onText = { t -> id = t.filterNot(Char::isWhitespace).take(200) },
                    onCommit = {},
                    label = label,
                    suffix = null,
                    keyboard = KeyboardType.Ascii,
                    placeholder = "",
                )
                if (modelIds.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        modelIds.forEach { m ->
                            val on = m == id
                            Text(
                                m,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (on) colors.onUserBubble else colors.textPrimary,
                                maxLines = 1,
                                modifier = Modifier
                                    .heightIn(min = 36.dp)
                                    .clip(CircleShape)
                                    .then(if (on) Modifier.background(colors.userBubble) else Modifier.border(1.dp, colors.outline, CircleShape))
                                    .clickable(role = Role.RadioButton) { id = m }
                                    .padding(horizontal = 14.dp, vertical = 9.dp),
                            )
                        }
                    }
                }
            }
        }
        price(stringResource(R.string.prices_input_label), input) { input = it }
        price(stringResource(R.string.prices_output_label), output) { output = it }
        price(stringResource(R.string.prices_cache_read_label), read) { read = it }
        price(stringResource(R.string.prices_cache_write_label), write) { write = it }
        Text(stringResource(R.string.prices_cache_note), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
        if (invalid) Text(stringResource(R.string.prices_invalid), style = MaterialTheme.typography.bodySmall, color = colors.stopped)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TapirButton(
                stringResource(R.string.prices_save),
                { invalid = !onSave(PriceInputUi(id, input, output, read, write)) },
                Modifier.weight(1f),
                filled = true,
            )
            TapirButton(stringResource(R.string.setup_cancel), onCancel, Modifier.weight(1f))
        }
    }
}

/** Price fields accept up to this many decimals (matches the controller's check). */
private const val PRICE_DECIMALS = 6
