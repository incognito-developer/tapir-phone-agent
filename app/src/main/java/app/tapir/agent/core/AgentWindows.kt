package app.tapir.agent.core

import app.tapir.agent.pilot.PauseReason
import app.tapir.agent.pilot.PilotState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What closing Tapir's last window leads to (see [AgentWindows]). */
internal enum class ClosingOutcome(val label: String) {
    /** The virtual screen's task works on; the user is told it does. */
    KEPT_WORKING("kept: working"),

    /** The virtual screen's task waits for the user; told, and the left-behind guard runs. */
    KEPT_WAITING("kept: waiting"),

    /** No task in progress: the virtual agent screen closes (its service and notification go). */
    SCREEN_CLOSED("screen closed: no task"),

    /** Virtual screen chosen, but neither a screen nor a task: nothing to do. */
    NOTHING_OPEN("nothing open"),

    /** Direct control keeps its own rules. */
    DIRECT_CONTROL("direct control: own rules"),
}

/** Which closing it was, for the log only (what it leads to does not depend on it). */
internal enum class ClosingKind(val label: String) {
    PIP_DISMISSED("pip dismissed"),
    REMOVED_FROM_RECENTS("removed from recents"),

    /** The last of Tapir's activities finished otherwise (e.g. Back on the only one left). */
    LAST_WINDOW("last window finished"),
}

/** The short note shown at the moment Tapir's windows close while a task goes on. */
internal enum class BackgroundNote { WORKING, WAITING }

/**
 * One rule for the virtual screen: while a task is in progress (the pilot works or waits for the
 * user), closing Tapir's windows changes nothing but a short note ([BackgroundNote]); with none in
 * progress (idle, paused, finished, stopped) it closes the agent screen too. Direct control keeps
 * its own rules. Pure (unit-tested); TapirApp feeds it every activity's creation and destruction
 * and the removal of a task from Recents, and carries out its [Ports]. Main thread.
 *
 * - Closing is an explicit dismissal that leaves no window at all: no activity of Tapir's alive in
 *   any task (the PiP view dismissed, Tapir removed from Recents, the last activity finished).
 *   Home, another app or the screen turning off destroy nothing and are not closing. A re-creation
 *   for a configuration change is no change. The count must stay at zero for [settleMillis] (one
 *   activity hands over to another; a removal from Recents is reported apart from the
 *   destructions) before it is decided.
 * - Left-behind guard: while the virtual screen's task waits for the user (any wait) and no window
 *   exists, for [leftWaitingMillis] without a break, the task is paused
 *   ([PauseReason.LeftWaiting]) and, once it is, the agent screen closed. A window coming back,
 *   the wait ending or the mode changing cancels the count; it starts afresh from the next time.
 *   Never while the agent works.
 */
