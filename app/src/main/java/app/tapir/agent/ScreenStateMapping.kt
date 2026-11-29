package app.tapir.agent

import app.tapir.agent.core.CoreState
import app.tapir.agent.core.Driver
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.ui.agentscreen.AgentScreenState

/** How the design's [AgentScreenState] reads the core's screen state. */
internal fun CoreState.ScreenActive.agentScreenState(): AgentScreenState = when {
    driver == Driver.USER -> AgentScreenState.UserControl
    agentBusy -> AgentScreenState.AgentActing
    else -> AgentScreenState.Idle
}

/** The chat pill: null when there is no agent screen. */
internal fun CoreState.pillState(): AgentScreenState? = (this as? CoreState.ScreenActive)?.agentScreenState()

/**
 * The chat pill, following the task as well as the screen: the user holding the screen reads
 * "you're in control", a working task reads "acting" (also before its screen opens), otherwise
 * the screen's own state. Null with no screen and no working task. Pure.
 */
internal fun pillState(core: CoreState, pilot: PilotState): AgentScreenState? {
    val screen = core as? CoreState.ScreenActive
    if (screen?.driver == Driver.USER) return AgentScreenState.UserControl
    if (pilot is PilotState.Working) return AgentScreenState.AgentActing
    return screen?.agentScreenState()
}
