package app.tapir.agent.ui.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import app.tapir.agent.R
import app.tapir.agent.ui.chat.TapirButton
import app.tapir.agent.ui.components.TapirMascot
import app.tapir.agent.ui.theme.TapirTheme

/**
 * The first-run notice: what goes to the AI service, then one button, "Agree and start", which
 * is the only way past it (Back or Home leave the app and record nothing). Nothing else is on
 * it. [termsAddress] / [privacyAddress] null: no address is set (debug builds only), shown as
 * plain text.
 */
@Composable
fun DataNoticeScreen(
    termsAddress: String?,
    privacyAddress: String?,
    onOpenAddress: (String) -> Unit,
    onAccept: () -> Unit,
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
                stringResource(R.string.notice_title),
                style = MaterialTheme.typography.titleLarge,
                color = colors.textPrimary,
                modifier = Modifier.semantics { heading() },
            )
            Text(stringResource(R.string.notice_body_data), style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
            Text(stringResource(R.string.notice_body_when), style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
            Text(stringResource(R.string.notice_body_caution), style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
            FullTextLinks(termsAddress, privacyAddress, onOpenAddress)
        }
        TapirButton(
            stringResource(R.string.notice_accept),
            onAccept,
            Modifier
                .fillMaxWidth()
                .padding(top = 16.dp),
            filled = true,
        )
    }
}

/** "Full text: Terms of use · Privacy policy", each name a link while its address is set. */
@Composable
private fun FullTextLinks(termsAddress: String?, privacyAddress: String?, onOpenAddress: (String) -> Unit) {
    val colors = TapirTheme.colors
    val linkStyle = TextLinkStyles(SpanStyle(color = colors.textPrimary, textDecoration = TextDecoration.Underline))
    val terms = stringResource(R.string.about_terms)
    val privacy = stringResource(R.string.about_privacy)
    val text = buildAnnotatedString {
        append(stringResource(R.string.notice_full_text))
        append(' ')
        fun link(label: String, address: String?) {
            if (address == null) {
                append(label)
            } else {
                withLink(LinkAnnotation.Clickable(label, linkStyle) { onOpenAddress(address) }) { append(label) }
            }
        }
        link(terms, termsAddress)
        append(" · ")
        link(privacy, privacyAddress)
    }
    Text(text, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
}
