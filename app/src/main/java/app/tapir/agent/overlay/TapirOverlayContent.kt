package app.tapir.agent.overlay

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.util.TypedValue
import android.view.Gravity
import android.view.RoundedCorner
import android.view.View
import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.tapir.agent.MainActivity
import app.tapir.agent.R
import app.tapir.agent.TapirApp
import app.tapir.agent.statusLine
import app.tapir.agent.text
import app.tapir.agent.chat.ResumeOffer
import app.tapir.agent.core.AgentNotification
import app.tapir.agent.core.CoreState
import app.tapir.agent.core.TapirHold
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.ui.chat.ChatItem
import kotlinx.coroutines.delay
import app.tapir.agent.direct.DirectControl
import app.tapir.agent.direct.DirectOverlayContent
import app.tapir.agent.direct.OverlayMode
import app.tapir.agent.direct.OverlayState
import app.tapir.agent.direct.PanelController
import app.tapir.agent.ui.agentscreen.AgentScreenBorder
import app.tapir.agent.ui.agentscreen.BorderSignal
import app.tapir.agent.ui.agentscreen.tone
import app.tapir.agent.ui.components.TapirIcons
import app.tapir.agent.ui.floating.FloatingChat
import app.tapir.agent.ui.floating.FloatingChatSize
import app.tapir.agent.ui.floating.FloatingChatState
import app.tapir.agent.ui.floating.FloatingResume
import app.tapir.agent.ui.theme.TapirTheme
import java.util.EnumMap
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What direct control's overlay looks like: the design's [AgentScreenBorder] around the whole
 * screen, and the design's [FloatingChat] as the panel, fed from the same conversation as the
 * chat screen (messages sent here go to the same agent loop; pending choices can be answered
 * here). The module owns the windows, focus and the stop behaviour; its stop control is drawn
 * as the design's stop icon and placed exactly where FloatingChat leaves its stop slot, so there
 * is one stop button. Beside the capsule, the live log ([LiveLogPane]) floats the last few
 * steps and messages over the screen. All calls on the main thread (the module's contract).
 */
internal object TapirOverlayContent : DirectOverlayContent {
    /** The current session's stop control placement; replaced by each session's windows. */
    private var placement: StopPlacement? = null

    override val stopControlGravity: Int get() = Gravity.TOP or Gravity.START
    override val initialMode: OverlayMode get() = OverlayMode.CAPSULE

    override fun bottomMarginPx(context: Context): Int = dp(context, 16)

    override fun createBorder(context: Context): View {
        val radius = cornerRadiusDp(context)
        // The module installs the view-tree owners on the border window's root.
        return ComposeView(context).apply { setContent { Border(radius) } }
    }

    override fun createStopControl(context: Context): View {
        val view = ComposeView(context).apply { setContent { StopIcon() } }
        val p = StopPlacement(view)
        placement = p
        // The session's windows go away together; do not keep the old view (and the service's
        // context) until the next session.
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                if (placement === p) placement = null
                v.removeOnAttachStateChangeListener(this)
            }
        })
        return view
    }

    override fun createPanel(context: Context, controller: PanelController): View {
        // The module creates the stop control just before the panel, for the same session.
        val stop = placement
        return ComposeView(context).apply {
            setContent { Panel(controller, onStopSlot = { size, rect -> stop?.slot(size, rect) }) }
        }
    }

    override fun createLog(context: Context): View =
        // The module shows it beside the capsule only and hides it for every capture.
        ComposeView(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            setContent { LiveLogPane() }
        }

    override fun onStateChanged(state: OverlayState, stopControl: View, border: View?) {
        // Colours follow the core state inside Compose; only the stop control's place is set here.
        placement?.takeIf { it.view === stopControl }?.apply(state.mode)
    }

    private fun dp(context: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).roundToInt()

    /** The display's own corner radius, so the border follows the glass. */
    private fun cornerRadiusDp(context: Context): Dp {
        val px = runCatching {
            context.getSystemService(WindowManager::class.java).currentWindowMetrics.windowInsets
                .getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius
        }.getOrNull()
        val density = context.resources.displayMetrics.density
        return if (px != null && px > 0) (px / density).dp else 28.dp
    }
}

/**
 * Puts the module's stop control (inside its own touch-taking frame) on FloatingChat's stop slot
 * for the size being shown; back at the frame's origin while the panel is hidden.
 */
private class StopPlacement(val view: View) {
    private val slots = EnumMap<FloatingChatSize, Rect>(FloatingChatSize::class.java)
    private var mode = OverlayMode.CAPSULE

