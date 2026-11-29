package app.tapir.agent.ui.chat

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.tapir.agent.R
import app.tapir.agent.ui.agentscreen.AgentScreenState
import app.tapir.agent.ui.agentscreen.tone
import app.tapir.agent.ui.components.TapirIcons
import app.tapir.agent.ui.components.TapirMascot
import app.tapir.agent.ui.theme.TapirTheme

/**
 * Tapir's home: one conversation. The agent's screen is reached from the pill at the top
 * right, which also says who is driving it; the conversation itself carries only words,
 * a one-line progress note, and buttons when a decision is needed.
 *
 * @param screenState state of the agent's virtual screen, or null when there is none.
 * @param banner optional content under the top bar (the setup card while setup is incomplete).
 * @param selectedTab the section shown; the menu at the top left switches sections ([onTab]).
 * @param unreadNotifications marks the menu button and the Notifications row when above zero.
 * @param tabContent what the other sections show. While a section other than [TapirTab.Chat] is
 *   selected it replaces the conversation, the banner and the input; the top bar stays.
 * @param onNewConversation the top bar's new-conversation button and the menu's first row; null
 *   shows neither.
 */
@Composable
fun ChatScreen(
    items: List<ChatItem>,
    screenState: AgentScreenState?,
    selectedTab: TapirTab,
    onOpenAgentScreen: () -> Unit,
    onSend: (String) -> Unit,
    onChoice: (itemId: String, choiceId: String) -> Unit,
    onTab: (TapirTab) -> Unit,
    modifier: Modifier = Modifier,
    unreadNotifications: Int = 0,
    banner: (@Composable () -> Unit)? = null,
    taskPreview: (@Composable BoxScope.(taskId: String) -> Unit)? = null,
    tabContent: (@Composable BoxScope.(TapirTab) -> Unit)? = null,
    onConfirm: (itemId: String, answer: ConfirmAnswer) -> Unit = { _, _ -> },
    onHandOverDone: (itemId: String) -> Unit = {},
    /** The hand-over card's "Open screen": the full agent screen (the user has to touch it). */
    onOpenFullAgentScreen: () -> Unit = onOpenAgentScreen,
    onNewConversation: (() -> Unit)? = null,
    /** Fixed above the input (not a chat item): a paused task's reason, Continue and End ([PauseBarView]). */
    pauseBar: (@Composable () -> Unit)? = null,
) {
    val colors = TapirTheme.colors
    Column(
        modifier
            .fillMaxSize()
            .background(colors.canvas)
            .safeDrawingPadding(),
    ) {
        TopBar(selectedTab, screenState, onOpenAgentScreen, onTab, unreadNotifications, onNewConversation)
        if (selectedTab != TapirTab.Chat && tabContent != null) {
            Box(Modifier.weight(1f).fillMaxWidth()) { tabContent(selectedTab) }
        } else {
            banner?.invoke()
            Conversation(
                items = items,
                onChoice = onChoice,
                onConfirm = onConfirm,
                onHandOverDone = onHandOverDone,
                onOpenAgentScreen = onOpenAgentScreen.takeIf { screenState != null },
                onOpenFullAgentScreen = onOpenFullAgentScreen.takeIf { screenState != null },
                taskPreview = taskPreview,
                modifier = Modifier.weight(1f),
            )
            pauseBar?.invoke()
            MessageInput(onSend, Modifier.padding(horizontal = 16.dp))
            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
private fun TopBar(
    section: TapirTab,
    screenState: AgentScreenState?,
    onOpenAgentScreen: () -> Unit,
    onSection: (TapirTab) -> Unit,
    unread: Int,
    onNewConversation: (() -> Unit)?,
) {
    val colors = TapirTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .padding(start = 8.dp, end = 14.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SectionMenu(section, unread, onSection, onNewConversation)
        Spacer(Modifier.width(4.dp))
        if (section == TapirTab.Chat) {
            TapirMascot(size = 32.dp)
            Spacer(Modifier.width(8.dp))
            Text(
                stringResource(R.string.app_name),
                style = MaterialTheme.typography.titleMedium,
                color = colors.textPrimary,
            )
            Spacer(Modifier.weight(1f))
            if (onNewConversation != null) {
                IconTap(TapirIcons.NewChat, stringResource(R.string.new_conversation), onClick = onNewConversation)
                Spacer(Modifier.width(4.dp))
            }
            ScreenStatusPill(screenState, onOpenAgentScreen)
        } else {
            Text(
                stringResource(section.label),
                style = MaterialTheme.typography.titleMedium,
                color = colors.textPrimary,
                modifier = Modifier.semantics { heading() },
            )
        }
    }
}

/** The way into the agent's screen. Coloured by who is driving; faded when there is no screen. */
@Composable
fun ScreenStatusPill(
    state: AgentScreenState?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TapirTheme.colors
    val tone = state?.tone()
    val strong = tone?.strong ?: colors.textMuted
    val soft = tone?.soft ?: colors.surfaceMuted
    val label = if (state != null) {
        stringResource(R.string.screen_pill, stringResource(state.shortLabel))
    } else {
        stringResource(R.string.screen_pill_none)
    }
    Row(
        modifier
            .clip(CircleShape)
            .background(soft)
            .clickable(enabled = state != null, role = Role.Button, onClick = onClick)
            .alpha(if (state != null) 1f else 0.7f)
            .padding(start = 10.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(TapirIcons.Screen, contentDescription = null, tint = strong, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, color = strong, style = MaterialTheme.typography.labelMedium, maxLines = 1)
    }
}

@Composable
private fun Conversation(
    items: List<ChatItem>,
    onChoice: (String, String) -> Unit,
    onConfirm: (String, ConfirmAnswer) -> Unit,
    onHandOverDone: (String) -> Unit,
    onOpenAgentScreen: (() -> Unit)?,
    onOpenFullAgentScreen: (() -> Unit)?,
    taskPreview: (@Composable BoxScope.(taskId: String) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(items.size) {
        if (items.isNotEmpty()) listState.animateScrollToItem(items.lastIndex)
    }
    if (items.isEmpty()) {
        EmptyConversation(modifier)
        return
    }
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        state = listState,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(items, key = { it.id }) { item ->
            when (item) {
                is ChatItem.User -> UserBubble(item.text)
                is ChatItem.Agent -> AgentText(item.text, item.detail)
                is ChatItem.Progress -> ProgressLine(item.text, item.active)
                is ChatItem.Task -> {
                    val preview: (@Composable BoxScope.() -> Unit)? =
                        if (taskPreview != null) ({ taskPreview(item.id) }) else null
                    TaskCard(task = item, onOpen = onOpenAgentScreen, preview = preview)
                }
                is ChatItem.Thought -> ThoughtLine(item)
                is ChatItem.Confirm -> ConfirmCard(item, onAnswer = { onConfirm(item.id, it) })
                is ChatItem.HandOver -> HandOverCard(item, onDone = { onHandOverDone(item.id) }, onOpen = onOpenFullAgentScreen)
                is ChatItem.Choices -> ChoiceRow(item.choices) { onChoice(item.id, it) }
            }
        }
    }
}

@Composable
private fun EmptyConversation(modifier: Modifier = Modifier) {
    val colors = TapirTheme.colors
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        TapirMascot(size = 96.dp)
        Spacer(Modifier.height(18.dp))
        Text(
            stringResource(R.string.empty_title),
            style = MaterialTheme.typography.titleLarge,
            color = colors.textPrimary,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            stringResource(R.string.empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.textSecondary,
        )
    }
}

@Composable
private fun ProgressLine(text: String, active: Boolean) {
    val colors = TapirTheme.colors
    val tint = if (active) colors.agent else colors.textMuted
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (active) {
            val turn by rememberInfiniteTransition(label = "progress").animateFloat(
                initialValue = 0f,
                targetValue = 360f,
                animationSpec = infiniteRepeatable(tween(1000, easing = LinearEasing)),
                label = "turn",
            )
            Canvas(Modifier.size(14.dp)) {
                val stroke = 2.dp.toPx()
                drawArc(
                    color = tint,
                    startAngle = turn,
                    sweepAngle = 250f,
                    useCenter = false,
                    topLeft = Offset(stroke / 2, stroke / 2),
                    size = Size(size.width - stroke, size.height - stroke),
                    style = Stroke(stroke, cap = StrokeCap.Round),
                )
            }
        } else {
            Icon(TapirIcons.Check, contentDescription = null, tint = tint, modifier = Modifier.size(14.dp))
        }
        Spacer(Modifier.width(8.dp))
        Text(text, color = if (active) colors.textSecondary else colors.textMuted, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun ChoiceRow(choices: List<Choice>, onChoice: (String) -> Unit) {
    ChoiceButtons(choices, onChoice)
}

/** Tapir's one button shape: a pill, either ink-filled (the main action) or outlined. */
@Composable
fun TapirButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    /** The label may take several lines (a long one at large font sizes) instead of being cut. */
    wrap: Boolean = false,
) {
    val colors = TapirTheme.colors
    val content = if (filled) colors.onUserBubble else colors.textPrimary
    // A label on several lines would reach into the round ends of a pill.
    val shape = if (wrap) RoundedCornerShape(24.dp) else CircleShape
    Row(
        modifier
            .alpha(if (enabled) 1f else 0.45f)
            .heightIn(min = 48.dp)
            .clip(shape)
            .then(
                if (filled) Modifier.background(colors.userBubble)
                else Modifier.background(colors.surface).border(1.dp, colors.outline, shape),
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = if (wrap) 10.dp else 0.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
        }
        if (wrap) {
            Text(label, color = content, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
        } else {
            Text(label, color = content, style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }
    }
}

@Composable
private fun MessageInput(onSend: (String) -> Unit, modifier: Modifier = Modifier) {
    val colors = TapirTheme.colors
    var text by rememberSaveable { mutableStateOf("") }
    val send = {
        val trimmed = text.trim()
        if (trimmed.isNotEmpty()) {
            onSend(trimmed)
            text = ""
        }
    }
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(28.dp))
            .background(colors.surface)
            .border(1.dp, colors.outline, RoundedCornerShape(28.dp))
            .heightIn(min = 56.dp)
            .padding(start = 18.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).padding(vertical = 10.dp)) {
            if (text.isEmpty()) {
                Text(
                    stringResource(R.string.input_placeholder),
                    color = colors.textMuted,
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
            BasicTextField(
                value = text,
                onValueChange = { text = it },
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.textPrimary),
                cursorBrush = SolidColor(colors.textPrimary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { send() }),
                maxLines = 5,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (text.isNotBlank()) {
            Box(
                Modifier
                    .padding(4.dp)
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(colors.userBubble)
                    .clickable(role = Role.Button, onClickLabel = stringResource(R.string.cd_send), onClick = send),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    TapirIcons.ArrowUp,
                    contentDescription = stringResource(R.string.cd_send),
                    tint = colors.onUserBubble,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
internal fun IconTap(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: androidx.compose.ui.graphics.Color = TapirTheme.colors.textSecondary,
) {
    Box(
        modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = description, tint = tint, modifier = Modifier.size(22.dp))
    }
}
