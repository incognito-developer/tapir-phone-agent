package app.tapir.agent.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.tapir.agent.R
import app.tapir.agent.legal.OssLicences
import app.tapir.agent.ui.chat.IconTap
import app.tapir.agent.ui.components.TapirIcons
import app.tapir.agent.ui.components.TapirSpinner
import app.tapir.agent.ui.theme.TapirTheme

/**
 * Settings > About: the open-source licences (in the app), the privacy policy and the terms of
 * use (web pages, opened in the browser) and the version. [privacyAddress] / [termsAddress] null:
 * no address is set (debug builds only; a release cannot be built without them), the row is
 * shown disabled.
 */
@Composable
fun AboutSection(
    privacyAddress: String?,
    termsAddress: String?,
    version: String,
    onLicences: () -> Unit,
    onOpenAddress: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TapirTheme.colors
    val shape = RoundedCornerShape(22.dp)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.about_title), style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(colors.surface)
                .border(1.dp, colors.outline, shape)
                .padding(vertical = 6.dp),
        ) {
            AboutRow(stringResource(R.string.about_licences), onClick = onLicences)
            AboutRow(
                stringResource(R.string.about_privacy),
                note = if (privacyAddress == null) stringResource(R.string.about_address_not_set) else null,
                onClick = privacyAddress?.let { a -> { onOpenAddress(a) } },
            )
            AboutRow(
                stringResource(R.string.about_terms),
                note = if (termsAddress == null) stringResource(R.string.about_address_not_set) else null,
                onClick = termsAddress?.let { a -> { onOpenAddress(a) } },
            )
            AboutRow(stringResource(R.string.about_version), value = version, onClick = null)
        }
    }
}

/** [onClick] null: not tappable (disabled when it has a [note], plain information otherwise). */
@Composable
private fun AboutRow(label: String, note: String? = null, value: String? = null, onClick: (() -> Unit)?) {
    val colors = TapirTheme.colors
    val disabled = onClick == null && note != null
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = if (disabled) colors.textMuted else colors.textPrimary)
            note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.textMuted) }
        }
        value?.let {
            Spacer(Modifier.width(12.dp))
            Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
        }
        if (onClick != null) {
            Spacer(Modifier.width(8.dp))
            Icon(TapirIcons.ChevronRight, contentDescription = null, tint = colors.textMuted, modifier = Modifier.size(20.dp))
        }
    }
}

/**
 * Every open-source component that ships, with its licence; the licence texts and the notice
 * files that came with the components open in [LegalTextScreen]. [components] null: still
 * loading; empty: this build has no list.
 */
@Composable
fun OssLicencesScreen(
    components: List<OssLicences.Component>?,
    onOpenText: (title: String, asset: String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TapirTheme.colors
    Column(modifier.fillMaxSize()) {
        Header(stringResource(R.string.about_licences), onBack)
        when {
            components == null -> Loading()
            components.isEmpty() -> Text(
                stringResource(R.string.licences_missing),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textSecondary,
                modifier = Modifier.padding(16.dp),
            )
            else -> {
                val licences = OssLicences.licences(components)
                val notices = OssLicences.notices(components)
                val unknown = stringResource(R.string.licences_unknown)
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    item(key = "intro") {
                        Text(stringResource(R.string.licences_intro), style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
                    }
                    item(key = "licences") {
                        Group(stringResource(R.string.licences_texts_title)) {
                            licences.forEach { g ->
                                val name = OssLicences.licenceName(g.licence)
                                OpenRow(name, pluralStringResource(R.plurals.licences_used_by, g.components.size, g.components.size)) {
                                    onOpenText(name, OssLicences.licenceAsset(g.licence))
                                }
                            }
                        }
                    }
                    if (notices.isNotEmpty()) {
                        item(key = "notices") {
                            Group(stringResource(R.string.licences_notices_title)) {
                                notices.forEach { n ->
                                    val title = "${n.component.name}: ${n.fileName}"
                                    OpenRow(title, n.component.coordinate) { onOpenText(title, n.asset) }
                                }
                            }
                        }
                    }
                    item(key = "components") {
                        Text(stringResource(R.string.licences_components_title), style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
                    }
                    items(components, key = { "c:" + it.coordinate }) { c ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(c.coordinate, style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary)
                            Text(
                                "${c.version} · ${c.licence?.let(OssLicences::licenceName) ?: unknown}",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (c.licence == null) colors.stopped else colors.textSecondary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Group(title: String, content: @Composable () -> Unit) {
    val colors = TapirTheme.colors
    val shape = MaterialTheme.shapes.large
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(colors.surface)
                .border(1.dp, colors.outline, shape)
                .padding(vertical = 6.dp),
        ) { content() }
    }
}

@Composable
private fun OpenRow(title: String, detail: String, onClick: () -> Unit) {
    val colors = TapirTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = colors.textPrimary)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
        }
        Spacer(Modifier.width(8.dp))
        Icon(TapirIcons.ChevronRight, contentDescription = null, tint = colors.textMuted, modifier = Modifier.size(20.dp))
    }
}

/**
 * A licence or notice text, verbatim, in blocks of lines (see [app.tapir.agent.legal.TextBlocks])
 * so a file of a few MB scrolls without one huge text element. [blocks] grows while the file is
 * read ([done] false meanwhile). Selectable.
 */
@Composable
fun LegalTextScreen(title: String, blocks: List<String>, done: Boolean, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val colors = TapirTheme.colors
    Column(modifier.fillMaxSize()) {
        Header(title, onBack)
        if (blocks.isEmpty() && !done) {
            Loading()
            return@Column
        }
        SelectionContainer {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(blocks) { block ->
                    Text(
                        block,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = colors.textSecondary,
                    )
                }
                if (!done) item(key = "more") { Loading() }
            }
        }
    }
}

@Composable
private fun Header(title: String, onBack: () -> Unit) {
    val colors = TapirTheme.colors
    Row(Modifier.padding(start = 4.dp, end = 16.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        IconTap(TapirIcons.ChevronLeft, stringResource(R.string.cd_back), onBack)
        Text(title, style = MaterialTheme.typography.titleLarge, color = colors.textPrimary, maxLines = 2)
    }
}

@Composable
private fun Loading() {
    Row(Modifier.fillMaxWidth().padding(24.dp), horizontalArrangement = Arrangement.Center) {
        TapirSpinner(TapirTheme.colors.textMuted, size = 20.dp)
    }
}