    fun slot(size: FloatingChatSize, rect: Rect) {
        slots[size] = rect
        apply(mode)
    }

    fun apply(mode: OverlayMode) {
        this.mode = mode
        val frame = view.parent as? View ?: return
        val r = mode.toChatSize()?.let { slots[it] }
        frame.translationX = r?.left ?: 0f
        frame.translationY = r?.top ?: 0f
    }
}

@Composable
private fun Border(radius: Dp) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val app = TapirApp.from(context)
    val state by app.core.state.collectAsState()
    val items by app.chat.items.collectAsState()
    val pilot by app.pilot.state.collectAsState()
    val signal = directSignal(state, items, pilot)
    val screenOn = rememberScreenOn(context)
    // Animator duration scale 0 (animations off): a static border. Read again when the signal changes.
    val motion = remember(signal) { ValueAnimator.areAnimatorsEnabled() }
    TapirTheme {
        AgentScreenBorder(signal, cornerRadius = radius, motion = motion, ticking = screenOn)
    }
}

/** Whether the screen is on (interactive), following the system's screen on and off broadcasts. */
@Composable
private fun rememberScreenOn(context: Context): Boolean {
    var on by remember { mutableStateOf(context.getSystemService(PowerManager::class.java)?.isInteractive ?: true) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                on = intent.action != Intent.ACTION_SCREEN_OFF
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        // System broadcasts only; nothing else can reach it.
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        on = context.getSystemService(PowerManager::class.java)?.isInteractive ?: on
        onDispose { context.unregisterReceiver(receiver) }
    }
    return on
}

@Composable
private fun StopIcon() {
    val app = TapirApp.from(androidx.compose.ui.platform.LocalContext.current)
    val state by app.core.state.collectAsState()
    val items by app.chat.items.collectAsState()
    val pilot by app.pilot.state.collectAsState()
    val overlay by DirectControl.overlay.collectAsState()
    TapirTheme {
        val tint = if (overlay.mode == OverlayMode.CHAT) TapirTheme.colors.textSecondary else directSignal(state, items, pilot).tone().strong
        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            // The module's frame carries the description and handles the tap.
            Icon(TapirIcons.Stop, contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
        }
    }
}

