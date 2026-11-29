package app.tapir.agent.ui.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import app.tapir.agent.R
import app.tapir.agent.settings.TermsConsent
import app.tapir.agent.ui.chat.TapirButton
import app.tapir.agent.ui.components.TapirMascot
import app.tapir.agent.ui.theme.TapirTheme

/**
 * The terms of use, agreed to before anything else in the app: the main points as a list, the
 * full terms and the privacy policy in the browser, then "I agree" ([onAgree], the only thing
 * that records the agreement) and "Don't agree" ([onDecline]: the app closes, nothing is kept).
 * The text scrolls (large font sizes); the buttons stay below it and wrap their labels.
 * [termsAddress] / [privacyAddress] null: no address is set, said as in Settings > About.
 */
@Composable
internal fun TermsConsentScreen(
    lead: TermsConsent.Lead,
    termsAddress: String?,
    privacyAddress: String?,
    onOpenAddress: (String) -> Unit,
    onAgree: () -> Unit,
    onDecline: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TapirTheme.colors
    Column(
        modifier
            .fillMaxSize()
            .background(colors.canvas)
            .safeDrawingPadding()
            .padding(horizontal = 24.dp, vertical = 16.dp),
    ) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            TapirMascot(size = 56.dp, modifier = Modifier.padding(top = 24.dp))
            Text(
                stringResource(R.string.terms_title),
                style = MaterialTheme.typography.titleLarge,
                color = colors.textPrimary,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                stringResource(if (lead == TermsConsent.Lead.CHANGED) R.string.terms_lead_changed else R.string.terms_lead_first),
                style = MaterialTheme.typography.bodyLarge,
                color = colors.textPrimary,
            )
            val points = stringArrayResource(R.array.terms_points)
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                points.forEachIndexed { i, point -> Point(i + 1, point) }
            }
            Column {
                DocumentLink(stringResource(R.string.terms_full_terms), termsAddress, onOpenAddress)
                DocumentLink(stringResource(R.string.terms_privacy), privacyAddress, onOpenAddress)
            }
        }
        // Stacked, full width, labels wrapping: never cut at large font sizes.
        Column(
            Modifier
                .fillMaxWidth()
                .padding(top = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TapirButton(stringResource(R.string.terms_agree), onAgree, Modifier.fillMaxWidth(), filled = true, wrap = true)
            TapirButton(stringResource(R.string.terms_decline), onDecline, Modifier.fillMaxWidth(), wrap = true)
        }
    }
}

/** One numbered point; TalkBack reads it as one item ("1. The AI can make mistakes. ..."). */
@Composable
private fun Point(number: Int, text: String) {
    val colors = TapirTheme.colors
    Row(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = "$number. $text" }) {
        Text("$number.", style = MaterialTheme.typography.bodyLarge, color = colors.textSecondary, modifier = Modifier.width(28.dp))
        Text(text, style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary, modifier = Modifier.weight(1f))
    }
}

/** A document that opens in the browser; without an address it is shown as not set (as in Settings > About). */
@Composable
private fun DocumentLink(label: String, address: String?, onOpenAddress: (String) -> Unit) {
    val colors = TapirTheme.colors
    if (address == null) {
        Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 8.dp)) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = colors.textMuted)
            Text(stringResource(R.string.about_address_not_set), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
        }
    } else {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge.copy(textDecoration = TextDecoration.Underline),
            color = colors.textPrimary,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClickLabel = label) { onOpenAddress(address) }
                .padding(vertical = 12.dp),
        )
    }
}
