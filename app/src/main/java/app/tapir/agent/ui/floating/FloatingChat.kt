package app.tapir.agent.ui.floating

import android.content.res.Configuration
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.drop
import app.tapir.agent.R
import app.tapir.agent.ui.agentscreen.AgentScreenState
import app.tapir.agent.ui.agentscreen.StateTone
import app.tapir.agent.ui.agentscreen.tone
import app.tapir.agent.ui.chat.AgentText
import app.tapir.agent.ui.chat.ChatItem
import app.tapir.agent.ui.chat.ButtonsOnlyNote
import app.tapir.agent.ui.chat.ChoiceButtonsWithNote
import app.tapir.agent.ui.chat.ConfirmAnswer
import app.tapir.agent.ui.chat.ConfirmAnswerButtons
import app.tapir.agent.ui.chat.ConfirmCard
import app.tapir.agent.ui.chat.HandOverCard
import app.tapir.agent.ui.chat.IconTap
import app.tapir.agent.ui.chat.TapirButton
import app.tapir.agent.ui.chat.TaskCard
import app.tapir.agent.ui.chat.ThoughtLine
import app.tapir.agent.ui.chat.UserBubble
import app.tapir.agent.ui.components.TapirIcons
import app.tapir.agent.ui.components.TapirSpinner
import app.tapir.agent.ui.theme.TapirTheme

/** How much of the conversation floats over the screen the agent is working on. */
enum class FloatingChatSize {
    /** One line of status. Where every task starts. */
    Capsule,

    /** A translucent panel that opens upward from the capsule: recent messages and a text field. */
    Panel,
}

/**
 * @param status one line saying what the agent is doing right now.
 * @param busy whether the agent is working (spins the marker) or waiting.
 * @param recent the tail of the conversation, newest last. The panel draws it as Tapir's chat
 *   screen does ([panelMessages]: words, thoughts, task cards folded to their latest step),
 *   scrolling through the last [PANEL_MESSAGES] items, with what waits for an answer below.
 * @param resume the continue control while the task or the screen is stopped ([FloatingResume]).
 */
@Immutable
data class FloatingChatState(
    val screenState: AgentScreenState,
    val status: String,
    val busy: Boolean,
    val recent: List<ChatItem> = emptyList(),
    /**
     * The agent cannot see the screen ([status] says why). Drawn in the stopped tone with a
     * crossed-out eye instead of the dot, so it reads apart from acting, standing by and the
     * user's control.
     */
    val blocked: Boolean = false,
    val resume: FloatingResume? = null,
    /**
     * A button that brings Tapir's own screen to the front ([TapirIcons.Tapir]): offered while
     * the agent is not working (it waits for the user, cannot see the screen, or has no task).
     */
    val showTapir: Boolean = false,
    /**
     * The compact answer view (the panel opened by itself for something to answer): only the
     * messages from [compactFrom] on (the question, or the confirmation once answered), not the
     * history, and one control that shows the whole conversation.
     */
    val compact: Boolean = false,
    val compactFrom: String? = null,
)

/**
 * A way to get a stopped task going again: the capsule shows it as a play button described by
 * [label], or as [label] in words when [named] (a hand-over's "I'm done"); the panel shows a
 * [label] button too when [inPanel] (otherwise the choice or hand-over it stands for is already
 * among the panel's pending answers).
 */
@Immutable
data class FloatingResume(val label: String, val inPanel: Boolean, val named: Boolean = false)

/** The capsule's colours: who drives, or the stopped tone while the screen is blocked. */
@Composable
private fun FloatingChatState.tone(): StateTone =
    if (blocked) StateTone(TapirTheme.colors.stopped, TapirTheme.colors.stoppedSoft) else screenState.tone()

private const val TRANSLUCENCY = 0.82f

