package app.tapir.agent.ui.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.tapir.agent.R
import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.ErrorReason
import app.tapir.agent.core.NotPairedReason
import app.tapir.agent.core.PairingStep
import app.tapir.agent.ui.chat.TapirButton
import app.tapir.agent.ui.components.TapirMascot
import app.tapir.agent.ui.theme.TapirTheme

/**
 * The setup card shown at the top of the chat while something is missing for the chosen way of
 * working. [suggestion]: the other way of working, when it could work now; offered as a button
 * the user may tap, never applied by itself.
 */
@Composable
fun SetupCard(step: SetupStep, actions: SetupActions, modifier: Modifier = Modifier, suggestion: AgentMode? = null) {
    val content = setupCardContent(step, actions)
    val suggest = suggestion?.let { mode ->
        SetupButton(
            stringResource(if (mode == AgentMode.DIRECT_CONTROL) R.string.chat_suggest_direct_accept else R.string.chat_suggest_virtual_accept),
        ) { actions.useMode(mode) }
    }
    SetupCardLayout(content.copy(suggestion = suggest), modifier)
}

@Immutable
data class SetupButton(val label: String, val onClick: () -> Unit)

/** Words and buttons for one card; [SetupCardLayout] decides how they look. */
@Immutable
data class SetupCardContent(
    val title: String,
    val body: String,
    val note: String? = null,
    val primary: SetupButton? = null,
    val secondary: SetupButton? = null,
    /** The other way of working, offered below the card's own buttons. */
    val suggestion: SetupButton? = null,
)

// ---- what each step says (no layout) --------------------------------------------------------

@Composable
private fun setupCardContent(step: SetupStep, a: SetupActions): SetupCardContent = when (step) {
    is SetupStep.Notifications -> SetupCardContent(
        title = stringResource(R.string.setup_notifications_title),
        body = stringResource(
            if (step.mode == AgentMode.DIRECT_CONTROL) R.string.setup_notifications_body_direct else R.string.setup_notifications_body,
        ),
        primary = SetupButton(stringResource(R.string.setup_notifications_allow), a::allowNotifications),
    )

    is SetupStep.WirelessDebugging -> if (step.developerOptionsOff) {
        SetupCardContent(
            title = stringResource(R.string.setup_wireless_title),
            body = stringResource(R.string.setup_developer_options_body),
            primary = SetupButton(stringResource(R.string.setup_open_about_phone), a::openAboutPhone),
        )
    } else {
        SetupCardContent(
            title = stringResource(R.string.setup_wireless_title),
            body = stringResource(R.string.setup_wireless_body),
            note = stringResource(R.string.setup_wireless_note),
            primary = SetupButton(stringResource(R.string.setup_open_developer_options), a::openDeveloperOptions),
        )
    }

    is SetupStep.Pair -> SetupCardContent(
        title = stringResource(if (step.reason == NotPairedReason.KEY_REJECTED) R.string.setup_pair_again_title else R.string.setup_pair_title),
        body = stringResource(
            when (step.reason) {
                NotPairedReason.KEY_REJECTED -> R.string.setup_pair_again_body
                NotPairedReason.PAIRING_TIMED_OUT -> R.string.setup_pair_timed_out_body
                NotPairedReason.NEVER_PAIRED, NotPairedReason.PAIRING_CANCELLED -> R.string.setup_pair_body
            },
        ),
        note = step.problem?.message(LocalContext.current),
        primary = SetupButton(stringResource(R.string.setup_start_pairing), a::startPairing),
    )

    is SetupStep.Pairing -> SetupCardContent(
        title = stringResource(R.string.setup_pairing_title),
        body = stringResource(
            when (step.step) {
                PairingStep.WAITING_FOR_DIALOG -> R.string.setup_pairing_waiting_dialog
                PairingStep.WAITING_FOR_CODE -> R.string.setup_pairing_waiting_code
                PairingStep.EXCHANGING -> R.string.setup_pairing_exchanging
            },
        ),
        // Why the previous attempt failed (wrong code, dialog closed, ...), from the pairing service.
        note = step.problem?.message(LocalContext.current),
        primary = SetupButton(stringResource(R.string.setup_open_wireless_debugging), a::openDeveloperOptions),
        secondary = SetupButton(stringResource(R.string.setup_cancel), a::cancelPairing),
    )

    SetupStep.Connect -> SetupCardContent(
        title = stringResource(R.string.setup_connect_title),
        body = stringResource(R.string.setup_connect_body),
        primary = SetupButton(stringResource(R.string.setup_connect), a::connect),
    )

    is SetupStep.Working -> SetupCardContent(
        title = stringResource(
            when (step.kind) {
                SetupStep.Working.Kind.CHECKING -> R.string.setup_working_checking
                SetupStep.Working.Kind.CONNECTING -> R.string.setup_working_connecting
                SetupStep.Working.Kind.STARTING -> R.string.setup_working_starting
            },
        ),
        body = stringResource(R.string.setup_working_body),
    )

    is SetupStep.Problem -> problemContent(step.reason, a)

    SetupStep.AccessibilityDisclosure -> SetupCardContent(
        title = stringResource(R.string.setup_disclosure_title),
        body = stringResource(R.string.setup_disclosure_body),
        primary = SetupButton(stringResource(R.string.setup_disclosure_review), a::reviewAccessibilityDisclosure),
    )

    SetupStep.AccessibilityOff -> SetupCardContent(
        title = stringResource(R.string.setup_accessibility_title),
        body = stringResource(R.string.setup_accessibility_body),
        primary = SetupButton(stringResource(R.string.setup_open_accessibility), a::openAccessibilitySettings),
    )

    SetupStep.AccessibilityNotRunning -> SetupCardContent(
        title = stringResource(R.string.setup_accessibility_not_running_title),
        body = stringResource(R.string.setup_accessibility_not_running_body),
        primary = SetupButton(stringResource(R.string.setup_open_accessibility), a::openAccessibilitySettings),
    )
}

