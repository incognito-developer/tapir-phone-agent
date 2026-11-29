package app.tapir.agent.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import app.tapir.agent.ui.theme.TapirTheme
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * How many answer buttons go in a row. All of them in one row when every label fits in an equal
 * share of the width; otherwise two to a row (equal widths), otherwise one. A button's
 * [minWidths] entry is the width it needs to show its label on one line. Pure (unit-tested).
 */
internal object ChoiceGrid {
    fun columns(count: Int, available: Int, minWidths: List<Int>, gap: Int): Int {
        if (count <= 1) return 1
        for (cols in listOf(count, 2)) {
            if (cols > count) continue
            val cell = (available - gap * (cols - 1)) / cols
            if (minWidths.all { it <= cell }) return cols
        }
        return 1
    }

    /** The rows' sizes, in order: [count] buttons, [columns] to a row (the last row may have fewer). */
    fun rows(count: Int, columns: Int): List<Int> = (0 until count).chunked(columns.coerceAtLeast(1)).map { it.size }
}

/**
 * Answer buttons in the given order, laid out by [ChoiceGrid]: one row when they fit (landscape,
 * short labels), otherwise rows of two with equal widths. The buttons of a row share its width
 * equally (a lone last button takes the whole row). The same in Tapir's chat and the floating panel.
 */
@Composable
fun ChoiceButtons(
    choices: List<Choice>,
    onChoice: (String) -> Unit,
    modifier: Modifier = Modifier,
    gap: Dp = 10.dp,
    rowGap: Dp = 8.dp,
) {
    Layout(
        content = { choices.forEach { c -> TapirButton(label = c.label, onClick = { onChoice(c.id) }, filled = c.primary) } },
        modifier = modifier,
    ) { measurables, constraints ->
        val available = if (constraints.hasBoundedWidth) constraints.maxWidth else measurables.sumOf { it.maxIntrinsicWidth(Constraints.Infinity) }
        val gapPx = gap.roundToPx()
        val rowGapPx = rowGap.roundToPx()
        val cols = ChoiceGrid.columns(measurables.size, available, measurables.map { it.maxIntrinsicWidth(Constraints.Infinity) }, gapPx)
        var index = 0
        val rows = ChoiceGrid.rows(measurables.size, cols).map { size ->
            val width = ((available - gapPx * (size - 1)) / size).coerceAtLeast(0)
            List(size) { measurables[index++].measure(Constraints.fixedWidth(width)) }
        }
        val height = rows.sumOf { r -> r.maxOf { it.height } } + rowGapPx * (rows.size - 1).coerceAtLeast(0)
        layout(available, height.coerceAtLeast(0)) {
            var y = 0
            for (r in rows) {
                var x = 0
                for (p in r) {
                    p.placeRelative(x, y)
                    x += p.width + gapPx
                }
                y += r.maxOf { it.height } + rowGapPx
            }
        }
    }
}

/**
 * The small line under buttons that only they answer (an approval, an app-access question):
 * shown with them while they wait, so it goes when they do. Read with them by TalkBack.
 */
@Composable
fun ButtonsOnlyNote(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, color = TapirTheme.colors.textMuted, style = MaterialTheme.typography.bodySmall)
}

/**
 * [ChoiceButtons] with the choices' own note ([ChatItem.Choices.note]) under them, as one group
 * for TalkBack: the same in Tapir's chat and the floating panel.
 */
@Composable
fun ChoiceButtonsWithNote(
    choices: ChatItem.Choices,
    onChoice: (String) -> Unit,
    modifier: Modifier = Modifier,
    gap: Dp = 10.dp,
) {
    val note = choices.note
    if (note == null) {
        ChoiceButtons(choices.choices, onChoice, modifier, gap = gap)
        return
    }
    Column(
        modifier.fillMaxWidth().semantics { isTraversalGroup = true },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ChoiceButtons(choices.choices, onChoice, gap = gap)
        ButtonsOnlyNote(note)
    }
}
