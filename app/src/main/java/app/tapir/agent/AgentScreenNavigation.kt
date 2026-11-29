package app.tapir.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/*
 * How the virtual-screen agent screen is opened, shrunk and closed. The decisions are plain
 * functions so they can be tested off-device; the activities only carry them out.
 *
 * Two activities can show the agent screen:
 *  - AgentScreenActivity, the full agent screen (label, Take over / Hand back / Stop). Home
 *    shrinks it into picture-in-picture itself (an ordinary PiP: expanding it restores it).
 *  - AgentPipActivity, a picture-in-picture-only view of the live screen. On API 33+ it is
 *    launched straight into PiP by the invisible AgentPipHostActivity (a launch-into-PiP
 *    window: expanding it brings the host back, which opens the full agent screen and the
 *    PiP-only view closes).
 *  - MainActivity (the chat) itself, when the user leaves it with Home while a virtual screen
 *    runs: it shrinks to PiP and shows only the live screen; expanding it opens the full screen.
 * Closing any of them only closes the view; the agent screen keeps running, unless it was the
 * last of Tapir's windows and no task is in progress (see app.tapir.agent.core.AgentWindows).
 */

/** What of the agent screen is on screen right now. */
enum class AgentView {
    NONE,

    /** A picture-in-picture window (either activity). */
    PIP,

    /** The full agent screen is started and not in picture-in-picture. */
    FULL,
}

/** What a press on the chat pill, a running task card or the notification does. */
enum class AgentScreenEntry {
    /** No virtual screen: there is nothing to show, the chat comes forward. */
    CHAT,

    /** A view is already up: bring the full agent screen forward (expands a PiP window). */
    EXPAND,

    /** API 33+: the invisible host launches the PiP-only view directly into PiP. */
    LAUNCH_INTO_PIP,

    /** API 31–32 (no launch-into-PiP): start the agent screen and move it into PiP on resume. */
    START_THEN_ENTER_PIP,

    /** Picture-in-picture is unavailable or turned off for Tapir: the full agent screen. */
    FULL_SCREEN,
}

/** First API level with ActivityOptions.makeLaunchIntoPip. */
const val LAUNCH_INTO_PIP_API = 33

fun agentScreenEntry(sdkInt: Int, virtualScreenActive: Boolean, view: AgentView, pipAllowed: Boolean): AgentScreenEntry = when {
    !virtualScreenActive -> AgentScreenEntry.CHAT
    view != AgentView.NONE -> AgentScreenEntry.EXPAND
    !pipAllowed -> AgentScreenEntry.FULL_SCREEN
    sdkInt >= LAUNCH_INTO_PIP_API -> AgentScreenEntry.LAUNCH_INTO_PIP
    else -> AgentScreenEntry.START_THEN_ENTER_PIP
}

/** Back (or the close button) on the full agent screen. The chat comes forward either way. */
enum class LeaveFullScreen {
    /** The agent screen shrinks to picture-in-picture over the chat. */
    SHRINK_TO_PIP,

    /** No PiP possible (or no screen left): the view closes, as before. */
    CLOSE,
}

fun leaveFullScreen(virtualScreenActive: Boolean, inPip: Boolean, pipAllowed: Boolean): LeaveFullScreen =
    if (virtualScreenActive && !inPip && pipAllowed) LeaveFullScreen.SHRINK_TO_PIP else LeaveFullScreen.CLOSE

/** What the PiP-only view does after a change. */
enum class PipViewStep {
    STAY,

    /** Closes itself: the screen ended, the full agent screen took over, or it was dismissed. */
    CLOSE,

    /** PiP never happened (refused, or not applied in time) or it was expanded the ordinary way: open the full agent screen instead. */
    HAND_OFF_TO_FULL,
}

/** Where the PiP-only view is in its life. */
enum class PipViewPhase {
    /**
     * Launched into PiP, not confirmed yet. The first frames can report "not in PiP" (the
     * window is moved to the pinned task after the activity starts), so nothing is decided from
     * that; only the PiP-mode callback or the timeout ([PIP_CONFIRM_TIMEOUT_MILLIS]) ends it.
     */
    AWAITING_PIP,

    /** The PiP-mode callback said it is in PiP. */
    IN_PIP,

    /** It left PiP and is waiting to see whether it was expanded (resumed) or dismissed (stopped). */
    LEFT_PIP,

    /** The timeout passed without PiP. */
    PIP_NEVER_CAME,
}

/** How long the PiP-only view waits for the PiP-mode callback before it gives up on PiP. */
const val PIP_CONFIRM_TIMEOUT_MILLIS = 3_000L

/** How long a view that left PiP waits for "resumed" (expanded) before it treats it as dismissed. */
const val PIP_EXIT_SETTLE_MILLIS = 1_500L

/**
 * [started]: at least STARTED. An expansion comes back through the host (launch-into-PiP) or is
 * seen as a resume ([PipExitTracker]); neither the first frames nor leaving PiP decide anything.
 */
fun pipViewStep(virtualScreenActive: Boolean, fullShowing: Boolean, phase: PipViewPhase, started: Boolean): PipViewStep = when {
    !virtualScreenActive || fullShowing -> PipViewStep.CLOSE
    phase == PipViewPhase.AWAITING_PIP || phase == PipViewPhase.IN_PIP || phase == PipViewPhase.LEFT_PIP -> PipViewStep.STAY
    started -> PipViewStep.HAND_OFF_TO_FULL
    else -> PipViewStep.CLOSE
}

