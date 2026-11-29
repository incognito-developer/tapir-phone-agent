package app.tapir.agent

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.PictureInPictureModeChangedInfo
import androidx.core.util.Consumer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.CoreState
import app.tapir.agent.core.TapirCore
import app.tapir.agent.core.VirtualScreenSurface
import app.tapir.agent.hand.screen.VirtualScreen
import app.tapir.agent.hand.screen.VirtualScreenView
import app.tapir.agent.ui.agentscreen.AgentPings
import app.tapir.agent.ui.agentscreen.AgentScreen
import app.tapir.agent.ui.agentscreen.AgentScreenFrame
import app.tapir.agent.ui.agentscreen.AgentScreenState
import app.tapir.agent.ui.agentscreen.NoAppOnScreen
import app.tapir.agent.ui.theme.TapirTheme

/**
 * The full agent screen: the live virtual display inside the design's frame, with its label and
 * Take over / Hand back / Stop. Specific to the virtual-display backend. Not exported; reached
 * through explicit intents only (from [AgentPipHostActivity], the chat, the PiP-only view and
 * the Take over actions).
 *
 * Opening: the chat pill, a task card and the notification show the agent screen as a PiP window
 * first (see AgentScreenNavigation.kt); this full screen comes from choosing full screen on that
 * window, from pressing the pill again while it is up, or from Take over. On API 31–32 the PiP
 * window is this activity itself, started with [startInPipIntent].
 *
 * Leaving: Home (or Recents) shrinks it to picture-in-picture while a screen exists, with gesture
 * navigation through auto-enter and with button navigation through [onUserLeaveHint]. Back and
 * the close button also shrink it to PiP and bring the chat forward ([leaveFullScreen]); only
 * when PiP is not possible does the view close. The agent screen keeps running either way.
 */
class AgentScreenActivity : ComponentActivity() {
    private val app: TapirApp get() = TapirApp.from(this)
    private val core: TapirCore get() = app.core
    private var inPip by mutableStateOf(false)
    private var started = false
    private val pipListener = Consumer<PictureInPictureModeChangedInfo> {
        inPip = it.isInPictureInPictureMode
        if (inPip) startingInPip = false
        report()
    }

    /** Asked to come up as a PiP window (API 31–32): enter PiP on the next resume, show only the frame till then. */
    private var startingInPip by mutableStateOf(false)

    /** The params last handed to the system; used for the explicit entry too. */
    private var pipParams: PictureInPictureParams? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        inPip = isInPictureInPictureMode
        addOnPictureInPictureModeChangedListener(pipListener)
        // A recreated activity must not repeat its launch action (it would take over again
        // after the user handed back).
        if (savedInstanceState == null) handle(intent)
        onBackPressedDispatcher.addCallback(this) { leave() }
        setContent {
            TapirTheme {
                AgentScreenHost(
                    core = core,
                    inPip = inPip || startingInPip,
                    onClose = { leave() },
                    onParams = {
                        pipParams = it
                        setPictureInPictureParams(it)
                    },
                    onScreenGoneInPip = { finish() },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onStart() {
        super.onStart()
        started = true
        report()
        core.setUiVisible(true)
    }

    override fun onResume() {
        super.onResume()
        if (!startingInPip) return
        if (isInPictureInPictureMode || !hasVirtualScreen() || !enterPip()) startingInPip = false
    }

    override fun onStop() {
        started = false
        report()
        core.setUiVisible(false)
        super.onStop()
    }

    /** Tells the tracker whether the full screen or a PiP window is up (a PiP-only view closes when this one is full). */
    private fun report() {
        app.views.fullScreen(started = started, inPip = inPip || startingInPip)
    }

    /**
     * Home / Recents with button navigation: auto-enter only follows the gesture-navigation swipe
     * home, so enter explicitly here. With gesture navigation the system has already moved the
     * activity to PiP when this runs (auto-enter happens while pausing, before the hint is
     * delivered), so the in-PiP check keeps the two from firing twice. Not called for Back (that
     * goes through [leave]; the chat is started with NO_USER_ACTION), and never while finishing.
     */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (isFinishing || isChangingConfigurations || isInPictureInPictureMode) return
        if (!hasVirtualScreen()) return
        enterPip()
    }

    private fun enterPip(): Boolean {
        val params = pipParams ?: agentPipParams(this, core, autoEnter = true)
        return try {
            enterPictureInPictureMode(params)
        } catch (e: IllegalStateException) {
            // PiP not allowed right now (e.g. the user turned it off for Tapir).
            android.util.Log.w("TapirAgentScreen", "picture-in-picture not entered: ${e.javaClass.simpleName}")
            false
        }
    }

    private fun hasVirtualScreen(): Boolean = core.virtualScreen() != null

    /**
     * Back and close: the chat comes forward and the agent screen shrinks to PiP over it; the
     * view only closes when PiP is not possible. The agent screen keeps running either way.
     */
    private fun leave() {
        val shrink = leaveFullScreen(hasVirtualScreen(), isInPictureInPictureMode, pipAllowed(this)) == LeaveFullScreen.SHRINK_TO_PIP
        // PiP first, while still resumed; then the chat (NO_USER_ACTION: no second PiP entry).
        val shrunk = shrink && enterPip()
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NO_USER_ACTION),
        )
        if (!shrunk) finish()
    }

    override fun onDestroy() {
        removeOnPictureInPictureModeChangedListener(pipListener)
        super.onDestroy()
    }

