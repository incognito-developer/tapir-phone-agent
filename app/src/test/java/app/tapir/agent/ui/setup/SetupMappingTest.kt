package app.tapir.agent.ui.setup

import app.tapir.agent.R
import app.tapir.agent.adb.PairingProblem
import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.BackendStatus
import app.tapir.agent.core.CoreState
import app.tapir.agent.core.Driver
import app.tapir.agent.core.ErrorReason
import app.tapir.agent.core.NotPairedReason
import app.tapir.agent.core.PairingStep
import app.tapir.agent.core.SetupNeed
import app.tapir.agent.core.WorkingStep
import app.tapir.agent.ui.settings.WorkMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Setup cards and picker status tags work the same for both ways of working. */
class SetupMappingTest {
    @Test
    fun cardsForBothModes() {
        val v = AgentMode.VIRTUAL_SCREEN
        val d = AgentMode.DIRECT_CONTROL
        assertNull(setupStepFor(v, BackendStatus.Ready))
        assertNull(setupStepFor(v, BackendStatus.Resting))
        assertEquals(SetupStep.Notifications(d), setupStepFor(d, BackendStatus.Needs(SetupNeed.NotificationPermission)))
        assertEquals(SetupStep.AccessibilityDisclosure, setupStepFor(d, BackendStatus.Needs(SetupNeed.AccessibilityDisclosure)))
        assertEquals(SetupStep.AccessibilityOff, setupStepFor(d, BackendStatus.Needs(SetupNeed.AccessibilityOff)))
        assertEquals(SetupStep.AccessibilityNotRunning, setupStepFor(d, BackendStatus.Needs(SetupNeed.AccessibilityNotRunning)))
        assertEquals(SetupStep.WirelessDebugging(developerOptionsOff = true), setupStepFor(v, BackendStatus.Needs(SetupNeed.WirelessDebuggingOff(false))))
        assertEquals(SetupStep.WirelessDebugging(developerOptionsOff = false), setupStepFor(v, BackendStatus.Needs(SetupNeed.WirelessDebuggingOff(null))))
        assertEquals(
            SetupStep.Pairing(PairingStep.WAITING_FOR_CODE, PairingProblem.WRONG_CODE),
            setupStepFor(v, BackendStatus.Needs(SetupNeed.Pairing(PairingStep.WAITING_FOR_CODE, PairingProblem.WRONG_CODE))),
        )
        assertEquals(
            SetupStep.Pair(NotPairedReason.PAIRING_TIMED_OUT, PairingProblem.TIMED_OUT),
            setupStepFor(v, BackendStatus.Needs(SetupNeed.NotPaired(NotPairedReason.PAIRING_TIMED_OUT, PairingProblem.TIMED_OUT))),
        )
        assertEquals(SetupStep.Working(SetupStep.Working.Kind.STARTING), setupStepFor(v, BackendStatus.Working(WorkingStep.STARTING_HAND)))
        assertEquals(SetupStep.Problem(ErrorReason.HAND_LOST), setupStepFor(v, BackendStatus.Error(ErrorReason.HAND_LOST)))
        assertNull(setupStepFor(CoreState.ScreenActive(d, 1, null, Driver.AGENT, null)))
    }

    @Test
    fun statusTags() {
        assertEquals(ModeStatusTag(R.string.mode_status_in_use, true), modeStatusTag(BackendStatus.Ready, inUse = true))
        assertEquals(ModeStatusTag(R.string.mode_status_ready, true), modeStatusTag(BackendStatus.Ready, inUse = false))
        assertEquals(ModeStatusTag(R.string.mode_status_resting, true), modeStatusTag(BackendStatus.Resting, inUse = false))
        assertEquals(ModeStatusTag(R.string.mode_status_needs_connect, true), modeStatusTag(BackendStatus.Needs(SetupNeed.Connect), false))
        assertEquals(
            ModeStatusTag(R.string.mode_status_needs_accessibility, false),
            modeStatusTag(BackendStatus.Needs(SetupNeed.AccessibilityOff), false),
        )
        assertEquals(
            ModeStatusTag(R.string.mode_status_needs_agreement, false),
            modeStatusTag(BackendStatus.Needs(SetupNeed.AccessibilityDisclosure), false),
        )
        assertFalse(modeStatusTag(BackendStatus.Error(ErrorReason.CONNECT_FAILED), false).ready)
        // A tag says "ready" exactly when the core would try without the user.
        val all = listOf(
            BackendStatus.Checking, BackendStatus.Ready, BackendStatus.Resting,
            BackendStatus.Working(WorkingStep.CONNECTING), BackendStatus.Error(ErrorReason.UNEXPECTED),
            BackendStatus.Needs(SetupNeed.NotificationPermission), BackendStatus.Needs(SetupNeed.WirelessDebuggingOff(true)),
            BackendStatus.Needs(SetupNeed.NotPaired(NotPairedReason.NEVER_PAIRED)), BackendStatus.Needs(SetupNeed.Pairing(PairingStep.EXCHANGING)),
            BackendStatus.Needs(SetupNeed.Connect), BackendStatus.Needs(SetupNeed.AccessibilityOff),
            BackendStatus.Needs(SetupNeed.AccessibilityNotRunning), BackendStatus.Needs(SetupNeed.AccessibilityDisclosure),
        )
        for (s in all) {
            if (s !is BackendStatus.Working) assertEquals(s.canWorkNow, modeStatusTag(s, false).ready, "$s")
        }
    }

    @Test
    fun forgetPairingIsOfferedOnlyWhenPaired() {
        assertTrue(canForgetPairing(BackendStatus.Ready))
        assertTrue(canForgetPairing(BackendStatus.Resting))
        assertTrue(canForgetPairing(BackendStatus.Needs(SetupNeed.Connect)))
        assertFalse(canForgetPairing(BackendStatus.Needs(SetupNeed.NotPaired(NotPairedReason.NEVER_PAIRED))))
        assertFalse(canForgetPairing(BackendStatus.Needs(SetupNeed.Pairing(PairingStep.WAITING_FOR_DIALOG))))
    }

    @Test
    fun pickerModesMapBothWays() {
        for (m in AgentMode.entries) assertEquals(m, m.toWorkMode().toAgentMode())
        assertEquals(WorkMode.DirectControl, AgentMode.DIRECT_CONTROL.toWorkMode())
    }
}
