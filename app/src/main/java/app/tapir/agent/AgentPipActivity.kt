package app.tapir.agent

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.core.app.PictureInPictureModeChangedInfo
import androidx.core.util.Consumer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.AgentWindows
import app.tapir.agent.core.AndroidCoreLog
import app.tapir.agent.core.CoreState
import app.tapir.agent.core.TapirCore
import app.tapir.agent.core.VirtualScreenSurface
import app.tapir.agent.ui.agentscreen.AgentPings
import app.tapir.agent.ui.agentscreen.AgentScreenState
import app.tapir.agent.ui.theme.TapirTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The agent screen as a picture-in-picture window only (API 33+): the live screen in its frame,
 * with Take over and Stop. Launched straight into PiP by [AgentPipHostActivity]; never shown full
 * screen. Choosing full screen on the window brings the host back (which opens
 * [AgentScreenActivity]) and the platform removes this window; dragging it away just closes it.
 * Either way the agent screen keeps running while a task is in progress; dismissed as the last of
 * Tapir's windows with none in progress, the agent screen closes too ([AgentWindows]). Nothing
 * is decided from the first frames: PiP is
 * confirmed by the PiP-mode callback (see [PipViewPhase]). Not exported.
 */
class AgentPipActivity : ComponentActivity() {
    private val app: TapirApp get() = TapirApp.from(this)
    private val core: TapirCore get() = app.core
    private var handledOff = false
    private var tracked = false
    private val exits = PipExitTracker()
    private var phase = PipViewPhase.AWAITING_PIP
    private var waiting: Job? = null

    private val pipListener = Consumer<PictureInPictureModeChangedInfo> { info ->
        val started = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        if (info.isInPictureInPictureMode) {
            confirmPip()
            return@Consumer
        }
        when (exits.pipChanged(inPip = false, started = started)) {
            PipExit.NONE -> Unit // e.g. a "not in PiP" before PiP was ever confirmed: decides nothing
            PipExit.DISMISSED -> close("dismissed")
            PipExit.UNDECIDED -> {
                // Expanded the ordinary way (resume follows) or dismissed (stop follows). The usual
                // expansion goes through the host, which opens the full screen; this one closes.
                phase = PipViewPhase.LEFT_PIP
                waiting?.cancel()
                waiting = lifecycleScope.launch {
                    delay(PIP_EXIT_SETTLE_MILLIS)
                    close("left PiP without coming back")
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Created (not started) is what the host and the tracker follow: see AgentViewTracker.pipView.
        if (savedInstanceState == null) {
            app.views.pipView(showing = true)
            tracked = true
        }
        addOnPictureInPictureModeChangedListener(pipListener)
        if (isInPictureInPictureMode) confirmPip() else waitForPip()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(core.state, app.views.view) { _, _ -> }.collect { step() }
            }
        }
        setContent {
            TapirTheme {
                val state by core.state.collectAsState()
                val surface by core.surface.collectAsState()
                val screen = (surface as? VirtualScreenSurface)?.screen
                val active = (state as? CoreState.ScreenActive)?.takeIf { it.mode == AgentMode.VIRTUAL_SCREEN }
                val size = screen?.size?.collectAsState()?.value
                val pings = remember { AgentPings() }
                SideEffect {
                    setPictureInPictureParams(agentPipParams(this, active?.driver, size?.width, size?.height, autoEnter = false))
                }
                val noApp = noAppShown(core) && active != null && screen != null
                AgentPipFrame(state = active?.agentScreenState() ?: AgentScreenState.Stopped, pings = pings) {
                    LiveAgentScreen(screen = screen, pings = pings, touchEnabled = false, noApp = noApp, compact = true)
                }
            }
        }
    }

    /**
     * Launch-into-PiP moves the window to the pinned task after the activity has started, so the
     * first frames read "not in PiP". Wait for the PiP-mode callback; only if none comes in time
     * (and the flag still says no) is PiP treated as refused.
     */
    private fun waitForPip() {
        waiting = lifecycleScope.launch {
            delay(PIP_CONFIRM_TIMEOUT_MILLIS)
            if (phase != PipViewPhase.AWAITING_PIP) return@launch
            if (isInPictureInPictureMode) {
                confirmPip()
            } else {
                Log.w(TAG, "no picture-in-picture after ${PIP_CONFIRM_TIMEOUT_MILLIS}ms")
                phase = PipViewPhase.PIP_NEVER_CAME
                step()
            }
        }
    }

    private fun confirmPip() {
        waiting?.cancel()
        waiting = null
        exits.pipChanged(inPip = true, started = true)
        phase = PipViewPhase.IN_PIP
        step()
    }

    override fun onStart() {
        super.onStart()
        exits.started()
        core.setUiVisible(true)
    }

    override fun onResume() {
        super.onResume()
        if (exits.resumed(isInPictureInPictureMode)) handOff()
    }

    override fun onStop() {
        exits.stopped()
        core.setUiVisible(false)
        super.onStop()
        // Dragged away while the exit was undecided: it was a dismissal.
        if (phase == PipViewPhase.LEFT_PIP) close("dismissed")
    }

    override fun onDestroy() {
        removeOnPictureInPictureModeChangedListener(pipListener)
        if (tracked && !isChangingConfigurations) {
            tracked = false
            app.views.pipView(showing = false)
        }
        super.onDestroy()
    }

    private fun step() {
        if (isFinishing || handledOff) return
        val decision = pipViewStep(
            virtualScreenActive = core.virtualScreen() != null,
            fullShowing = app.views.view.value == AgentView.FULL,
            phase = phase,
            started = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
        )
        when (decision) {
            PipViewStep.STAY -> Unit
            PipViewStep.CLOSE -> close(
                when {
                    core.virtualScreen() == null -> "no screen"
                    app.views.view.value == AgentView.FULL -> "full showing"
                    phase == PipViewPhase.PIP_NEVER_CAME -> "PiP never came"
                    else -> "not in front"
                },
            )
            PipViewStep.HAND_OFF_TO_FULL -> handOff()
        }
    }

    private fun close(reason: String) {
        if (isFinishing || handledOff) return
        AndroidCoreLog.info("agent screen: PiP-only view closes ($reason)")
        waiting?.cancel()
        finish()
    }

    private fun handOff() {
        if (isFinishing || handledOff) return
        handledOff = true
        AndroidCoreLog.info("agent screen: PiP-only view hands off to the full screen")
        waiting?.cancel()
        startActivity(AgentScreenActivity.intent(this))
        finish()
    }

    companion object {
        private const val TAG = "TapirPipView"

        /** Started by [AgentPipHostActivity] only, into its own task (no NEW_TASK). */
        fun intent(context: Context): Intent = Intent(context, AgentPipActivity::class.java)
    }
}