/**
 * The conversation while the agent works on the real screen, like a game's chat window:
 * it floats at the bottom, the agent keeps working underneath, and the user can read and
 * write without stopping it.
 *
 * It starts as a capsule and opens upward, in place, into a translucent panel whose messages
 * scroll (what waits for an answer stays below them, always in view). While the
 * text field has focus the panel drops its messages and keeps only the status line and the
 * field, so it sits small on top of the keyboard. Stop is reachable in both sizes.
 *
 * This draws the content only. The window it lives in, its position and its size on screen
 * belong to the host; [onDrag] reports how far the user dragged the handle so the host can
 * move the window.
 *
 * @param showStop false when the host draws its own stop control (direct control's overlay
 *   module owns the stop button). An empty slot of the same size stays in its place.
 * @param onStopSlotPlaced where that slot is, in this composable's root coordinates (px), so the
 *   host can put its stop control exactly there. Called for the size being shown.
 */
@Composable
fun FloatingChat(
    size: FloatingChatSize,
    state: FloatingChatState,
    onExpand: () -> Unit,
    onCollapse: () -> Unit,
    onStop: () -> Unit,
    onSend: (String) -> Unit,
    onChoice: (itemId: String, choiceId: String) -> Unit,
    modifier: Modifier = Modifier,
    onDrag: (Offset) -> Unit = {},
    showStop: Boolean = true,
    onStopSlotPlaced: ((FloatingChatSize, Rect) -> Unit)? = null,
    onConfirm: (itemId: String, answer: ConfirmAnswer) -> Unit = { _, _ -> },
    onHandOverDone: (itemId: String) -> Unit = {},
    onResume: () -> Unit = {},
    onInputPressed: () -> Unit = {},
    onOpenTapir: () -> Unit = {},
    /** The user dragged the panel's messages (to read back): not a scroll that follows new text. */
    onUserScroll: () -> Unit = {},
    /** The compact view's control: the whole conversation. */
    onShowConversation: () -> Unit = {},
    /**
     * The panel's height limit in px for the height of everything but its messages (the answer
     * view); null: none. Within it the messages shrink and scroll, and so does a waiting
     * hand-over's text (its done button stays in view).
     */
    heightLimit: ((answerHeight: Int) -> Int)? = null,
) {
    val stop: @Composable (FloatingChatSize, Color) -> Unit = { s, tint ->
        StopSlot(s, tint, showStop, onStop, onStopSlotPlaced)
    }
    AnimatedContent(
        targetState = size,
        modifier = modifier,
        transitionSpec = { fadeIn() togetherWith fadeOut() },
        contentAlignment = Alignment.BottomCenter,
        label = "floatingChat",
    ) { target ->
        when (target) {
            FloatingChatSize.Capsule -> Capsule(state, onExpand, stop, onDrag, onResume, onOpenTapir)
            FloatingChatSize.Panel -> Panel(
                state, onCollapse, stop, onSend, onChoice, onDrag, onConfirm, onHandOverDone, onResume, onInputPressed, onOpenTapir,
                onUserScroll, onShowConversation, heightLimit,
            )
        }
    }
}

