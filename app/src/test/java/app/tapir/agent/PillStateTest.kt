package app.tapir.agent

import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.BackendStatus
import app.tapir.agent.core.CoreState
import app.tapir.agent.core.Driver
import app.tapir.agent.pilot.PauseReason
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.ui.agentscreen.AgentScreenState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The chat pill follows the task as well as the screen. */
class PillStateTest {
    private val none = CoreState.NoScreen(AgentMode.VIRTUAL_SCREEN, BackendStatus.Ready)
    private fun screen(driver: Driver = Driver.AGENT, action: String? = null) =
        CoreState.ScreenActive(AgentMode.VIRTUAL_SCREEN, 1, null, driver, action)

    @Test
    fun workingReadsActingEvenBeforeTheScreenOpens() {
        assertEquals(AgentScreenState.AgentActing, pillState(none, PilotState.Working(1, null)))
        assertEquals(AgentScreenState.AgentActing, pillState(screen(), PilotState.Working(2, "Tap")))
    }

    @Test
    fun theUserHoldingTheScreenWins() {
        assertEquals(AgentScreenState.UserControl, pillState(screen(Driver.USER), PilotState.Working(1, null)))
    }

    @Test
    fun otherwiseTheScreensOwnState() {
        assertNull(pillState(none, PilotState.Idle))
        assertEquals(AgentScreenState.Idle, pillState(screen(), PilotState.Paused(PauseReason.StepLimit)))
        assertEquals(AgentScreenState.AgentActing, pillState(screen(action = "Opening"), PilotState.Idle))
    }
}
