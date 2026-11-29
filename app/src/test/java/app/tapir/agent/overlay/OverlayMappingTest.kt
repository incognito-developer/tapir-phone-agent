package app.tapir.agent.overlay

import app.tapir.agent.BlockLine
import app.tapir.agent.R
import app.tapir.agent.chatLine
import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.BlockReason
import app.tapir.agent.pointsAtSmallWindowsOption
import app.tapir.agent.statusLine
import app.tapir.agent.core.BackendStatus
import app.tapir.agent.core.CoreState
import app.tapir.agent.core.Driver
import app.tapir.agent.core.PauseCause
import app.tapir.agent.direct.OverlayMode
import app.tapir.agent.chat.ChatSession
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.WaitReason
import app.tapir.agent.ui.agentscreen.AgentScreenState
import app.tapir.agent.ui.agentscreen.BorderSignal
import app.tapir.agent.ui.chat.Choice
import app.tapir.agent.ui.chat.ConfirmAnswer
import app.tapir.agent.ui.chat.ChatItem
import app.tapir.agent.ui.chat.TaskStep
import app.tapir.agent.ui.floating.FloatingChatSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OverlayMappingTest {
    private fun direct(action: String? = null, pause: PauseCause? = null, blocked: BlockReason? = null) = CoreState.ScreenActive(
        AgentMode.DIRECT_CONTROL, 41, null, if (pause != null) Driver.USER else Driver.AGENT, action, pause, blocked,
    )

    @Test
    fun everyDirectPauseCountsAsPausedOnlyInDirectControl() {
        for (cause in PauseCause.entries) assertTrue(directPaused(direct(pause = cause)), cause.name)
        assertFalse(directPaused(direct()))
        assertFalse(directPaused(direct(action = "Opening Maps")))
        assertFalse(directPaused(CoreState.ScreenActive(AgentMode.VIRTUAL_SCREEN, 6, null, Driver.USER, null, PauseCause.REQUESTED)))
        assertFalse(directPaused(CoreState.NoScreen(AgentMode.DIRECT_CONTROL, BackendStatus.Ready)))
    }

    @Test
    fun theFloatingChatLeavesOutTheStopAndGiveBackItems() {
        val items = listOf(
            ChatItem.Agent("a1", "Hi"),
            ChatItem.Choices(app.tapir.agent.chat.ChatSession.HAND_BACK_ITEM, emptyList()),
            ChatItem.Choices("c2", emptyList()),
            ChatItem.Choices(app.tapir.agent.chat.ChatSession.STOP_ITEM, emptyList()),
        )
        assertEquals(listOf("a1", "c2"), floatingItems(items).map { it.id })
    }

    @Test
    fun sizesMapBothWays() {
        assertEquals(FloatingChatSize.Capsule, OverlayMode.CAPSULE.toChatSize())
        assertEquals(FloatingChatSize.Panel, OverlayMode.CHAT.toChatSize())
        assertNull(OverlayMode.HIDDEN.toChatSize())
        for (size in FloatingChatSize.entries) assertEquals(size, size.toOverlayMode().toChatSize())
    }

    @Test
    fun theSignalIsRunningForAWholeTaskAndNoneWithoutOne() {
        val running = listOf<ChatItem>(ChatItem.Task("t1", "Open Maps", emptyList(), running = true))
        val finished = listOf<ChatItem>(ChatItem.Task("t1", "Open Maps", emptyList(), running = false))
        assertEquals(BorderSignal.RUNNING, directSignal(direct(action = "Opening Maps"), emptyList()))
        // Waiting for the model's answer: no action on the screen, but the task is in progress.
        assertEquals(BorderSignal.RUNNING, directSignal(direct(), running))
        assertEquals(BorderSignal.RUNNING, directSignal(direct(), emptyList(), PilotState.Working(3, null)))
        assertEquals(BorderSignal.NONE, directSignal(direct(), finished, PilotState.Finished("done", true)))
        assertEquals(BorderSignal.NONE, directSignal(direct(), emptyList(), PilotState.Idle))
        assertEquals(BorderSignal.NONE, directSignal(CoreState.NoScreen(AgentMode.DIRECT_CONTROL, BackendStatus.Ready), running))
        // A virtual screen is not shown by the overlay.
        assertEquals(BorderSignal.NONE, directSignal(CoreState.ScreenActive(AgentMode.VIRTUAL_SCREEN, 6, null, Driver.AGENT, "x"), running))
    }

    @Test
    fun everyWaitForTheUserIsAmber() {
        val running = ChatItem.Task("t1", "Pay", emptyList(), running = true)
        for (cause in PauseCause.entries) assertEquals(BorderSignal.NEEDS_USER, directSignal(direct(pause = cause), listOf(running)), cause.name)
        val waits = listOf(
            ChatItem.Confirm("k1", "Pay 5000"),
            ChatItem.Choices("q1", listOf(Choice("ask:0", "Yes"))),
            ChatItem.HandOver("h1", "Your turn", "Log in", waiting = true),
            // A pause of the task (budget, an error with a continue choice).
            ChatItem.Choices("c1", listOf(Choice(ChatSession.SYS_CONTINUE, "Continue"), Choice(ChatSession.SYS_STOP, "Stop"))),
        )
        for (w in waits) assertEquals(BorderSignal.NEEDS_USER, directSignal(direct(), listOf(running, w)), w.id)
        // A question without suggested answers leaves nothing to answer in the panel: the pilot says it waits.
        assertEquals(BorderSignal.NEEDS_USER, directSignal(direct(), listOf(running), PilotState.WaitingForUser(WaitReason.QUESTION)))
        assertEquals(BorderSignal.NEEDS_USER, directSignal(direct(), emptyList(), PilotState.Paused(app.tapir.agent.pilot.PauseReason.StepLimit)))
        // The plain stop button and an answered confirmation do not wait for anything.
        assertEquals(BorderSignal.RUNNING, directSignal(direct(), listOf(running, ChatItem.Choices(ChatSession.STOP_ITEM, listOf(Choice(ChatSession.SYS_STOP, "Stop"))))))
        assertEquals(BorderSignal.RUNNING, directSignal(direct(), listOf(running, ChatItem.Confirm("k1", "Pay", answer = ConfirmAnswer.Approved))))
    }

    @Test
    fun aBlockIsRedUnlessThePauseHasItsOwnCause() {
        val wallet = BlockReason.ForbiddenApp("com.samsung.android.spay", "Samsung Wallet")
        assertEquals(BorderSignal.BLOCKED, directSignal(direct(blocked = wallet), emptyList(), PilotState.Working(1, null)))
        assertEquals(BorderSignal.BLOCKED, directSignal(direct(action = "Looking", blocked = wallet), emptyList()))
        // The hand-over the block led to (a requested pause) stays red, as its status line says the block.
        assertEquals(
            BorderSignal.BLOCKED,
            directSignal(direct(pause = PauseCause.REQUESTED, blocked = wallet), listOf(ChatItem.HandOver("h1", "Your turn", "x", waiting = true))),
        )
        assertEquals(BorderSignal.NEEDS_USER, directSignal(direct(pause = PauseCause.YOUR_TOUCH, blocked = wallet), emptyList()))
        assertEquals(BorderSignal.NEEDS_USER, directSignal(direct(pause = PauseCause.LOCKED, blocked = wallet), emptyList()))
    }

    @Test
    fun theFloatingChatTakesTheSignalsColours() {
        assertEquals(AgentScreenState.AgentActing, BorderSignal.RUNNING.chatScreenState())
        assertEquals(AgentScreenState.UserControl, BorderSignal.NEEDS_USER.chatScreenState())
        assertEquals(AgentScreenState.Idle, BorderSignal.NONE.chatScreenState())
    }

    @Test
    fun statusLinePrefersTheCurrentAction() {
        val items = listOf<ChatItem>(ChatItem.Task("t1", "Open Maps", listOf(TaskStep("Maps is open", true)), running = false))
        assertEquals(FloatingStatus.Action("Opening Maps"), floatingStatus(direct(action = "Opening Maps"), items))
        assertEquals(FloatingStatus.Paused(PauseCause.LOCKED), floatingStatus(direct(pause = PauseCause.LOCKED), items))
        assertEquals(FloatingStatus.Step("Maps is open"), floatingStatus(direct(), items))
        assertEquals(FloatingStatus.Idle, floatingStatus(direct(), emptyList()))
    }

    @Test
    fun whileTheAgentWaitsForAnAnswerTheCapsuleNeverShowsTheLastStep() {
        val items = listOf<ChatItem>(
            ChatItem.Task("t1", "Open Maps", listOf(TaskStep("Maps is open", true)), running = true),
            ChatItem.Agent("a2", "Which address?"),
        )
        // A question without suggested answers leaves nothing to tap: the pilot's state says it waits.
        val asking = PilotState.WaitingForUser(WaitReason.QUESTION)
        assertEquals(FloatingStatus.Waiting, floatingStatus(direct(), items, asking))
        assertEquals(Await.ANSWER, awaiting(items, asking))
        assertTrue(waitingForUser(items, asking))
        for (r in listOf(WaitReason.CONFIRMATION, WaitReason.APP_ACCESS)) {
            assertEquals(Await.ANSWER, awaiting(items, PilotState.WaitingForUser(r)), r.name)
        }
        // A hand-over waits for the user too, but for nothing to answer.
        assertEquals(Await.HAND_OVER, awaiting(items, PilotState.WaitingForUser(WaitReason.HAND_OVER)))
        assertTrue(waitingForUser(items, PilotState.WaitingForUser(WaitReason.HAND_OVER)))
        // The user holding the screen keeps its own handling: the pause says it, not "waiting".
        assertEquals(Await.NONE, awaiting(items, PilotState.WaitingForUser(WaitReason.USER_IN_CONTROL)))
        assertEquals(FloatingStatus.Paused(PauseCause.YOUR_TOUCH), floatingStatus(direct(pause = PauseCause.YOUR_TOUCH), items, asking))
        // A paused task: paused, not its last step.
        val pause = ChatItem.Choices("c3", listOf(Choice(ChatSession.SYS_CONTINUE, "Continue"), Choice(ChatSession.SYS_STOP, "Stop")))
        val paused = PilotState.Paused(app.tapir.agent.pilot.PauseReason.StepLimit)
        assertEquals(Await.GO_AHEAD, awaiting(items + pause, paused))
        assertEquals(FloatingStatus.TaskPaused, floatingStatus(direct(), items + pause, paused))
        assertEquals(FloatingStatus.TaskPaused, floatingStatus(direct(), items, paused))
        // Working again: the step.
        assertEquals(FloatingStatus.Step("Maps is open"), floatingStatus(direct(), items, PilotState.Working(4, null)))
    }

    @Test
    fun aHandOverWaitsForTheUserButAsksNothing() {
        val handOver = ChatItem.HandOver("h1", "Your turn", "Sign in", waiting = true, reason = "A sign-in step.")
        val items = listOf<ChatItem>(ChatItem.Task("t1", "Open Maps", listOf(TaskStep("Maps is open", true)), running = true), handOver)
        val pilot = PilotState.WaitingForUser(WaitReason.HAND_OVER)
        // The card alone says so too (the pilot's state may lag behind).
        assertEquals(Await.HAND_OVER, awaiting(items))
        assertEquals(Await.HAND_OVER, awaiting(items, pilot))
        assertEquals(Await.NONE, awaiting(items.dropLast(1) + handOver.copy(waiting = false)))
        // A held action that waits is something to answer.
        assertEquals(Await.ANSWER, awaiting(items + ChatItem.Confirm("k1", "Pay")))
        // The border waits for the user.
        assertEquals(BorderSignal.NEEDS_USER, directSignal(direct(pause = PauseCause.REQUESTED), items, pilot))
        // Its own pause (the screen given to the user) reads as the hand-over: never "answer", never the last step.
        assertEquals(FloatingStatus.HandOver, floatingStatus(direct(pause = PauseCause.REQUESTED), items, pilot))
        assertEquals(FloatingStatus.HandOver, floatingStatus(direct(), items, pilot))
        assertEquals(FloatingStatus.HandOver, floatingStatus(direct(), items))
        // A pause of another cause still says that cause; a block still says the block.
        assertEquals(FloatingStatus.Paused(PauseCause.LOCKED), floatingStatus(direct(pause = PauseCause.LOCKED), items, pilot))
        val protectedScreen = BlockReason.ProtectedScreen
        assertEquals(FloatingStatus.Blocked(protectedScreen), floatingStatus(direct(pause = PauseCause.REQUESTED, blocked = protectedScreen), items, pilot))
    }

    @Test
    fun theWaitingLineSaysWhatToDoForEachKindOfWait() {
        assertEquals(WaitingLine.OPEN_CHAT, waitingLine(Await.ANSWER, statusShown = false))
        assertEquals(WaitingLine.OPEN_CHAT, waitingLine(Await.ANSWER, statusShown = true))
        assertEquals(WaitingLine.HAND_OVER, waitingLine(Await.HAND_OVER, statusShown = false))
        assertEquals(WaitingLine.HAND_OVER, waitingLine(Await.HAND_OVER, statusShown = true))
        // A paused task's go-ahead is the capsule's continue control, which the status line says.
        assertEquals(WaitingLine.OPEN_CHAT, waitingLine(Await.GO_AHEAD, statusShown = false))
        assertNull(waitingLine(Await.GO_AHEAD, statusShown = true))
        assertNull(waitingLine(Await.NONE, statusShown = false))
        assertNull(waitingLine(Await.NONE, statusShown = true))
    }

    @Test
    fun theLogSaysTheStoppedCapsulesStatusExceptForAHandOver() {
        assertTrue(logShowsStatus(app.tapir.agent.chat.ResumeOffer.ContinueTask("c1")))
        assertTrue(logShowsStatus(app.tapir.agent.chat.ResumeOffer.HandBack))
        // Its reason and waiting lines say it all.
        assertFalse(logShowsStatus(app.tapir.agent.chat.ResumeOffer.HandOverDone("h1")))
        // The capsule shows its status itself.
        assertFalse(logShowsStatus(null))
    }

    @Test
    fun aBlockedScreenIsItsOwnStatus_alsoDuringTheHandOverItLedTo() {
        val wallet = BlockReason.ForbiddenApp("com.samsung.android.spay", "Samsung Wallet")
        assertEquals(FloatingStatus.Blocked(wallet), floatingStatus(direct(blocked = wallet), emptyList()))
        // The model's hand-over is a requested pause: the block still says why, not "paused".
        assertEquals(FloatingStatus.Blocked(wallet), floatingStatus(direct(pause = PauseCause.REQUESTED, blocked = wallet), emptyList()))
        // The user's own touch, the lock screen: that pause is what they need to see.
        assertEquals(FloatingStatus.Paused(PauseCause.YOUR_TOUCH), floatingStatus(direct(pause = PauseCause.YOUR_TOUCH, blocked = wallet), emptyList()))
        assertEquals(FloatingStatus.Paused(PauseCause.LOCKED), floatingStatus(direct(pause = PauseCause.LOCKED, blocked = wallet), emptyList()))
        // What the agent is doing right now still comes first.
        assertEquals(FloatingStatus.Action("Looking"), floatingStatus(direct(action = "Looking", blocked = wallet), emptyList()))
    }

    @Test
    fun blockTextsNameTheAppAndPointAtTheOptionOnlyForASmallWindow() {
        assertEquals(BlockLine(R.string.blocked_forbidden_app, "Samsung Wallet"), statusLine(BlockReason.ForbiddenApp("com.samsung.android.spay", "Samsung Wallet")))
        assertEquals(BlockLine(R.string.blocked_forbidden_app, "com.x"), statusLine(BlockReason.ForbiddenApp("com.x", null)))
        assertEquals(BlockLine(R.string.blocked_forbidden_any), statusLine(BlockReason.ForbiddenApp(null, null)))
        assertEquals(BlockLine(R.string.blocked_unknown_window), statusLine(BlockReason.UnknownWindow))
        assertEquals(BlockLine(R.string.blocked_protected), statusLine(BlockReason.ProtectedScreen))
        assertEquals(BlockLine(R.string.chat_blocked_forbidden_app, "Samsung Wallet"), chatLine(BlockReason.ForbiddenApp("p", "Samsung Wallet", smallWindow = true)))
        assertEquals(BlockLine(R.string.chat_blocked_unknown_window), chatLine(BlockReason.UnknownWindow))
        assertEquals(BlockLine(R.string.chat_blocked_protected), chatLine(BlockReason.ProtectedScreen))
        assertTrue(BlockReason.ForbiddenApp("p", "L", smallWindow = true).pointsAtSmallWindowsOption)
        assertFalse(BlockReason.ForbiddenApp("p", "L").pointsAtSmallWindowsOption)
        assertFalse(BlockReason.UnknownWindow.pointsAtSmallWindowsOption)
    }
}
