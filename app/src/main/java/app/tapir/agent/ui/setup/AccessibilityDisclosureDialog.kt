package app.tapir.agent.ui.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import app.tapir.agent.R
import app.tapir.agent.ui.chat.TapirButton
import app.tapir.agent.ui.theme.TapirTheme

/**
 * Direct control's accessibility disclosure: what the service accesses and where it goes, and
 * nothing else. "Agree" ([onAgree]) is the only consent; "Don't agree", Back and a tap outside
 * are [onDecline]. The text scrolls (large font sizes); the buttons stay below it.
 */
@Composable
fun AccessibilityDisclosureDialog(onAgree: () -> Unit, onDecline: () -> Unit) {
    val colors = TapirTheme.colors
    val shape = RoundedCornerShape(24.dp)
    Dialog(onDismissRequest = onDecline) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(colors.surface)
                .border(1.dp, colors.outline, shape)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(R.string.disclosure_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.textPrimary,
                    modifier = Modifier.semantics { heading() },
                )
                listOf(
                    R.string.disclosure_service,
                    R.string.disclosure_access,
                    R.string.disclosure_sharing,
                    R.string.disclosure_limits,
                ).forEach { res ->
                    Text(stringResource(res), style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
                }
            }
            // Stacked, so a longer answer is never cut.
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                TapirButton(stringResource(R.string.disclosure_agree), onAgree, Modifier.fillMaxWidth(), filled = true)
                TapirButton(stringResource(R.string.disclosure_decline), onDecline, Modifier.fillMaxWidth())
            }
        }
    }
}