@Composable
private fun Capsule(
    state: FloatingChatState,
    onExpand: () -> Unit,
    stop: @Composable (FloatingChatSize, Color) -> Unit,
    onDrag: (Offset) -> Unit,
    onResume: () -> Unit,
    onOpenTapir: () -> Unit,
) {
    val tone = state.tone()
    val drag by rememberUpdatedState(onDrag)
    // Stopped but not ended: buttons only (continue, Tapir, open chat, stop), so the capsule
    // stays narrow on a small phone; the live log says why it stopped.
    val paused = state.resume != null
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Row(
            Modifier
                .widthIn(max = 320.dp)
                .heightIn(min = 44.dp)
                .clip(CircleShape)
                .background(tone.soft.copy(alpha = 0.92f))
                .border(1.dp, tone.strong.copy(alpha = 0.35f), CircleShape)
                .pointerInput(Unit) { detectDragGestures { change, amount -> change.consume(); drag(amount) } }
                .clickable(
                    role = Role.Button,
                    onClickLabel = stringResource(R.string.cd_expand_chat),
                    onClick = onExpand,
                )
                .padding(start = if (paused) 4.dp else 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.resume != null) {
                // One tap goes on, without opening the chat. Gives way first if the row is too narrow.
                if (state.resume.named) {
                    NamedResumeButton(state.resume.label, tone, onResume, Modifier.weight(1f, fill = false))
                } else {
                    PlayButton(state.resume.label, tone, onResume)
                }
            } else {
                StatusMark(state)
                Spacer(Modifier.width(8.dp))
                Text(
                    state.status,
                    color = tone.strong,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(2.dp))
            }
            if (state.showTapir) TapirTap(tone.strong, onOpenTapir)
            Spacer(Modifier.width(4.dp))
            // Reads as "opens the chat": a chat bubble and an arrow up, in their own outlined chip
            // (the whole capsule takes the tap).
            Row(
                Modifier
                    .clip(CircleShape)
                    .border(1.dp, tone.strong.copy(alpha = 0.5f), CircleShape)
                    .padding(horizontal = 6.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(TapirIcons.Chat, contentDescription = null, tint = tone.strong, modifier = Modifier.size(15.dp))
                Icon(TapirIcons.ChevronUp, contentDescription = null, tint = tone.strong, modifier = Modifier.size(15.dp))
            }
            stop(FloatingChatSize.Capsule, tone.strong)
        }
    }
}

@Composable
private fun Panel(
    state: FloatingChatState,
    onCollapse: () -> Unit,
    stop: @Composable (FloatingChatSize, Color) -> Unit,
    onSend: (String) -> Unit,
    onChoice: (String, String) -> Unit,
    onDrag: (Offset) -> Unit,
    onConfirm: (String, ConfirmAnswer) -> Unit,
    onHandOverDone: (String) -> Unit,
    onResume: () -> Unit,
    onInputPressed: () -> Unit,
    onOpenTapir: () -> Unit,
    onUserScroll: () -> Unit,
    onShowConversation: () -> Unit,
    heightLimit: ((Int) -> Int)?,
) {
    val colors = TapirTheme.colors
    val shape = RoundedCornerShape(24.dp)
    var typing by remember { mutableStateOf(false) }
    val drag by rememberUpdatedState(onDrag)
    // The panel's and the message area's heights as last laid out: the rest is the answer view.
    var panelPx by remember { mutableIntStateOf(0) }
    var messagesPx by remember { mutableIntStateOf(0) }
    // The messages' whole height, scrolled part included: in the compact view they are the
    // question itself, so they count as part of the answer view.
    var messagesContentPx by remember { mutableIntStateOf(0) }
    val all = panelMessages(state.recent)
    val shown = if (!state.compact) all else compactMessages(state.recent, state.compactFrom)
    val showsMessages = !typing && shown.isNotEmpty()
    val answerPx = panelPx - (if (showsMessages) messagesPx else 0) + (if (showsMessages && state.compact) messagesContentPx else 0)
    val limit = heightLimit?.invoke(answerPx.coerceAtLeast(0))
    val density = LocalDensity.current
    Column(
        Modifier
            .fillMaxWidth()
            .then(if (limit != null) Modifier.heightIn(max = with(density) { limit.toDp() }) else Modifier)
            .onSizeChanged { panelPx = it.height }
            .clip(shape)
            .background(colors.surface.copy(alpha = TRANSLUCENCY))
            .border(1.dp, colors.outline, shape)
            .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
    ) {
        // Handle: the one place that moves the window instead of talking to the agent.
        Box(
            Modifier
                .fillMaxWidth()
                .height(22.dp)
                .pointerInput(Unit) { detectDragGestures { change, amount -> change.consume(); drag(amount) } },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(width = 36.dp, height = 4.dp).background(colors.outline, CircleShape))
        }

        if (!typing) {
            if (state.compact && all.size > shown.size) ShowConversation(onShowConversation)
            if (showsMessages) {
                // Within a height limit the messages give way: they shrink and scroll.
                val area = if (limit != null) Modifier.weight(1f, fill = false) else Modifier
                MessageArea(shown, onUserScroll, area.onSizeChanged { messagesPx = it.height }, onContentHeight = { messagesContentPx = it })
            }
            // Whatever waits for the user, wherever it is in the conversation, and the continue
            // control: always below the messages.
            val pending = PanelPending.of(state.recent)
            val resume = state.resume?.takeIf { it.inPanel }
            PendingAnswers(pending, resume, onChoice, onConfirm, onHandOverDone, onResume, heightLimited = limit != null)
            if (shown.isNotEmpty() || !pending.isEmpty || resume != null) Spacer(Modifier.height(4.dp))
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusMark(state)
            Spacer(Modifier.width(8.dp))
            Text(
                state.status,
                color = if (state.blocked) state.tone().strong else colors.textSecondary,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (state.showTapir) TapirTap(colors.textSecondary, onOpenTapir)
            IconTap(TapirIcons.ChevronDown, stringResource(R.string.cd_collapse_chat), onCollapse, Modifier.size(40.dp))
            stop(FloatingChatSize.Panel, colors.textSecondary)
        }

        SmallInput(onSend = onSend, onFocus = { typing = it }, onPressed = onInputPressed)
    }
}

