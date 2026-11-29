package app.tapir.agent.ui.setup

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.tapir.agent.R
import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.BackendStatus
import app.tapir.agent.core.SetupNeed
import app.tapir.agent.ui.chat.TapirButton
import app.tapir.agent.ui.components.TapirMascot
import app.tapir.agent.ui.settings.AccessibilityExplainer
import app.tapir.agent.ui.settings.WorkMode
import app.tapir.agent.ui.settings.WorkModePicker
import app.tapir.agent.ui.settings.WorkModeStatus
import app.tapir.agent.ui.theme.TapirTheme

/** The picker's status tag for one way of working. Pure (unit-tested). */
data class ModeStatusTag(@param:StringRes val label: Int, val ready: Boolean)

/** [inUse]: a screen / session of this way of working is open right now. */
fun modeStatusTag(status: BackendStatus, inUse: Boolean): ModeStatusTag = when {
    inUse -> ModeStatusTag(R.string.mode_status_in_use, ready = true)
    else -> when (status) {
        BackendStatus.Ready -> ModeStatusTag(R.string.mode_status_ready, true)
        BackendStatus.Resting -> ModeStatusTag(R.string.mode_status_resting, true)
        BackendStatus.Checking -> ModeStatusTag(R.string.mode_status_checking, false)
        // Connecting and starting the hand read the same to the user.
        is BackendStatus.Working -> ModeStatusTag(R.string.mode_status_connecting, false)
        is BackendStatus.Error -> ModeStatusTag(R.string.mode_status_error, false)
        is BackendStatus.Needs -> when (status.need) {
            SetupNeed.NotificationPermission -> ModeStatusTag(R.string.mode_status_needs_notifications, false)
            is SetupNeed.WirelessDebuggingOff -> ModeStatusTag(R.string.mode_status_needs_wireless, false)
            is SetupNeed.NotPaired -> ModeStatusTag(R.string.mode_status_needs_pairing, false)
            is SetupNeed.Pairing -> ModeStatusTag(R.string.mode_status_pairing, false)
            // Paired: the next task connects by itself.
            SetupNeed.Connect -> ModeStatusTag(R.string.mode_status_needs_connect, true)
            SetupNeed.AccessibilityDisclosure -> ModeStatusTag(R.string.mode_status_needs_agreement, false)
            SetupNeed.AccessibilityOff -> ModeStatusTag(R.string.mode_status_needs_accessibility, false)
            SetupNeed.AccessibilityNotRunning -> ModeStatusTag(R.string.mode_status_accessibility_not_running, false)
        }
    }
}

fun AgentMode.toWorkMode(): WorkMode = when (this) {
    AgentMode.VIRTUAL_SCREEN -> WorkMode.VirtualScreen
    AgentMode.DIRECT_CONTROL -> WorkMode.DirectControl
}

fun WorkMode.toAgentMode(): AgentMode = when (this) {
    WorkMode.VirtualScreen -> AgentMode.VIRTUAL_SCREEN
    WorkMode.DirectControl -> AgentMode.DIRECT_CONTROL
}

/** True if there is a pairing to forget (the virtual screen got past pairing at some point). */
fun canForgetPairing(virtualScreen: BackendStatus): Boolean {
    val need = (virtualScreen as? BackendStatus.Needs)?.need
    return virtualScreen != BackendStatus.Checking && need !is SetupNeed.NotPaired && need !is SetupNeed.Pairing &&
        need !is SetupNeed.WirelessDebuggingOff && need != SetupNeed.NotificationPermission
}

/**
 * The Settings tab: how Tapir works (the only place besides an accepted suggestion where the
 * mode changes), and two entries: Accessibility settings (only the user turns the service on or
 * off) and forgetting the pairing (asks first).
 *
 * @param brainSetup the model settings ([app.tapir.agent.ui.settings.BrainSetup]).
 * @param loginMethod the login choice ([app.tapir.agent.ui.settings.LoginMethodPicker]).
 * @param appLevels the per-app levels entry ([app.tapir.agent.ui.settings.AppLevelsEntry]).
 * @param dataEntry deleting the conversation and records ([app.tapir.agent.ui.settings.DeleteConversationEntry]).
 * @param about licences, the legal pages and the version, last ([app.tapir.agent.ui.settings.AboutSection]).
 */
@Composable
fun SettingsTab(
    selected: AgentMode,
    virtualScreen: ModeStatusTag,
    directControl: ModeStatusTag,
    canForget: Boolean,
    onSelect: (AgentMode) -> Unit,
    onOpenAccessibility: () -> Unit,
    onForgetPairing: () -> Unit,
    modifier: Modifier = Modifier,
    brainSetup: (@Composable () -> Unit)? = null,
    loginMethod: (@Composable () -> Unit)? = null,
    appLevels: (@Composable () -> Unit)? = null,
    limits: (@Composable () -> Unit)? = null,
    dataEntry: (@Composable () -> Unit)? = null,
    about: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        WorkModePicker(
            selected = selected.toWorkMode(),
            virtualScreen = WorkModeStatus(stringResource(virtualScreen.label), virtualScreen.ready),
            directControl = WorkModeStatus(stringResource(directControl.label), directControl.ready),
            onSelect = { onSelect(it.toAgentMode()) },
        )
        brainSetup?.invoke()
        loginMethod?.invoke()
        appLevels?.invoke()
        limits?.invoke()
        // What the accessibility permission lets Tapir do, right above the entry that opens it.
        AccessibilityExplainer()
        SettingsEntry(
            title = stringResource(R.string.settings_accessibility_title),
            body = stringResource(R.string.settings_accessibility_body),
        ) {
            TapirButton(stringResource(R.string.setup_open_accessibility), onOpenAccessibility, Modifier.fillMaxWidth())
        }
        if (canForget) {
            var confirming by rememberSaveable { mutableStateOf(false) }
            if (!confirming) {
                SettingsEntry(
                    title = stringResource(R.string.settings_forget_title),
                    body = stringResource(R.string.settings_forget_body),
                ) {
                    TapirButton(stringResource(R.string.settings_forget_title), { confirming = true }, Modifier.fillMaxWidth())
                }
            } else {
                SettingsEntry(
                    title = stringResource(R.string.settings_forget_confirm_title),
                    body = stringResource(R.string.settings_forget_confirm_body),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TapirButton(
                            stringResource(R.string.settings_forget_confirm),
                            {
                                confirming = false
                                onForgetPairing()
                            },
                            Modifier.weight(1f),
                            filled = true,
                        )
                        TapirButton(stringResource(R.string.setup_cancel), { confirming = false }, Modifier.weight(1f))
                    }
                }
            }
        }
        dataEntry?.invoke()
        about?.invoke()
    }
}

@Composable
internal fun SettingsEntry(title: String, body: String, actions: @Composable () -> Unit) {
    val colors = TapirTheme.colors
    val shape = MaterialTheme.shapes.large
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, colors.outline, shape)
            .padding(18.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
        Spacer(Modifier.height(6.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
        Spacer(Modifier.height(14.dp))
        actions()
    }
}

/** An honest empty tab: says plainly that there is nothing here (yet). */
@Composable
fun EmptyTab(@StringRes title: Int, @StringRes body: Int, modifier: Modifier = Modifier) {
    val colors = TapirTheme.colors
    Column(
        modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        TapirMascot(size = 72.dp)
        Spacer(Modifier.height(16.dp))
        Text(stringResource(title), style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
        Spacer(Modifier.height(6.dp))
        Text(stringResource(body), style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
    }
}