    private fun handle(intent: Intent?) {
        if (intent == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        when (intent.action) {
            ACTION_TAKE_OVER -> core.takeOver()
            ACTION_OPEN_IN_PIP -> if (!isInPictureInPictureMode) {
                startingInPip = true
                report()
            }
            else -> Unit // ACTION_OPEN or anything else: just show the full screen
        }
    }

    companion object {
        const val ACTION_OPEN = "app.tapir.agent.action.OPEN_AGENT_SCREEN"
        const val ACTION_TAKE_OVER = "app.tapir.agent.action.TAKE_OVER"
        private const val ACTION_OPEN_IN_PIP = "app.tapir.agent.action.OPEN_AGENT_SCREEN_IN_PIP"

        /** The full agent screen (expands it when it is in PiP). */
        fun intent(context: Context, action: String = ACTION_OPEN): Intent =
            Intent(context, AgentScreenActivity::class.java).setAction(action)

        /** API 31–32: the agent screen as a PiP window (entered on resume; no launch-into-PiP there). */
        fun startInPipIntent(context: Context): Intent =
            intent(context, ACTION_OPEN_IN_PIP).addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)

        /** Opens (or expands from PiP) the agent screen and switches to user control. */
        fun takeOverPendingIntent(context: Context): PendingIntent = PendingIntent.getActivity(
            context, 1, intent(context, ACTION_TAKE_OVER), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}

@Composable
private fun AgentScreenHost(
    core: TapirCore,
    inPip: Boolean,
    onClose: () -> Unit,
    onParams: (PictureInPictureParams) -> Unit,
    onScreenGoneInPip: () -> Unit,
) {
    val state by core.state.collectAsState()
    val surface by core.surface.collectAsState()
    val screen: VirtualScreen? = (surface as? VirtualScreenSurface)?.screen
    // Only a virtual screen is shown here; a direct-control session has no picture to show.
    val active = (state as? CoreState.ScreenActive)?.takeIf { it.mode == AgentMode.VIRTUAL_SCREEN }
    val uiState = active?.agentScreenState() ?: AgentScreenState.Stopped
    val size = screen?.size?.collectAsState()?.value
    // The display's size as apps see it: the frame turns with it (and the PiP window's shape too).
    val aspect = screenAspect(size?.width, size?.height)
    val pings = remember { AgentPings() }
    val userControl = uiState == AgentScreenState.UserControl
    val noApp = noAppShown(core) && active != null && screen != null

    val context = LocalContext.current
    SideEffect {
        onParams(agentPipParams(context, active?.driver, size?.width, size?.height, autoEnter = active != null))
    }
    LaunchedEffect(active == null, inPip) {
        if (active == null && inPip) onScreenGoneInPip()
    }
    val directMode = core.mode.collectAsState().value == AgentMode.DIRECT_CONTROL
    LaunchedEffect(directMode) {
        if (directMode) onClose()
    }

    val live: @Composable () -> Unit = {
        // Touch reaches the agent screen only while the user is in control, never in PiP.
        LiveAgentScreen(screen = screen, pings = pings, touchEnabled = userControl && !inPip, noApp = noApp, compact = inPip)
    }

    if (inPip) {
        AgentPipFrame(state = uiState, pings = pings) { live() }
    } else {
        AgentScreen(
            state = uiState,
            appLabel = active?.app?.label,
            nextAction = active?.agentAction,
            onClose = onClose,
            onTakeOver = core::takeOver,
            onHandBack = core::handBack,
            onStop = core::stopScreen,
            pings = pings,
            screenAspectRatio = aspect,
            blocked = active?.blocked?.let { text(statusLine(it)) },
        ) { live() }
    }
}

/** The PiP window's content: the live screen in a thin frame. */
@Composable
internal fun AgentPipFrame(state: AgentScreenState, pings: AgentPings, content: @Composable () -> Unit) {
    AgentScreenFrame(
        state = state,
        pings = pings,
        borderWidth = 2.dp,
        cornerRadius = 10.dp,
        modifier = Modifier.fillMaxSize().padding(2.dp),
    ) { content() }
}

/**
 * [TapirCore.noAppShown] for a window that shows the virtual screen: collected only while the
 * window is started (only then is the screen's task list read for it).
 */
@Composable
internal fun noAppShown(core: TapirCore): Boolean {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var shown by remember(core) { mutableStateOf(false) }
    LaunchedEffect(core, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            core.noAppShown.collect { shown = it }
        }
    }
    return shown
}

/**
 * The live virtual display; forwards the user's touches only when [touchEnabled]. [noApp]: no app
 * is on it ([TapirCore.noAppShown]), so [NoAppOnScreen] lies over the picture ([compact] in a PiP
 * window). The display stays underneath, so the picture is back in the same frame as it goes.
 */
@Composable
internal fun LiveAgentScreen(screen: VirtualScreen?, pings: AgentPings, touchEnabled: Boolean, noApp: Boolean = false, compact: Boolean = false) {
    Box(Modifier.fillMaxSize()) {
        LiveDisplay(screen, pings, touchEnabled)
        if (noApp) NoAppOnScreen(compact)
    }
}

@Composable
private fun LiveDisplay(screen: VirtualScreen?, pings: AgentPings, touchEnabled: Boolean) {
    AndroidView(
        factory = { ctx ->
            VirtualScreenView(ctx).apply {
                onAgentTouchListener = VirtualScreenView.OnAgentTouchListener { action, _, x, y ->
                    if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                        val r = contentRect
                        if (!r.isEmpty) pings.ping((x - r.left) / r.width(), (y - r.top) / r.height())
                    }
                }
            }
        },
        update = { view ->
            view.screen = screen
            view.isTouchForwardingEnabled = touchEnabled && screen != null
        },
        onRelease = { view ->
            view.isTouchForwardingEnabled = false
            view.screen = null
            view.onAgentTouchListener = null
        },
        modifier = Modifier.fillMaxSize(),
    )
}