@Composable
private fun problemContent(reason: ErrorReason, a: SetupActions): SetupCardContent {
    val (title, body) = when (reason) {
        ErrorReason.HAND_LOST -> R.string.setup_error_hand_lost_title to R.string.setup_error_hand_lost_body
        ErrorReason.CONNECT_FAILED -> R.string.setup_error_connect_title to R.string.setup_error_connect_body
        ErrorReason.CONNECT_TIMEOUT -> R.string.setup_error_connect_title to R.string.setup_error_timeout_body
        ErrorReason.SERVICE_NOT_FOUND -> R.string.setup_error_not_found_title to R.string.setup_error_not_found_body
        ErrorReason.HAND_START_FAILED -> R.string.setup_error_hand_start_title to R.string.setup_error_hand_start_body
        ErrorReason.IDENTITY_UNAVAILABLE -> R.string.setup_error_identity_title to R.string.setup_error_identity_body
        ErrorReason.UNSUPPORTED -> R.string.setup_error_unsupported_title to R.string.setup_error_unsupported_body
        ErrorReason.UNEXPECTED -> R.string.setup_error_unexpected_title to R.string.setup_error_unexpected_body
    }
    val retry = SetupButton(
        stringResource(if (reason == ErrorReason.HAND_LOST) R.string.setup_reconnect else R.string.setup_try_again),
        a::connect,
    )
    return SetupCardContent(
        title = stringResource(title),
        body = stringResource(body),
        primary = if (reason == ErrorReason.UNSUPPORTED) null else retry,
        secondary = when (reason) {
            ErrorReason.SERVICE_NOT_FOUND, ErrorReason.CONNECT_FAILED, ErrorReason.HAND_LOST ->
                SetupButton(stringResource(R.string.setup_open_developer_options_short), a::openDeveloperOptions)
            else -> null
        },
    )
}

// ---- layout (restyle freely; keep the inputs) -----------------------------------------------

@Composable
fun SetupCardLayout(content: SetupCardContent, modifier: Modifier = Modifier) {
    val colors = TapirTheme.colors
    val shape = MaterialTheme.shapes.large
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, colors.outline, shape)
            .padding(18.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TapirMascot(size = 32.dp)
            Spacer(Modifier.width(10.dp))
            Text(content.title, style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
        }
        Spacer(Modifier.height(10.dp))
        Text(content.body, style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
        if (content.note != null) {
            Spacer(Modifier.height(6.dp))
            Text(content.note, style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
        }
        if (content.primary != null || content.secondary != null) {
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                content.primary?.let { TapirButton(it.label, it.onClick, Modifier.weight(1f), filled = true) }
                content.secondary?.let { TapirButton(it.label, it.onClick, Modifier.weight(1f)) }
            }
        }
        if (content.suggestion != null) {
            Spacer(Modifier.height(10.dp))
            TapirButton(content.suggestion.label, content.suggestion.onClick, Modifier.fillMaxWidth())
        }
    }
}