/** What leaving picture-in-picture turned out to be, as far as is known at the PiP-mode callback. */
enum class PipExit {
    /** Still in PiP, or a callback that changes nothing. */
    NONE,

    /** It left PiP while stopped: the window was dragged away. */
    DISMISSED,

    /** It left PiP while started: an expansion if a resume follows, a dismissal if a stop does. */
    UNDECIDED,
}

/**
 * Tells an expanded PiP window from a dismissed one whatever order the callbacks come in. When
 * the user drags the window away the system stops the activity (usually before it reports leaving
 * PiP); an expansion resumes it. A resume can also arrive before the PiP-mode callback, so
 * [resumed] checks the activity's own flag too. Pure; one per activity.
 */
class PipExitTracker {
    var inPip: Boolean = false
        private set

    private var stoppedSincePip = false
    private var expandPending = false

    fun pipChanged(inPip: Boolean, started: Boolean): PipExit {
        if (inPip) {
            this.inPip = true
            stoppedSincePip = false
            expandPending = false
            return PipExit.NONE
        }
        if (!this.inPip) return PipExit.NONE
        this.inPip = false
        return if (started && !stoppedSincePip) {
            expandPending = true
            PipExit.UNDECIDED
        } else {
            PipExit.DISMISSED
        }
    }

    /** True once per expansion: the activity came to the front after leaving PiP. */
    fun resumed(inPipNow: Boolean): Boolean {
        if (this.inPip && !inPipNow) {
            // The resume overtook the PiP-mode callback (that callback then changes nothing).
            this.inPip = false
            val expanded = !stoppedSincePip
            stoppedSincePip = false
            return expanded
        }
        val r = expandPending
        expandPending = false
        return r
    }

    fun started() {
        // Shown again in PiP (e.g. the screen came back on): a later exit is judged afresh.
        if (inPip) stoppedSincePip = false
    }

    fun stopped() {
        expandPending = false
        if (inPip) stoppedSincePip = true
    }
}

/**
 * Whether the chat itself shrinks to the agent screen's PiP window when the user leaves it with
 * Home or Recents (like a video app). Only with a running virtual screen, when no agent-screen
 * view is up yet, when PiP is allowed, and not when Tapir itself is opening an agent-screen view.
 */
fun chatLeavesIntoPip(virtualScreenActive: Boolean, view: AgentView, pipAllowed: Boolean, openingAgentView: Boolean): Boolean =
    virtualScreenActive && view == AgentView.NONE && pipAllowed && !openingAgentView

/** What the invisible host does each time it comes to the front. */
enum class PipHostStep {
    /** A request came in (pill, task card, notification): decide with [agentScreenEntry]. */
    HANDLE_REQUEST,

    /** Brought back without a request while hosting a PiP window: the user chose full screen on it. */
    OPEN_FULL,

    /** Nothing to do (recreated by the system with no PiP window): go away. */
    FINISH,
}

fun pipHostStep(hasRequest: Boolean, hosting: Boolean): PipHostStep = when {
    hasRequest -> PipHostStep.HANDLE_REQUEST
    hosting -> PipHostStep.OPEN_FULL
    else -> PipHostStep.FINISH
}

/** The host leaves when its PiP window is gone and it is not in front handling something. */
fun pipHostShouldFinish(hosting: Boolean, pipViewShowing: Boolean, hostInFront: Boolean): Boolean =
    hosting && !pipViewShowing && !hostInFront

/**
 * Which agent-screen view is up, as the two activities report it. Main thread only; process-wide
 * (held by TapirApp) so the chat, the host and the views agree.
 */
class AgentViewTracker {
    private var fullStarted = false
    private var fullInPip = false
    private var pipViewsShowing = 0
    private val _view = MutableStateFlow(AgentView.NONE)
    val view: StateFlow<AgentView> = _view.asStateFlow()

    /** The PiP-only view is started (its PiP window is on screen). */
    private val _pipViewShowing = MutableStateFlow(false)
    val pipViewShowing: StateFlow<Boolean> = _pipViewShowing.asStateFlow()

    /** AgentScreenActivity: onStart/onStop and PiP mode changes. */
    fun fullScreen(started: Boolean, inPip: Boolean) {
        fullStarted = started
        fullInPip = inPip
        publish()
    }

    /**
     * AgentPipActivity: created (true) / destroyed (false). Not onStart/onStop: the window can be
     * stopped for a moment while it is moved into PiP, and that must not look like a dismissal.
     */
    fun pipView(showing: Boolean) {
        pipViewsShowing = (pipViewsShowing + if (showing) 1 else -1).coerceAtLeast(0)
        publish()
    }

    private var chatInPip = false

    /** MainActivity: the chat shrank to the agent screen's PiP window (true) or left it (false). */
    fun chatPip(inPip: Boolean) {
        chatInPip = inPip
        publish()
    }

    /** The chat activity is the PiP window right now (expanding goes through it). */
    val chatIsPip: Boolean get() = chatInPip

    private fun publish() {
        _pipViewShowing.value = pipViewsShowing > 0
        _view.value = when {
            fullStarted && !fullInPip -> AgentView.FULL
            fullStarted || pipViewsShowing > 0 || chatInPip -> AgentView.PIP
            else -> AgentView.NONE
        }
    }
}