@Composable
private fun Panel(controller: PanelController, onStopSlot: (FloatingChatSize, Rect) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val app = TapirApp.from(context)
    val overlay by controller.state.collectAsState()
    val state by app.core.state.collectAsState()
    val items by app.chat.items.collectAsState()
    val busy by app.chat.busy.collectAsState()
    val pilot by app.pilot.state.collectAsState()
    // One per session: the panel's content is made once per session.
    val auto = remember { AutoPanel() }
    // What the compact view needs from it, as state (AutoPanel itself is plain).
    var autoView by remember { mutableStateOf(auto.compact to auto.compactFrom) }
    val sync = { autoView = auto.compact to auto.compactFrom }
    AutoOpen(controller, auto, sync, items, pilot, shown = (state as? CoreState.ScreenActive)?.tapir.let { it != TapirHold.IN_FRONT && it != TapirHold.RETURNING })
    val size = overlay.mode.toChatSize() ?: return
    val focus = LocalFocusManager.current
    // Focus follows the module: when it gives window focus back (Back, outside tap, collapse),
    // the text field lets go too and the panel shows its messages again.
    LaunchedEffect(overlay.inputFocused) {
        if (!overlay.inputFocused) focus.clearFocus(force = true)
    }
    val status = statusText(floatingStatus(state, items, pilot))
    val agentBusy = (state as? CoreState.ScreenActive)?.agentBusy == true
    val signal = directSignal(state, items, pilot)
    // Stopped but not ended: one continue control, in the capsule and in the panel.
    val offer = ResumeOffer.of(directPaused(state), items)
    val resume = offer?.let {
        FloatingResume(
            label = stringResource(if (it is ResumeOffer.HandOverDone) R.string.handover_done else R.string.chat_task_continue),
            // A continue choice or a hand-over already has its buttons in the panel.
            inPanel = it is ResumeOffer.HandBack,
            // "I'm done" in words: a play mark would not say that the user's part is over.
            named = it is ResumeOffer.HandOverDone,
        )
    }
    val screenWidth = LocalConfiguration.current.screenWidthDp
    val landscape = LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val width = if (size == FloatingChatSize.Capsule) {
        // As wide as the capsule itself: transparent margins would take the user's touches.
        Modifier.width(IntrinsicSize.Max)
    } else {
        Modifier.width(min(screenWidth - 24, 480).coerceAtLeast(200).dp)
    }
    TapirTheme {
        FloatingChat(
            size = size,
            state = FloatingChatState(
                screenState = signal.chatScreenState(),
                status = status,
                // The working mark only while the agent works; waiting for the user shows a still dot.
                busy = (busy || agentBusy) && (signal == BorderSignal.RUNNING || signal == BorderSignal.NONE),
                recent = floatingItems(items),
                blocked = signal == BorderSignal.BLOCKED,
                resume = resume,
                showTapir = signal != BorderSignal.RUNNING,
                compact = autoView.first,
                compactFrom = autoView.second,
            ),
            onExpand = { controller.setMode(OverlayMode.CHAT) },
            onCollapse = { controller.setMode(OverlayMode.CAPSULE) },
            onStop = controller::stopSession,
            onSend = { text ->
                auto.onUserSent(answer = asksQuestion(pilot))
                sync()
                app.chat.send(text)
                // Keyboard down, so the user sees the agent work.
                controller.releaseInputFocus()
            },
            // Answering lets go of the panel's typing focus first, so what follows is not held up.
            onChoice = { id, choice ->
                controller.releaseInputFocus()
                app.chat.choose(id, choice)
            },
            modifier = width,
            onDrag = { controller.moveBy(it.x.roundToInt(), it.y.roundToInt()) },
            showStop = false,
            onStopSlotPlaced = onStopSlot,
            onConfirm = { id, answer ->
                controller.releaseInputFocus()
                app.chat.onConfirm(id, answer)
            },
            onHandOverDone = { id ->
                controller.releaseInputFocus()
                app.chat.onHandOverDone(id)
            },
            onResume = {
                controller.releaseInputFocus()
                offer?.let(app.chat::resume)
            },
            // Only the text field takes the keyboard (the module never does it for other touches).
            onInputPressed = controller::requestInputFocus,
            // Tapir in front holds a task and hides the overlay (TapirCore.setTapirInFront).
            onOpenTapir = {
                controller.releaseInputFocus()
                context.startActivity(MainActivity.openIntent(context))
            },
            onUserScroll = { auto.onUserScrolled() },
            onShowConversation = {
                auto.onUserExpanded()
                sync()
            },
            // The whole panel within its room: a share of the screen, never over the keyboard.
            heightLimit = overlay.room?.let { room -> { answer -> PanelHeight.limit(room, landscape, answer) } },
        )
    }
}

/**
 * Opens the panel by itself when the agent starts waiting for an answer and closes it again
 * after ([AutoPanel]). Only the mode changes: the panel stays unfocusable (no keyboard, not
 * "typing" for the core) until the user taps its text field.
 */
@Composable
private fun AutoOpen(controller: PanelController, auto: AutoPanel, sync: () -> Unit, items: List<ChatItem>, pilot: PilotState, shown: Boolean) {
    val overlay by controller.state.collectAsState()
    LaunchedEffect(overlay.mode) {
        auto.onMode(overlay.mode)
        sync()
    }
    val wait = AutoPanel.of(items, pilot)
    LaunchedEffect(wait, shown) {
        val act = auto.onWait(wait, controller.state.value.mode, shown)
        sync()
        when (act) {
            AutoPanel.Act.OPEN -> controller.setMode(OverlayMode.CHAT)
            AutoPanel.Act.CLOSE_LATER -> {
                delay(AutoPanel.ANSWER_SHOWN_MILLIS)
                val now = controller.state.value
                val close = auto.onCloseDue(now.mode, typing = now.inputFocused) == AutoPanel.Act.CLOSE
                sync()
                if (close) controller.setMode(OverlayMode.CAPSULE)
            }
            AutoPanel.Act.CLOSE, AutoPanel.Act.LEAVE -> Unit
        }
    }
}

/** The floating chat's status line in words; the live log says the same while the capsule shows buttons only. */
@Composable
internal fun statusText(status: FloatingStatus): String = when (status) {
    is FloatingStatus.Action -> status.text
    is FloatingStatus.Paused -> stringResource(AgentNotification.pauseLabel(status.cause))
    is FloatingStatus.Blocked -> text(statusLine(status.reason))
    is FloatingStatus.Step -> status.text
    FloatingStatus.Waiting -> stringResource(R.string.floating_status_waiting)
    FloatingStatus.HandOver -> stringResource(R.string.handover_label)
    FloatingStatus.TaskPaused -> stringResource(R.string.pause_requested)
    FloatingStatus.Idle -> stringResource(R.string.screen_state_idle)
}