/**
 * The panel's messages in full, newest at the bottom, in an area that grows up to
 * [messageAreaShare] of the screen height and then scrolls. It follows new messages unless the
 * user has scrolled up to read; scrolling here is a touch on the panel (it never pauses) and
 * does not move the window (only the handle does).
 */
@Composable
private fun MessageArea(
    shown: List<ChatItem>,
    onUserScroll: () -> Unit,
    modifier: Modifier = Modifier,
    onContentHeight: (Int) -> Unit = {},
) {
    val config = LocalConfiguration.current
    val landscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
    val maxHeight = (config.screenHeightDp * messageAreaShare(landscape)).dp
    val scroll = rememberScrollState()
    var viewportPx by remember { mutableIntStateOf(0) }
    val contentHeight by rememberUpdatedState(onContentHeight)
    LaunchedEffect(scroll) { snapshotFlow { viewportPx + scroll.maxValue }.collect { contentHeight(it) } }
    val slack = with(LocalDensity.current) { FOLLOW_SLACK.roundToPx() }
    var follow by remember { mutableStateOf(true) }
    // Only the user's own scrolling decides whether to follow (a longer list moves the end, not them).
    LaunchedEffect(scroll) {
        // Its first value is the state before any scrolling: not the user's doing.
        snapshotFlow { scroll.isScrollInProgress }.drop(1).collect { scrolling ->
            if (!scrolling) follow = followsNewest(scroll.value, scroll.maxValue, slack)
        }
    }
    // New text (or the first layout) moves the end: go there while following.
    LaunchedEffect(scroll) {
        snapshotFlow { scroll.maxValue }.collect { max -> if (follow && scroll.value != max) scroll.scrollTo(max) }
    }
    val userScroll by rememberUpdatedState(onUserScroll)
    // The chat screen's own pieces. Taps here only fold and unfold; none takes the keyboard.
    Column(
        modifier
            .fillMaxWidth()
            .heightIn(max = maxHeight)
            // Watches (never takes) the finger: a drag past the touch slop is the user scrolling.
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    while (true) {
                        val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        if (kotlin.math.abs(change.position.y - down.position.y) > viewConfiguration.touchSlop) {
                            userScroll()
                            break
                        }
                    }
                }
            }
            .onSizeChanged { viewportPx = it.height }
            .verticalScroll(scroll),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        shown.forEach { item ->
            key(item.id) {
                when (item) {
                    is ChatItem.User -> UserBubble(item.text)
                    is ChatItem.Agent -> AgentText(item.text, item.detail, selectableDetail = false)
                    is ChatItem.Thought -> ThoughtLine(item)
                    is ChatItem.Task -> TaskCard(item, foldsToLatest = true)
                    // Dealt with: folded lines (the cards' answers live below the messages).
                    is ChatItem.Confirm -> ConfirmCard(item, onAnswer = {})
                    is ChatItem.HandOver -> HandOverCard(item, onDone = {})
                    is ChatItem.Progress, is ChatItem.Choices -> Unit
                }
            }
        }
    }
}