internal class AgentWindows(
    private val scope: CoroutineScope,
    private val pilot: StateFlow<PilotState>,
    private val mode: StateFlow<AgentMode>,
    /** A virtual agent screen exists now. */
    private val screenOpen: () -> Boolean,
    private val ports: Ports,
    private val settleMillis: Long = SETTLE_MILLIS,
    private val leftWaitingMillis: Long = LEFT_WAITING_MINUTES * 60_000L,
    private val pauseSettleMillis: Long = PAUSE_SETTLE_MILLIS,
) {
    interface Ports {
        fun note(note: BackgroundNote)

        /** Closes the virtual agent screen without stopping the task ([TapirCore.closeVirtualScreen]). */
        fun closeScreen()

        /** Pauses the task if it still waits for the user ([app.tapir.agent.pilot.Pilot.pauseWaiting]). */
        fun pauseLeftWaiting()

        /** Fixed words and numbers only. */
        fun log(line: String)
    }

    private var alive = 0
    private var recreating = 0
    private val _anyWindow = MutableStateFlow(false)

    /** At least one of Tapir's activities is alive (in any task, in front or not). */
    val anyWindow: StateFlow<Boolean> = _anyWindow.asStateFlow()

    private var settle: Job? = null
    private var lastWasPip = false
    private var recents = false
    private var recentsExpiry: Job? = null
    private var guard: Job? = null

    init {
        scope.launch {
            combine(pilot, mode, _anyWindow) { p, m, w -> Guard(p is PilotState.WaitingForUser, m == AgentMode.VIRTUAL_SCREEN, !w) }
                .distinctUntilChanged()
                .collect(::onGuard)
        }
    }

    /** An activity of Tapir's was created. */
    fun activityCreated() {
        if (recreating > 0) {
            recreating--
            return
        }
        alive++
        settle?.cancel()
        settle = null
        _anyWindow.value = true
    }

    /**
     * An activity of Tapir's was destroyed; [changingConfigurations]: it is re-created at once;
     * [wasPip]: it was a picture-in-picture window (for the log).
     */
    fun activityDestroyed(changingConfigurations: Boolean, wasPip: Boolean) {
        if (changingConfigurations) {
            recreating++
            return
        }
        if (alive == 0) return
        alive--
        if (alive > 0) return
        lastWasPip = wasPip
        _anyWindow.value = false
        settle?.cancel()
        settle = scope.launch {
            delay(settleMillis)
            settle = null
            if (alive == 0) closed()
        }
    }

    /** The user removed one of Tapir's tasks from Recents (the service's onTaskRemoved). */
    fun removedFromRecents() {
        recents = true
        // Only for a closing that follows at once; a task removed while other windows stay is none.
        recentsExpiry?.cancel()
        recentsExpiry = scope.launch {
            delay(settleMillis * 2)
            if (settle == null) recents = false
        }
    }

    private fun closed() {
        val kind = when {
            recents -> ClosingKind.REMOVED_FROM_RECENTS
            lastWasPip -> ClosingKind.PIP_DISMISSED
            else -> ClosingKind.LAST_WINDOW
        }
        recents = false
        recentsExpiry?.cancel()
        recentsExpiry = null
        val outcome = closingOutcome(mode.value, screenOpen(), pilot.value)
        ports.log("windows: closed (${kind.label}): ${outcome.label}")
        when (outcome) {
            ClosingOutcome.KEPT_WORKING -> ports.note(BackgroundNote.WORKING)
            ClosingOutcome.KEPT_WAITING -> ports.note(BackgroundNote.WAITING)
            ClosingOutcome.SCREEN_CLOSED -> ports.closeScreen()
            ClosingOutcome.NOTHING_OPEN, ClosingOutcome.DIRECT_CONTROL -> Unit
        }
    }

    private data class Guard(val waiting: Boolean, val virtual: Boolean, val noWindow: Boolean) {
        val armed get() = waiting && virtual && noWindow
    }

    private fun onGuard(g: Guard) {
        if (g.armed) {
            if (guard?.isActive == true) return
            guard = scope.launch {
                ports.log("guard: started ($LEFT_WAITING_MINUTES min)")
                delay(leftWaitingMillis)
                guard = null
                ports.log("guard: fired")
                // Apart from this job: the pause itself changes the state the guard follows.
                scope.launch { pauseThenClose() }
            }
            return
        }
        val running = guard ?: return
        guard = null
        val why = when {
            !g.noWindow -> "a window came back"
            !g.waiting -> "no longer waiting"
            else -> "not the virtual screen"
        }
        running.cancel()
        ports.log("guard: cancelled ($why)")
    }

    /**
     * The pause first: a screen closed under a waiting task would end its wait as "screen gone".
     * Closed only once the task did pause so; if the user answered at that moment, it works on.
     */
    private suspend fun pauseThenClose() {
        ports.pauseLeftWaiting()
        val after = withTimeoutOrNull(pauseSettleMillis) {
            pilot.first { it !is PilotState.Working && it !is PilotState.WaitingForUser }
        }
        if (after == PilotState.Paused(PauseReason.LeftWaiting)) {
            ports.log("guard: task paused; screen closes")
            ports.closeScreen()
        } else {
            ports.log("guard: the task went on; screen kept")
        }
    }

    companion object {
        /** The user's number: minutes without any Tapir window while waiting before the task pauses. */
        const val LEFT_WAITING_MINUTES = 3

        const val SETTLE_MILLIS = 1_000L
        const val PAUSE_SETTLE_MILLIS = 5_000L

        /** What closing Tapir's last window leads to. Pure. */
        fun closingOutcome(mode: AgentMode, screenOpen: Boolean, pilot: PilotState): ClosingOutcome = when {
            mode != AgentMode.VIRTUAL_SCREEN -> ClosingOutcome.DIRECT_CONTROL
            pilot is PilotState.Working -> ClosingOutcome.KEPT_WORKING
            pilot is PilotState.WaitingForUser -> ClosingOutcome.KEPT_WAITING
            screenOpen -> ClosingOutcome.SCREEN_CLOSED
            else -> ClosingOutcome.NOTHING_OPEN
        }
    }
}
