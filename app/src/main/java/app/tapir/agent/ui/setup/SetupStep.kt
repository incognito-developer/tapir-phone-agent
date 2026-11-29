package app.tapir.agent.ui.setup

import app.tapir.agent.adb.PairingProblem
import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.BackendStatus
import app.tapir.agent.core.CoreState
import app.tapir.agent.core.ErrorReason
import app.tapir.agent.core.NotPairedReason
import app.tapir.agent.core.PairingStep
import app.tapir.agent.core.SetupNeed
import app.tapir.agent.core.WorkingStep

/** What the setup card asks of the user. Pure mapping from the core state; no layout here. */
sealed interface SetupStep {
    /** [mode] decides why notifications are asked for. */
    data class Notifications(val mode: AgentMode) : SetupStep

    // Virtual screen
    data class WirelessDebugging(val developerOptionsOff: Boolean) : SetupStep
    data class Pair(val reason: NotPairedReason, val problem: PairingProblem? = null) : SetupStep
    data class Pairing(val step: PairingStep, val problem: PairingProblem? = null) : SetupStep
    data object Connect : SetupStep
    data class Working(val kind: Kind) : SetupStep {
        enum class Kind { CHECKING, CONNECTING, STARTING }
    }
    data class Problem(val reason: ErrorReason) : SetupStep

    // Direct control
    data object AccessibilityDisclosure : SetupStep
    data object AccessibilityOff : SetupStep
    data object AccessibilityNotRunning : SetupStep
}

/** Null when nothing is missing (the chosen way of working can run, or a screen exists). */
fun setupStepFor(state: CoreState): SetupStep? = when (state) {
    is CoreState.ScreenActive -> null
    is CoreState.NoScreen -> setupStepFor(state.mode, state.backend)
}

/** The step for one way of working in [status]; null when it can run without the user. */
fun setupStepFor(mode: AgentMode, status: BackendStatus): SetupStep? = when (status) {
    BackendStatus.Ready, BackendStatus.Resting -> null
    BackendStatus.Checking -> SetupStep.Working(SetupStep.Working.Kind.CHECKING)
    is BackendStatus.Working -> SetupStep.Working(
        when (status.step) {
            WorkingStep.CONNECTING -> SetupStep.Working.Kind.CONNECTING
            WorkingStep.STARTING_HAND -> SetupStep.Working.Kind.STARTING
        },
    )
    is BackendStatus.Error -> SetupStep.Problem(status.reason)
    is BackendStatus.Needs -> when (val n = status.need) {
        SetupNeed.NotificationPermission -> SetupStep.Notifications(mode)
        is SetupNeed.WirelessDebuggingOff -> SetupStep.WirelessDebugging(developerOptionsOff = n.developerOptionsOn == false)
        is SetupNeed.NotPaired -> SetupStep.Pair(n.reason, n.problem)
        is SetupNeed.Pairing -> SetupStep.Pairing(n.step, n.problem)
        SetupNeed.Connect -> SetupStep.Connect
        SetupNeed.AccessibilityDisclosure -> SetupStep.AccessibilityDisclosure
        SetupNeed.AccessibilityOff -> SetupStep.AccessibilityOff
        SetupNeed.AccessibilityNotRunning -> SetupStep.AccessibilityNotRunning
    }
}

/** What the setup card's buttons do. Implemented by [SetupController]. */
interface SetupActions {
    fun allowNotifications()
    fun openDeveloperOptions()
    fun openAboutPhone()
    fun startPairing()
    fun cancelPairing()
    fun connect()

    /**
     * Opens Accessibility settings at Tapir's service, after the accessibility disclosure has been
     * agreed to (it is shown first otherwise). Tapir never turns the service on itself.
     */
    fun openAccessibilitySettings()

    /** Shows the accessibility disclosure (direct control is not agreed to yet). */
    fun reviewAccessibilityDisclosure()

    /** The user accepted the suggested way of working (the card's suggestion button). */
    fun useMode(mode: AgentMode)
}