/** The compact view's one way to the whole conversation. */
@Composable
private fun ShowConversation(onClick: () -> Unit) {
    val colors = TapirTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(TapirIcons.ChevronUp, contentDescription = null, tint = colors.textSecondary, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(stringResource(R.string.floating_show_conversation), color = colors.textSecondary, style = MaterialTheme.typography.labelMedium)
    }
}

/**
 * A waiting hand-over's text against the messages, for the room left under the panel's height
 * limit: three parts of four go to the hand-over (it is what the user needs now).
 */
private const val HAND_OVER_WEIGHT = 3f

/** A waiting hand-over's text at most this tall where the panel has no height limit; it scrolls. */
private val HAND_OVER_MAX_HEIGHT = 200.dp

/** Within this of the end counts as "at the newest message". */
private val FOLLOW_SLACK = 24.dp

/** Brings Tapir's own screen to the front: the mascot's outline, 40 dp to touch. */
@Composable
private fun TapirTap(tint: Color, onClick: () -> Unit) {
    IconTap(TapirIcons.Tapir, stringResource(R.string.cd_open_tapir), onClick, Modifier.size(40.dp), tint = tint)
}

/** The capsule's continue control: a filled disc with a play mark, 40 dp to touch. */
@Composable
private fun PlayButton(label: String, tone: StateTone, onClick: () -> Unit) {
    Box(
        Modifier
            .size(40.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClickLabel = label, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(30.dp).background(tone.strong, CircleShape), contentAlignment = Alignment.Center) {
            Icon(TapirIcons.Play, contentDescription = label, tint = tone.soft, modifier = Modifier.size(18.dp))
        }
    }
}

/**
 * The capsule's continue control in words (a hand-over's done button): a filled pill, 40 dp high
 * to touch, its label on one line (cut short rather than pushing the other buttons out).
 */
