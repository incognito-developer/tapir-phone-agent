package app.tapir.agent.core

import app.tapir.agent.R
import app.tapir.agent.pilot.PauseReason
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.WaitReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Closing Tapir's windows on the virtual screen, and the left-behind guard. */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentWindowsTest {
    private val pilot = MutableStateFlow<PilotState>(PilotState.Idle)
    private val mode = MutableStateFlow(AgentMode.VIRTUAL_SCREEN)
    private var screen = true

    private class Ports(val pilot: MutableStateFlow<PilotState>) : AgentWindows.Ports {
        val notes = mutableListOf<BackgroundNote>()
        var closes = 0
        var pauses = 0
        val logs = mutableListOf<String>()

        /** What the pilot does with the pause: pauses so if it still waits (as Pilot.pauseWaiting). */
        var onPause: () -> Unit = {
            if (pilot.value is PilotState.WaitingForUser) {
                pilot.value = PilotState.Working(1, null)
                pilot.value = PilotState.Paused(PauseReason.LeftWaiting)
            }
        }

        override fun note(note: BackgroundNote) {
            notes += note
        }
        override fun closeScreen() {
            closes++
        }
        override fun pauseLeftWaiting() {
            pauses++
            onPause()
        }
        override fun log(line: String) {
            logs += line
        }
    }

    private val ports = Ports(pilot)
    private val minutes = AgentWindows.LEFT_WAITING_MINUTES * 60_000L

    private fun run(body: suspend TestScope.(AgentWindows) -> Unit) = kotlinx.coroutines.test.runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val w = AgentWindows(scope, pilot, mode, { screen }, ports)
            runCurrent()
            body(w)
        } finally {
            scope.cancel()
        }
    }

    /** One window opened, then closed (not a configuration change); the settle passes. */
    private fun TestScope.closeOnly(w: AgentWindows, pip: Boolean = false) {
        w.activityCreated()
        runCurrent()
        w.activityDestroyed(changingConfigurations = false, wasPip = pip)
        advanceTimeBy(AgentWindows.SETTLE_MILLIS + 1)
        runCurrent()
    }

    // ---- closing ------------------------------------------------------------------------------

    @Test
    fun theClosingRulePerPilotState() {
        val v = AgentMode.VIRTUAL_SCREEN
        assertEquals(ClosingOutcome.KEPT_WORKING, AgentWindows.closingOutcome(v, true, PilotState.Working(3, "x")))
        for (r in WaitReason.entries) {
            assertEquals(ClosingOutcome.KEPT_WAITING, AgentWindows.closingOutcome(v, true, PilotState.WaitingForUser(r)), r.name)
        }
        for (s in listOf(PilotState.Idle, PilotState.Paused(PauseReason.TokenBudget), PilotState.Finished("done", true), PilotState.Finished("no", false))) {
            assertEquals(ClosingOutcome.SCREEN_CLOSED, AgentWindows.closingOutcome(v, true, s), s.toString())
            assertEquals(ClosingOutcome.NOTHING_OPEN, AgentWindows.closingOutcome(v, false, s), s.toString())
        }
        // A task in progress before any screen opened is still told about.
        assertEquals(ClosingOutcome.KEPT_WORKING, AgentWindows.closingOutcome(v, false, PilotState.Working(0, null)))
        // Direct control keeps its own rules, whatever the pilot does.
        for (s in listOf(PilotState.Idle, PilotState.Working(1, null), PilotState.WaitingForUser(WaitReason.QUESTION))) {
            assertEquals(ClosingOutcome.DIRECT_CONTROL, AgentWindows.closingOutcome(AgentMode.DIRECT_CONTROL, true, s))
        }
    }

    @Test
    fun closingWithNoTaskClosesTheScreen_aPausedTaskStaysPaused() = run { w ->
        pilot.value = PilotState.Paused(PauseReason.TokenBudget)
        closeOnly(w, pip = true)
        assertEquals(1, ports.closes)
        assertEquals(0, ports.pauses)
        assertTrue(ports.notes.isEmpty())
        assertEquals(listOf("windows: closed (pip dismissed): screen closed: no task"), ports.logs)
    }

    @Test
    fun closingWhileWorkingKeepsEverythingAndSaysSo() = run { w ->
        pilot.value = PilotState.Working(2, null)
        closeOnly(w)
        assertEquals(0, ports.closes)
        assertEquals(listOf(BackgroundNote.WORKING), ports.notes)
        assertEquals(listOf("windows: closed (last window finished): kept: working"), ports.logs)
    }

    @Test
    fun closingWhileWaitingKeepsEverythingSaysSoAndStartsTheGuard() = run { w ->
        w.activityCreated()
        runCurrent()
        pilot.value = PilotState.WaitingForUser(WaitReason.HAND_OVER)
        runCurrent()
        w.removedFromRecents()
        w.activityDestroyed(changingConfigurations = false, wasPip = false)
        advanceTimeBy(AgentWindows.SETTLE_MILLIS + 1)
        runCurrent()
        assertEquals(0, ports.closes)
        assertEquals(listOf(BackgroundNote.WAITING), ports.notes)
        assertEquals(listOf("guard: started (3 min)", "windows: closed (removed from recents): kept: waiting"), ports.logs)
    }

    @Test
    fun notClosing_anotherWindowCameUpInTime_aRecreation_orWindowsLeft() = run { w ->
        // One activity hands over to another (destroyed before the next is created).
        w.activityCreated()
        w.activityDestroyed(changingConfigurations = false, wasPip = false)
        advanceTimeBy(AgentWindows.SETTLE_MILLIS / 2)
        w.activityCreated()
        advanceTimeBy(AgentWindows.SETTLE_MILLIS * 2)
        runCurrent()
        // A configuration change: destroyed and created again, never zero windows.
        w.activityDestroyed(changingConfigurations = true, wasPip = false)
        w.activityCreated()
        // Two windows, one closed (e.g. the PiP view dismissed while the chat stays in Recents).
        w.activityCreated()
        w.activityDestroyed(changingConfigurations = false, wasPip = true)
        advanceTimeBy(AgentWindows.SETTLE_MILLIS * 2)
        runCurrent()
        assertTrue(w.anyWindow.value)
        assertEquals(0, ports.closes)
        assertTrue(ports.notes.isEmpty())
        assertTrue(ports.logs.isEmpty())
    }

    @Test
    fun directControlKeepsItsOwnRules() = run { w ->
        mode.value = AgentMode.DIRECT_CONTROL
        pilot.value = PilotState.Idle
        closeOnly(w)
        assertEquals(0, ports.closes)
        assertTrue(ports.notes.isEmpty())
        assertEquals(listOf("windows: closed (last window finished): direct control: own rules"), ports.logs)
    }

    // ---- the left-behind guard ----------------------------------------------------------------------

    /** Waiting for the user, then every window closed. */
    private fun TestScope.leftWaiting(w: AgentWindows, reason: WaitReason = WaitReason.QUESTION) {
        pilot.value = PilotState.WaitingForUser(reason)
        closeOnly(w)
    }

    @Test
    fun theGuardPausesThenClosesAfterThreeMinutesWithoutAWindow() = run { w ->
        leftWaiting(w)
        advanceTimeBy(minutes - AgentWindows.SETTLE_MILLIS - 10)
        runCurrent()
        assertEquals(0, ports.pauses)
        advanceTimeBy(AgentWindows.SETTLE_MILLIS + 20)
        runCurrent()
        assertEquals(1, ports.pauses)
        assertEquals(1, ports.closes)
        assertEquals(PilotState.Paused(PauseReason.LeftWaiting), pilot.value)
        assertEquals(
            listOf(
                "guard: started (3 min)",
                "windows: closed (last window finished): kept: waiting",
                "guard: fired",
                "guard: task paused; screen closes",
            ),
            ports.logs,
        )
    }

    @Test
    fun theGuardRunsForEveryKindOfWait() = run { w ->
        for (r in WaitReason.entries) {
            ports.pauses = 0
            leftWaiting(w, r)
            advanceTimeBy(minutes + 1)
            runCurrent()
            assertEquals(1, ports.pauses, r.name)
        }
    }

    @Test
    fun aWindowComingBackRestartsTheCount() = run { w ->
        leftWaiting(w)
        advanceTimeBy(minutes - 60_000)
        w.activityCreated() // e.g. the notification's PiP view
        runCurrent()
        w.activityDestroyed(changingConfigurations = false, wasPip = true)
        advanceTimeBy(minutes - 1)
        runCurrent()
        assertEquals(0, ports.pauses)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, ports.pauses)
        assertTrue("guard: cancelled (a window came back)" in ports.logs)
        assertEquals(2, ports.logs.count { it == "guard: started (3 min)" })
    }

    @Test
    fun aWindowInTheBackgroundIsAWindow_noGuard() = run { w ->
        w.activityCreated() // the chat, behind Home or a locked screen: still alive
        pilot.value = PilotState.WaitingForUser(WaitReason.CONFIRMATION)
        advanceTimeBy(minutes * 3)
        runCurrent()
        assertEquals(0, ports.pauses)
        assertTrue(ports.logs.isEmpty())
    }

    @Test
    fun neverWhileWorking_andAnsweringCancelsIt() = run { w ->
        pilot.value = PilotState.Working(1, null)
        closeOnly(w)
        advanceTimeBy(minutes * 3)
        runCurrent()
        assertEquals(0, ports.pauses)
        // Waiting now: the count starts here; the answer (back to work) cancels it.
        pilot.value = PilotState.WaitingForUser(WaitReason.QUESTION)
        runCurrent()
        advanceTimeBy(minutes - 1)
        pilot.value = PilotState.Working(2, null)
        runCurrent()
        advanceTimeBy(minutes * 3)
        runCurrent()
        assertEquals(0, ports.pauses)
        assertEquals("guard: cancelled (no longer waiting)", ports.logs.last())
    }

    @Test
    fun neverInDirectControl() = run { w ->
        mode.value = AgentMode.DIRECT_CONTROL
        leftWaiting(w)
        advanceTimeBy(minutes * 3)
        runCurrent()
        assertEquals(0, ports.pauses)
        assertEquals(0, ports.closes)
        assertTrue(ports.logs.none { it.startsWith("guard") })
    }

    @Test
    fun aTaskThatWentOnAtTheLastMomentKeepsItsScreen() = run { w ->
        ports.onPause = { pilot.value = PilotState.Working(5, null) } // answered just then: not paused
        leftWaiting(w)
        advanceTimeBy(minutes + AgentWindows.PAUSE_SETTLE_MILLIS + 1)
        runCurrent()
        assertEquals(1, ports.pauses)
        assertEquals(0, ports.closes)
        assertEquals("guard: the task went on; screen kept", ports.logs.last())
    }

    // ---- the notification's title --------------------------------------------------------------------

    @Test
    fun theNotificationTitleSaysWhatTheTaskIsDoing() {
        assertEquals(R.string.notification_title_working, notificationTitleRes(false, PilotState.Working(1, null)))
        for (r in listOf(WaitReason.QUESTION, WaitReason.CONFIRMATION, WaitReason.APP_ACCESS)) {
            assertEquals(R.string.notification_title_waiting, notificationTitleRes(false, PilotState.WaitingForUser(r)), r.name)
        }
        assertEquals(R.string.notification_title_hand_over, notificationTitleRes(false, PilotState.WaitingForUser(WaitReason.HAND_OVER)))
        for (s in listOf(PilotState.Idle, PilotState.Paused(PauseReason.ScreenGone), PilotState.Finished("done", true))) {
            assertEquals(R.string.notification_title_open, notificationTitleRes(false, s), s.toString())
        }
        // None of the four: the user holds the screen unasked, or the state is not known.
        assertEquals(R.string.notification_title, notificationTitleRes(false, PilotState.WaitingForUser(WaitReason.USER_IN_CONTROL)))
        assertEquals(R.string.notification_title, notificationTitleRes(false, null))
        // Direct control keeps its own title.
        assertEquals(R.string.notification_title_direct, notificationTitleRes(true, PilotState.Working(1, null)))
    }

    // ---- the words -----------------------------------------------------------------------------------

    @Test
    fun theNewStringsExistInBothLanguagesAndTheMinutesAreAnArgument() {
        val names = listOf(
            "background_working", "background_waiting", "notification_title_working", "notification_title_waiting",
            "notification_title_hand_over", "notification_title_open", "pause_left_waiting", "alert_left_waiting_title",
            "alert_left_waiting_text",
        )
        for (dir in listOf("values", "values-ko")) {
            val xml = File("src/main/res/$dir/strings.xml").readText()
            for (n in names) assertEquals(1, Regex("<string name=\"$n\">").findAll(xml).count(), "$dir $n")
            for (n in listOf("background_waiting", "pause_left_waiting")) {
                val text = Regex("<string name=\"$n\">(.*?)</string>").find(xml)!!.groupValues[1]
                assertTrue("%1\$d" in text, "$dir $n")
            }
        }
    }
}