@Composable
private fun NamedResumeButton(label: String, tone: StateTone, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .heightIn(min = 40.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = tone.soft,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .background(tone.strong, CircleShape)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

/** The panel's pending choices, held action, hand-over and continue button. */
@Composable
private fun ColumnScope.PendingAnswers(
    pending: PanelPending,
    resume: FloatingResume?,
    onChoice: (String, String) -> Unit,
    onConfirm: (String, ConfirmAnswer) -> Unit,
    onHandOverDone: (String) -> Unit,
    onResume: () -> Unit,
    heightLimited: Boolean,
) {
    val colors = TapirTheme.colors
    for (row in pending.choices) {
        Spacer(Modifier.height(8.dp))
        ChoiceButtonsWithNote(row, { onChoice(row.id, it) }, gap = 8.dp)
    }
    // A held action or a hand-over is answered here too: on the real screen there is no
    // other place to do it. The piece of screen it is about is the screen behind the panel.
    pending.confirm?.let { confirm ->
        Spacer(Modifier.height(8.dp))
        Text(confirm.action, color = colors.textPrimary, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(8.dp))
        ConfirmAnswerButtons(confirm, { onConfirm(confirm.id, it) }, gap = 8.dp)
        Spacer(Modifier.height(6.dp))
        ButtonsOnlyNote(stringResource(R.string.confirm_buttons_only))
    }
    pending.handOver?.let { handOver ->
        Spacer(Modifier.height(8.dp))
        // Title, why and what to do, and the privacy line, as on the chat's card. Within the
        // panel's height limit this part takes most of the room left and scrolls; the done
        // button below it always shows.
        val text = if (heightLimited) Modifier.weight(HAND_OVER_WEIGHT, fill = false) else Modifier.heightIn(max = HAND_OVER_MAX_HEIGHT)
        // Each hand-over starts at its top.
        key(handOver.id) {
            Column(
                text.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(handOver.title, color = colors.textPrimary, style = MaterialTheme.typography.bodyMedium)
                Text(handOver.body, color = colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.handover_privacy), color = colors.textMuted, style = MaterialTheme.typography.bodySmall)
            }
        }
        Spacer(Modifier.height(8.dp))
        TapirButton(stringResource(R.string.handover_done), { onHandOverDone(handOver.id) }, Modifier.fillMaxWidth(), filled = true)
    }
    resume?.let { r ->
        Spacer(Modifier.height(8.dp))
        TapirButton(r.label, onResume, Modifier.fillMaxWidth(), filled = true, icon = TapirIcons.Play)
    }
}

@Composable
private fun StopSlot(
    size: FloatingChatSize,
    tint: Color,
    showStop: Boolean,
    onStop: () -> Unit,
    onPlaced: ((FloatingChatSize, Rect) -> Unit)?,
) {
    val placed = if (onPlaced != null) Modifier.onGloballyPositioned { onPlaced(size, it.boundsInRoot()) } else Modifier
    if (showStop) {
        IconTap(TapirIcons.Stop, stringResource(R.string.action_stop), onStop, Modifier.size(40.dp).then(placed), tint = tint)
    } else {
        Spacer(Modifier.size(40.dp).then(placed))
    }
}

@Composable
private fun StatusMark(state: FloatingChatState) {
    val tone = state.tone()
    Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
        if (state.blocked) {
            Icon(TapirIcons.EyeOff, contentDescription = null, tint = tone.strong, modifier = Modifier.size(14.dp))
        } else if (state.busy) {
            TapirSpinner(tone.strong, size = 14.dp)
        } else {
            Box(Modifier.size(8.dp).background(tone.strong, CircleShape))
        }
    }
}

@Composable
private fun SmallInput(onSend: (String) -> Unit, onFocus: (Boolean) -> Unit, onPressed: () -> Unit) {
    val colors = TapirTheme.colors
    val pressed by rememberUpdatedState(onPressed)
    var text by rememberSaveable { mutableStateOf("") }
    val send = {
        val trimmed = text.trim()
        if (trimmed.isNotEmpty()) {
            onSend(trimmed)
            text = ""
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(colors.surface)
            .border(1.dp, colors.outline, CircleShape)
            .padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .weight(1f)
                // The one touch that may take the keyboard: the host makes its window focusable
                // on the finger's down, before the field takes focus on the up.
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        pressed()
                    }
                }
                .padding(vertical = 10.dp),
        ) {
            if (text.isEmpty()) {
                Text(
                    stringResource(R.string.floating_placeholder),
                    color = colors.textMuted,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            BasicTextField(
                value = text,
                onValueChange = { text = it },
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.textPrimary),
                cursorBrush = SolidColor(colors.textPrimary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { send() }),
                maxLines = 3,
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged {
                        // Focused another way (accessibility): the window needs focus too.
                        if (it.isFocused) pressed()
                        onFocus(it.isFocused)
                    },
            )
        }
        Box(
            Modifier
                .padding(4.dp)
                .size(32.dp)
                .clip(CircleShape)
                .background(if (text.isBlank()) colors.surfaceMuted else colors.userBubble)
                .clickable(enabled = text.isNotBlank(), role = Role.Button, onClick = send),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                TapirIcons.ArrowUp,
                contentDescription = stringResource(R.string.cd_send),
                tint = if (text.isBlank()) colors.textMuted else colors.onUserBubble,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
