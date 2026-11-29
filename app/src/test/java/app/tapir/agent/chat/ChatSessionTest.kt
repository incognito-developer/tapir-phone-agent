package app.tapir.agent.chat

import app.tapir.agent.brain.OpenProblem
import app.tapir.agent.core.ActionProblem
import app.tapir.agent.brain.toReason
import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.BlockReason
import app.tapir.agent.pilot.ScreenBlock
import app.tapir.agent.core.CoreEvent
import app.tapir.agent.core.ScreenCloseCause
import app.tapir.agent.notices.NoticeKind
import app.tapir.agent.notices.NoticeSink
import app.tapir.agent.pilot.AppAccess
import app.tapir.agent.pilot.AppRef
import app.tapir.agent.pilot.BrainFailure
import app.tapir.agent.pilot.ConfirmCause
import app.tapir.agent.pilot.ConfirmReply
import app.tapir.agent.pilot.ConfirmRequest
import app.tapir.agent.pilot.HandBack
import app.tapir.agent.pilot.HandOverRequest
import app.tapir.agent.pilot.PauseReason
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.TokenUsage
import app.tapir.agent.pilot.WaitReason
import app.tapir.agent.ui.chat.ChatItem
import app.tapir.agent.ui.chat.ConfirmAnswer
import app.tapir.agent.ui.chat.TaskStep
import app.tapir.agent.ui.settings.LoginMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The conversation as `:pilot`'s TaskUi, and what the user's taps send back. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatSessionTest {
    private val events = MutableSharedFlow<CoreEvent>(extraBufferCapacity = 8)
    private val engaged = MutableStateFlow(false)

    internal class Host(override val events: MutableSharedFlow<CoreEvent>, override val userInControl: MutableStateFlow<Boolean>) : ChatHost {
        var requests = 0
        var starts = 0
        var costResets = 0
        var takeOvers = 0
        var handBacks = 0
        val selected = mutableListOf<AgentMode>()
        var problem: OpenProblem? = null
        var cost: Double? = null
        override var mode = AgentMode.VIRTUAL_SCREEN
        override var loginMethod = LoginMethod.LoginApp
        override suspend fun onUserRequest() {
            requests++
            calls += "request"
        }
        override fun userSelectedMode(mode: AgentMode) {
            selected += mode
        }
        override fun takeOver() {
            takeOvers++
            userInControl.value = true
        }
        override fun handBack() {
            handBacks++
            calls += "handBack"
            userInControl.value = false
        }
        override fun openProblem() = problem
        override fun taskStarting() {
            starts++
        }
        override fun resetCost() {
            costResets++
        }
        override fun estimatedCostUsd() = cost
        var accepted = true
        override fun noticeAccepted() = accepted
        var termsAgreed = true
        override fun termsAccepted() = termsAgreed
        var stopped = 0
        override fun taskStopped() {
            stopped++
        }
        /** The order of the continue calls ([returnFromTapir], [handBack], [onUserRequest]). */
        val calls = mutableListOf<String>()
        override fun returnFromTapir() {
            calls += "return"
        }
    }

    private class Controls : PilotControls {
        override val state = MutableStateFlow<PilotState>(PilotState.Idle)
        val sent = mutableListOf<String>()
        var continues = 0
        var stops = 0
        /** Set by a test to see what had happened by the time the text reached the pilot. */
        var onSend: () -> Unit = {}
        override fun send(text: String) {
            sent += text
            onSend()
        }
        override fun continueTask() {
            continues++
        }
        override fun stop() {
            stops++
        }
    }

    internal object Texts : ChatTexts {
        override fun screenClosed(mode: AgentMode, cause: ScreenCloseCause) = "closed $cause"
        override fun resumeRefused(problem: ActionProblem) = "refused $problem"
        override fun suggestion(mode: AgentMode) = "suggest $mode"
        override fun suggestionAccept(mode: AgentMode) = "use $mode"
        override fun suggestionDecline() = "not now"
        override fun modeSwitched(mode: AgentMode) = "switched $mode"
        override fun agentError() = "error"
        override fun paused(reason: PauseReason, mode: AgentMode, openProblem: OpenProblem?) = "paused $reason"
        override fun serviceDetail(detail: String) = "details: $detail"
        override fun continueLabel() = "Continue"
        override fun stopLabel() = "Stop"
        override fun handBackLabel() = "Give back"
        override fun appAccessQuestion(app: AppRef) = "May I use ${app.label}?"
        override fun accessLabel(access: AppAccess) = access.name
        override fun accessButtonsOnly() = "buttons only"
        override fun confirmReason(request: ConfirmRequest) = "because"
        override fun closeOnPhoneQuestion(app: String) = "Close $app there?"
        override fun closeOnPhoneDetail(visibleNow: Boolean?) = if (visibleNow == true) "in front; like Recents" else "like Recents"
        override fun closeOnPhoneApprove() = "Close and open"
        override fun closeOnPhoneDeny() = "Cancel"
        override fun confirmTaskNote(app: String) = "No more asking in $app this task"
        override fun closeOnPhoneFailed(app: String) = "Could not close $app; use Recents"
        override fun handOverTitle(request: HandOverRequest) = "Your turn"
        override fun handOverBody(request: HandOverRequest, login: LoginMethod, mode: AgentMode) = "body $login $mode"
        override fun handOverReason(request: HandOverRequest) = (request as? HandOverRequest.Requested)?.message?.let { "why: $it" }
        override fun screenBlocked(reason: BlockReason) = "blocked $reason"
        override fun usage(tokens: Long, estimatedUsd: Double?) = "$tokens tokens" + (estimatedUsd?.let { " ~$$it" } ?: "")
        override fun pauseAlert(reason: PauseReason) =
            if (reason == PauseReason.LeftWaiting) app.tapir.agent.notices.AlertText("stopped waiting", "open Tapir") else null
    }

    private val host = Host(events, engaged)
    private val pilot = Controls()

    private fun runTest(body: suspend TestScope.(ChatSession, CoroutineScope) -> Unit) = kotlinx.coroutines.test.runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val chat = ChatSession(scope, Texts, host)
            chat.attach(pilot)
            runCurrent()
            body(chat, scope)
        } finally {
            scope.cancel()
        }
    }

    private fun ChatSession.choices() = items.value.filterIsInstance<ChatItem.Choices>()

    @Test
    fun restoredItemsComeFirstAndNewIdsDoNotCollide() = runTest { chat, _ ->
        chat.say("Now")
        chat.restore(listOf(ChatItem.User("u7", "Earlier"), ChatItem.Agent("a8", "Sure")))
        assertEquals(listOf("u7", "a8"), chat.items.value.take(2).map { it.id })
        chat.say("Later")
        val ids = chat.items.value.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals("a9", ids.last())
        chat.clear()
        assertTrue(chat.items.value.isEmpty())
    }

    @Test
    fun sendingHandsTheTextToThePilotWithoutWaiting() = runTest { chat, _ ->
        chat.send("  Open Maps ")
        assertEquals(ChatItem.User("u0", "Open Maps"), chat.items.value.single())
        assertTrue(chat.busy.value)
        assertEquals(1, host.starts)
        assertEquals(1, host.costResets)
        runCurrent()
        assertEquals(listOf("Open Maps"), pilot.sent)
        assertEquals(1, host.requests)
        chat.send("   ")
        runCurrent()
        assertEquals(1, pilot.sent.size)
    }

    @Test
    fun beforeTheFirstRunNoticeIsAccepted_noNewTaskStarts_butARunningOneGetsItsReplies() = runTest { chat, _ ->
        host.accepted = false
        chat.send("Open Maps")
        runCurrent()
        assertTrue(chat.items.value.isEmpty())
        assertEquals(0, host.starts)
        assertTrue(pilot.sent.isEmpty())
        // A task already in flight (from before the notice existed) is not cut off.
        pilot.state.value = PilotState.WaitingForUser(WaitReason.QUESTION)
        runCurrent()
        chat.send("the second one")
        runCurrent()
        assertEquals(listOf("the second one"), pilot.sent)
    }

    @Test
    fun beforeTheTermsAreAgreedTo_nothingIsSentOrContinued_notEvenATaskFromBefore() = runTest { chat, _ ->
        host.termsAgreed = false
        chat.send("Open Maps")
        runCurrent()
        assertTrue(chat.items.value.isEmpty())
        assertEquals(0, host.starts)
        // A task restored from before (paused) is not continued or added to either.
        pilot.state.value = PilotState.Paused(PauseReason.Interrupted)
        runCurrent()
        chat.send("go on")
        chat.paused(PauseReason.BrainFailed(BrainFailure.RATE_LIMITED))
        chat.choose(chat.choices().single().id, ChatSession.SYS_CONTINUE)
        runCurrent()
        assertTrue(pilot.sent.isEmpty())
        assertEquals(0, pilot.continues)
        assertEquals(0, host.starts)
        assertEquals(0, host.requests)
    }

    @Test
    fun beforeTheNoticeIsAccepted_anInterruptedTaskIsNotContinued() = runTest { chat, _ ->
        host.accepted = false
        chat.paused(PauseReason.BrainFailed(BrainFailure.RATE_LIMITED))
        val c = chat.choices().single()
        chat.choose(c.id, ChatSession.SYS_CONTINUE)
        runCurrent()
        assertEquals(0, pilot.continues)
        assertEquals(0, host.starts)
    }

    @Test
    fun aRunningTaskHasAStopButtonThatStopsThePilot() = runTest { chat, _ ->
        val card = chat.startTask("Open Maps")
        pilot.state.value = PilotState.Working(1, "Opening Maps")
        runCurrent()
        card.step("Opening Maps")
        chat.say("On it")
        // The stop button stays last.
        assertEquals(ChatSession.STOP_ITEM, chat.items.value.last().id)
        chat.choose(ChatSession.STOP_ITEM, ChatSession.SYS_STOP)
        assertEquals(1, pilot.stops)
        pilot.state.value = PilotState.Finished("Done", true)
        runCurrent()
        card.finish(true)
        assertTrue(chat.choices().isEmpty())
        val task = chat.items.value.filterIsInstance<ChatItem.Task>().single()
        assertFalse(task.running)
        assertEquals(listOf(TaskStep("Opening Maps", done = true)), task.steps)
    }

    @Test
    fun questionsWaitForATap() = runTest { chat, scope ->
        val answer = scope.async { chat.ask("Which one?", listOf("Seoul", "Busan")) }
        runCurrent()
        val q = chat.choices().single()
        assertEquals(listOf("Seoul", "Busan"), q.choices.map { it.label })
        assertNull(q.note, "a typed message answers a question: no safeguard line")
        chat.choose(q.id, q.choices[1].id)
        runCurrent()
        assertEquals("Busan", answer.await())
        assertTrue(chat.choices().isEmpty())
    }

    @Test
    fun aWithdrawnQuestionLosesItsButtons() = runTest { chat, scope ->
        val answer = scope.async { chat.ask("Which one?", listOf("A", "B")) }
        runCurrent()
        assertEquals(1, chat.choices().size)
        answer.cancel()
        runCurrent()
        assertTrue(chat.choices().isEmpty())
    }

    private val confirm = ConfirmRequest("Tap Pay", "", setOf(ConfirmCause.RISKY_WORDING), AppRef("com.example.shop", "Shop"), null, null)

    @Test
    fun approvalsAreAnsweredOnTheirCard() = runTest { chat, scope ->
        val approved = scope.async { chat.confirm(confirm) }
        runCurrent()
        val card = chat.items.value.filterIsInstance<ChatItem.Confirm>().single()
        assertEquals("Tap Pay", card.action)
        assertEquals("because", card.reason)
        assertEquals("Shop", card.appLabel)
        assertFalse(card.offerTask)
        chat.onConfirm(card.id, ConfirmAnswer.Approved)
        runCurrent()
        assertEquals(ConfirmReply.APPROVED, approved.await())
        assertEquals(ConfirmAnswer.Approved, chat.items.value.filterIsInstance<ChatItem.Confirm>().single().answer)
    }

    @Test
    fun approvedForTheTaskIsSaidOnceInTheChat() = runTest { chat, scope ->
        val offered = confirm.copy(taskApproval = true)
        val first = scope.async { chat.confirm(offered) }
        runCurrent()
        val card = chat.items.value.filterIsInstance<ChatItem.Confirm>().single()
        assertTrue(card.offerTask)
        chat.onConfirm(card.id, ConfirmAnswer.ApprovedForTask)
        runCurrent()
        assertEquals(ConfirmReply.APPROVED_FOR_TASK, first.await())
        assertEquals(ConfirmAnswer.ApprovedForTask, chat.items.value.filterIsInstance<ChatItem.Confirm>().single().answer)
        assertEquals(listOf("No more asking in Shop this task"), chat.items.value.filterIsInstance<ChatItem.Agent>().map { it.text })
        // A plain approval afterwards says nothing more.
        val second = scope.async { chat.confirm(offered) }
        runCurrent()
        chat.onConfirm(chat.items.value.filterIsInstance<ChatItem.Confirm>().last().id, ConfirmAnswer.Approved)
        runCurrent()
        assertEquals(ConfirmReply.APPROVED, second.await())
        assertEquals(1, chat.items.value.count { it is ChatItem.Agent })
    }

    @Test
    fun theThirdAnswerWhereItWasNotOfferedIsAPlainApproval() = runTest { chat, scope ->
        val approved = scope.async { chat.confirm(confirm) }
        runCurrent()
        chat.onConfirm(chat.items.value.filterIsInstance<ChatItem.Confirm>().single().id, ConfirmAnswer.ApprovedForTask)
        runCurrent()
        assertEquals(ConfirmReply.APPROVED, approved.await())
        assertEquals(ConfirmAnswer.Approved, chat.items.value.filterIsInstance<ChatItem.Confirm>().single().answer)
        assertTrue(chat.items.value.none { it is ChatItem.Agent })
    }

    @Test
    fun closingAnAppOnThePhonesScreenIsAskedInItsOwnWords() = runTest { chat, scope ->
        val app = AppRef("com.android.chrome", "Chrome")
        val request = ConfirmRequest("", "", setOf(ConfirmCause.CLOSE_ON_PHONE_SCREEN), app, null, null, visibleOnPhone = true)
        val approved = scope.async { chat.confirm(request) }
        runCurrent()
        val card = chat.items.value.filterIsInstance<ChatItem.Confirm>().single()
        assertEquals("Close Chrome there?", card.action)
        assertEquals("in front; like Recents", card.reason)
        assertEquals("Close and open", card.approveLabel)
        assertEquals("Cancel", card.denyLabel)
        assertFalse(card.offerTask)
        chat.onConfirm(card.id, ConfirmAnswer.Denied)
        runCurrent()
        assertEquals(ConfirmReply.NOT_APPROVED, approved.await())
        chat.couldNotCloseOnPhoneScreen(app)
        assertEquals("Could not close Chrome; use Recents", (chat.items.value.last() as ChatItem.Agent).text)
    }

    @Test
    fun aWithdrawnApprovalCardGoes() = runTest { chat, scope ->
        val approved = scope.async { chat.confirm(confirm.copy(reason = "It pays")) }
        runCurrent()
        assertEquals("It pays", chat.items.value.filterIsInstance<ChatItem.Confirm>().single().reason)
        approved.cancel()
        runCurrent()
        assertTrue(chat.items.value.none { it is ChatItem.Confirm })
    }

    @Test
    fun appAccessOnceAlwaysNo() = runTest { chat, scope ->
        val access = scope.async { chat.askAppAccess(AppRef("com.example.chat", "Chat")) }
        runCurrent()
        assertEquals("May I use Chat?", (chat.items.value.first() as ChatItem.Agent).text)
        val q = chat.choices().single()
        assertEquals(listOf("ONCE", "CONVERSATION", "ALWAYS", "NO"), q.choices.map { it.label })
        assertEquals(listOf(true, false, false, false), q.choices.map { it.primary }, "This task is the main button")
        assertEquals("buttons only", q.note, "the safeguard line goes with the buttons")
        chat.choose(q.id, "access:ALWAYS")
        runCurrent()
        assertEquals(AppAccess.ALWAYS, access.await())
        assertTrue(chat.choices().none { it.note != null }, "answered: the line goes with the buttons")
    }

    @Test
    fun aWithdrawnAppAccessQuestionTakesItsSafeguardLineWithIt() = runTest { chat, scope ->
        val access = scope.async { chat.askAppAccess(AppRef("com.example.chat", "Chat")) }
        runCurrent()
        assertEquals("buttons only", chat.choices().single().note)
        access.cancel() // a typed message answered it in the pilot
        runCurrent()
        assertTrue(chat.choices().isEmpty())
    }

    @Test
    fun appAccessForThisChat() = runTest { chat, scope ->
        val access = scope.async { chat.askAppAccess(AppRef("com.example.chat", "Chat")) }
        runCurrent()
        chat.choose(chat.choices().single().id, "access:CONVERSATION")
        runCurrent()
        assertEquals(AppAccess.CONVERSATION, access.await())
    }

    @Test
    fun handOverEndsWithImDone() = runTest { chat, scope ->
        host.loginMethod = LoginMethod.Manual
        val back = scope.async { chat.handOver(HandOverRequest.Requested("Please log in")) }
        runCurrent()
        assertEquals(1, host.takeOvers)
        val card = chat.items.value.filterIsInstance<ChatItem.HandOver>().single()
        assertEquals("body Manual VIRTUAL_SCREEN", card.body)
        // The live log's reason, from the texts.
        assertEquals("why: Please log in", card.reason)
        assertTrue(card.waiting)
        chat.onHandOverDone(card.id)
        runCurrent()
        assertEquals(HandBack.DONE, back.await())
        assertEquals(1, host.handBacks)
        assertFalse(chat.items.value.filterIsInstance<ChatItem.HandOver>().single().waiting)
    }

    @Test
    fun handOverAlsoEndsWhenTheUserGivesTheScreenBack() = runTest { chat, scope ->
        val back = scope.async { chat.handOver(HandOverRequest.Requested("Please log in")) }
        runCurrent()
        engaged.value = false // given back on the agent screen
        runCurrent()
        assertEquals(HandBack.DONE, back.await())
    }

    @Test
    fun aRefusedRequestSaysWhyAndOffersNothingToContinue() = runTest { chat, _ ->
        val reason = PauseReason.SpendingLimit(app.tapir.agent.pilot.SpendLimit.TODAY_MONEY)
        chat.refused(reason)
        assertEquals(listOf<ChatItem>(ChatItem.Agent((chat.items.value.single() as ChatItem.Agent).id, "paused $reason")), chat.items.value)
    }

    @Test
    fun aBrainFailurePauseShowsTheServicesDetailUnderTheSentence() = runTest { chat, _ ->
        val detail = "BadRequest http=400: messages.1.content: text content blocks must be non-empty"
        chat.paused(PauseReason.BrainFailed(BrainFailure.BAD_REQUEST, detail))
        val item = chat.items.value.first() as ChatItem.Agent
        assertEquals("details: $detail", item.detail)
        // Long details are cut; other pauses have none.
        chat.paused(PauseReason.BrainFailed(BrainFailure.NETWORK, "x".repeat(1_000)))
        val long = chat.items.value.filterIsInstance<ChatItem.Agent>().last { it.detail != null }
        assertEquals("details: ".length + MAX_PAUSE_DETAIL, long.detail!!.length)
        chat.paused(PauseReason.TokenBudget)
        assertNull(chat.items.value.filterIsInstance<ChatItem.Agent>().last().detail)
    }

    @Test
    fun aPauseOffersContinueAndStop() = runTest { chat, _ ->
        chat.paused(PauseReason.BrainFailed(BrainFailure.RATE_LIMITED))
        assertEquals("paused BrainFailed(failure=RATE_LIMITED, detail=null)", (chat.items.value.first() as ChatItem.Agent).text)
        val c = chat.choices().single()
        assertEquals(listOf(ChatSession.SYS_CONTINUE, ChatSession.SYS_STOP), c.choices.map { it.id })
        chat.choose(c.id, ChatSession.SYS_CONTINUE)
        runCurrent()
        assertEquals(1, pilot.continues)
        assertEquals(1, host.starts)
        assertEquals(1, host.requests)
    }

    @Test
    fun aScreenThatIsNotSetUpSuggestsTheOtherWay() = runTest { chat, _ ->
        host.problem = OpenProblem.NotSetUp(AgentMode.VIRTUAL_SCREEN, AgentMode.DIRECT_CONTROL)
        chat.paused(PauseReason.ScreenGone)
        val (suggest, resume) = chat.choices()
        chat.choose(suggest.id, ChatSession.SYS_MODE + AgentMode.DIRECT_CONTROL.name)
        assertEquals(listOf(AgentMode.DIRECT_CONTROL), host.selected)
        assertEquals(listOf(ChatSession.SYS_CONTINUE, ChatSession.SYS_STOP), resume.choices.map { it.id })
    }

    @Test
    fun usageIsTheTaskCardsFootnote() = runTest { chat, _ ->
        chat.startTask("Open Maps")
        host.cost = 0.05
        chat.showUsage(TokenUsage(input = 1_000, output = 200))
        assertEquals("1200 tokens ~$0.05", chat.items.value.filterIsInstance<ChatItem.Task>().single().footnote)
    }

    @Test
    fun theUserHoldingTheScreenGetsAGiveBackButton() = runTest { chat, _ ->
        pilot.state.value = PilotState.WaitingForUser(WaitReason.USER_IN_CONTROL)
        runCurrent()
        assertEquals(ChatSession.HAND_BACK_ITEM, chat.items.value.last().id)
        chat.choose(ChatSession.HAND_BACK_ITEM, ChatSession.SYS_HAND_BACK)
        runCurrent()
        assertEquals(1, host.handBacks)
        pilot.state.value = PilotState.Working(2, null)
        runCurrent()
        assertTrue(chat.items.value.none { it.id == ChatSession.HAND_BACK_ITEM })
    }

    @Test
    fun theFloatingContinueGivesThePausedScreenBackAndKeepsTheButtonUntilThePilotMoves() = runTest { chat, _ ->
        pilot.state.value = PilotState.WaitingForUser(WaitReason.USER_IN_CONTROL)
        runCurrent()
        chat.resume(ResumeOffer.HandBack)
        runCurrent()
        assertEquals(1, host.handBacks)
        assertEquals(1, host.requests)
        // A refused resume must not take the give-back button away; the pilot moving on does.
        assertTrue(chat.items.value.any { it.id == ChatSession.HAND_BACK_ITEM })
        pilot.state.value = PilotState.Working(3, null)
        runCurrent()
        assertTrue(chat.items.value.none { it.id == ChatSession.HAND_BACK_ITEM })
    }

    @Test
    fun theFloatingContinueOfAPausedTaskIsItsContinueChoice() = runTest { chat, _ ->
        pilot.state.value = PilotState.Paused(PauseReason.StepLimit)
        chat.paused(PauseReason.StepLimit)
        chat.say("Something after the pause")
        runCurrent()
        val offer = ResumeOffer.of(screenPaused = true, items = chat.items.value)
        val continueItem = chat.choices().single { c -> c.choices.any { it.id == ChatSession.SYS_CONTINUE } }
        assertEquals(ResumeOffer.ContinueTask(continueItem.id), offer)
        chat.resume(offer!!)
        runCurrent()
        assertEquals(1, host.requests)
        assertEquals(1, pilot.continues)
        assertTrue(chat.items.value.none { it.id == continueItem.id })
    }

    @Test
    fun aPausesButtonsAreWithdrawnOnceTheTaskGoesOnOrEnds() = runTest { chat, _ ->
        host.problem = OpenProblem.NotSetUp(AgentMode.VIRTUAL_SCREEN, AgentMode.DIRECT_CONTROL)
        pilot.state.value = PilotState.Paused(PauseReason.ScreenGone)
        chat.paused(PauseReason.ScreenGone)
        runCurrent()
        assertEquals(2, chat.choices().size)
        chat.say("Later text")
        // Stopped from the overlay's stop control: nothing waits any more.
        pilot.state.value = PilotState.Idle
        runCurrent()
        assertTrue(chat.choices().isEmpty())
        assertEquals("Later text", (chat.items.value.last() as ChatItem.Agent).text)
        // Continued: the same.
        pilot.state.value = PilotState.Paused(PauseReason.StepLimit)
        chat.paused(PauseReason.StepLimit)
        runCurrent()
        assertEquals(1, chat.choices().size)
        pilot.state.value = PilotState.Working(4, null)
        runCurrent()
        assertTrue(chat.choices().none { c -> c.choices.any { it.id == ChatSession.SYS_CONTINUE } })
    }

    // ---- a user's message means "go on" (m43) --------------------------------------------------

    @Test
    fun aMessageDuringAHandOverHandsTheScreenBackAndGoesToThePilotFirst() = runTest { chat, scope ->
        pilot.state.value = PilotState.WaitingForUser(WaitReason.HAND_OVER)
        runCurrent()
        val back = scope.async { chat.handOver(HandOverRequest.SecretStep) }
        runCurrent()
        assertEquals(1, host.takeOvers)
        var handedBackBeforeSent: Boolean? = null
        pilot.onSend = { handedBackBeforeSent = back.isCompleted }
        chat.send("다 됐어")
        runCurrent()
        assertEquals(HandBack.DONE, back.await())
        assertEquals(listOf("다 됐어"), pilot.sent)
        assertEquals(false, handedBackBeforeSent, "the message is in the pilot's inbox before the hand-over ends")
        assertEquals(listOf("return", "handBack", "request"), host.calls)
        assertEquals(0, pilot.continues)
        assertEquals(0, host.costResets, "the same task goes on")
        // No stale done control: the card no longer waits, and the floating chat offers nothing for it.
        assertFalse(chat.items.value.filterIsInstance<ChatItem.HandOver>().single().waiting)
        assertNull(ResumeOffer.of(screenPaused = true, items = chat.items.value) as? ResumeOffer.HandOverDone)
        assertEquals("다 됐어", (chat.items.value.last() as ChatItem.User).text)
    }

    @Test
    fun aMessageWhilePausedContinuesTheTaskAsTheButtonDoes() = runTest { chat, _ ->
        pilot.state.value = PilotState.Paused(PauseReason.FailureLimit)
        runCurrent()
        chat.paused(PauseReason.FailureLimit)
        assertTrue(chat.choices().any { c -> c.choices.any { it.id == ChatSession.SYS_CONTINUE } })
        chat.send("the app is open now")
        // The pause's Continue and Stop are withdrawn at once.
        assertTrue(chat.choices().none { c -> c.choices.any { it.id == ChatSession.SYS_CONTINUE } })
        runCurrent()
        assertEquals(listOf("the app is open now"), pilot.sent)
        assertEquals(listOf("return", "request"), host.calls, "Continue's calls, nothing extra")
        assertEquals(1, host.starts)
        assertEquals(0, host.handBacks)
        assertEquals(0, host.costResets, "the same task goes on")
        // The pilot continues it with the message (one way in, not also continueTask).
        assertEquals(0, pilot.continues)
        // A later pause offers its own buttons again.
        pilot.state.value = PilotState.Working(3, null)
        runCurrent()
        pilot.state.value = PilotState.Paused(PauseReason.StepLimit)
        runCurrent()
        chat.paused(PauseReason.StepLimit)
        assertEquals(1, chat.choices().count { c -> c.choices.any { it.id == ChatSession.SYS_CONTINUE } })
    }

    @Test
    fun aMessageWhilePausedHasContinuesGates() = runTest { chat, _ ->
        pilot.state.value = PilotState.Paused(PauseReason.FailureLimit)
        runCurrent()
        host.termsAgreed = false
        chat.send("go on")
        runCurrent()
        host.termsAgreed = true
        assertTrue(pilot.sent.isEmpty())
        assertTrue(host.calls.isEmpty())
        // The notice: a paused task is in flight, as for Continue (which it lets through too).
        host.accepted = false
        chat.send("go on")
        runCurrent()
        assertEquals(listOf("go on"), pilot.sent)
        assertEquals(listOf("return", "request"), host.calls)
    }

    @Test
    fun aMessageWhileWorkingOrAskingIsUnchanged() = runTest { chat, scope ->
        pilot.state.value = PilotState.Working(2, null)
        runCurrent()
        chat.send("also the hours")
        runCurrent()
        pilot.state.value = PilotState.WaitingForUser(WaitReason.QUESTION)
        runCurrent()
        val answer = scope.async { chat.ask("Which one?", listOf("A", "B")) }
        runCurrent()
        chat.send("the second")
        runCurrent()
        assertEquals(listOf("also the hours", "the second"), pilot.sent)
        assertEquals(listOf("request", "request"), host.calls, "no hand-back, no return from Tapir")
        assertFalse(answer.isCompleted, "the pilot answers a question with a typed message, not the chat")
        answer.cancel()
    }

    @Test
    fun aMessageDuringAPendingApprovalIsNoApproval() = runTest { chat, scope ->
        pilot.state.value = PilotState.WaitingForUser(WaitReason.CONFIRMATION)
        runCurrent()
        val approved = scope.async { chat.confirm(confirm) }
        runCurrent()
        chat.send("yes go ahead")
        runCurrent()
        assertFalse(approved.isCompleted, "only the card's own buttons approve")
        assertEquals(listOf("yes go ahead"), pilot.sent)
        assertEquals(listOf("request"), host.calls)
        approved.cancel()
    }

    @Test
    fun theFloatingContinueFinishesAWaitingHandOver() = runTest { chat, scope ->
        val back = scope.async { chat.handOver(HandOverRequest.Requested("Log in", blockedBy = null)) }
        runCurrent()
        val offer = ResumeOffer.of(screenPaused = true, items = chat.items.value)
        assertTrue(offer is ResumeOffer.HandOverDone)
        chat.resume(offer)
        runCurrent()
        assertEquals(HandBack.DONE, back.await())
    }

    @Test
    fun stopOnTheScreenStopsTheTask() = runTest { chat, _ ->
        events.emit(CoreEvent.ScreenClosed(AgentMode.VIRTUAL_SCREEN, ScreenCloseCause.STOPPED))
        runCurrent()
        assertEquals(1, pilot.stops)
        assertEquals("closed STOPPED", (chat.items.value.single() as ChatItem.Agent).text)
        events.emit(CoreEvent.ScreenClosed(AgentMode.VIRTUAL_SCREEN, ScreenCloseCause.DISPLAY_LOST))
        runCurrent()
        assertEquals(1, pilot.stops)
    }

    @Test
    fun thoughtsAreFolded() = runTest { chat, _ ->
        chat.thought("The search box is at the top.")
        chat.thought("  ")
        assertEquals(listOf(ChatItem.Thought("th0", "The search box is at the top.")), chat.items.value)
        assertNull(chat.items.value.firstOrNull { it is ChatItem.Agent })
    }

    @Test
    fun aBlockedScreenIsSaidInTheChatWithTheAppsName() = runTest { chat, _ ->
        chat.screenBlocked(ScreenBlock.ForbiddenApp(AppRef("com.samsung.android.spay", "Samsung Wallet"), smallWindow = true))
        chat.screenBlocked(ScreenBlock.Unidentified)
        assertEquals(
            listOf(
                "blocked ${BlockReason.ForbiddenApp("com.samsung.android.spay", "Samsung Wallet", smallWindow = true)}",
                "blocked ${BlockReason.UnknownWindow}",
            ),
            chat.items.value.filterIsInstance<ChatItem.Agent>().map { it.text },
        )
        // A package without a known name is not passed off as a name.
        assertEquals(BlockReason.ForbiddenApp("com.x", null), ScreenBlock.ForbiddenApp(AppRef("com.x", "com.x")).toReason())
    }

    @Test
    fun whatWaitsForTheUserAndPausesAreReported() = kotlinx.coroutines.test.runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val reported = mutableListOf<Pair<NoticeKind, String>>()
        try {
            val chat = ChatSession(scope, Texts, host, notices = NoticeSink { kind, text -> reported += kind to text })
            chat.attach(pilot)
            runCurrent()
            val q = scope.async { chat.ask("Which one?", listOf("A", "B")) }
            val k = scope.async { chat.confirm(ConfirmRequest("Pay 5 euros", "", setOf(ConfirmCause.MODEL_FLAGGED), null, null, null)) }
            val p = scope.async { chat.askAppAccess(AppRef("com.example.bank", "Bank")) }
            val h = scope.async { chat.handOver(HandOverRequest.Requested("  Log in, please ")) }
            runCurrent()
            chat.paused(PauseReason.TokenBudget)
            chat.paused(PauseReason.Interrupted) // a restored task: no new event
            assertEquals(
                listOf(
                    NoticeKind.QUESTION to "Which one?",
                    NoticeKind.CONFIRM to "Pay 5 euros",
                    NoticeKind.APP_ACCESS to "May I use Bank?",
                    NoticeKind.HAND_OVER to "Log in, please",
                    NoticeKind.PAUSED to "paused TokenBudget",
                ),
                reported,
            )
            listOf(q, k, p, h).forEach { it.cancel() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stopInTheChatStopsTheTaskAndClosesTheScreenWithIt() = runTest { chat, _ ->
        chat.startTask("Open Maps")
        pilot.state.value = PilotState.Working(1, null)
        runCurrent()
        assertTrue(chat.items.value.any { it.id == ChatSession.STOP_ITEM })
        chat.choose(ChatSession.STOP_ITEM, ChatSession.SYS_STOP)
        assertEquals(1, pilot.stops)
        assertEquals(1, host.stopped)
        // A pause's own Stop.
        pilot.state.value = PilotState.Paused(PauseReason.TokenBudget)
        runCurrent()
        chat.paused(PauseReason.TokenBudget)
        val c = chat.choices().last()
        chat.choose(c.id, ChatSession.SYS_STOP)
        assertEquals(2, pilot.stops)
        assertEquals(2, host.stopped)
        // The pause bar's End task.
        chat.stopTask(ChatSession.StopFrom.PAUSE_BAR)
        assertEquals(3, pilot.stops)
        assertEquals(3, host.stopped)
    }

    @Test
    fun aScreenClosedWithTheWindowsStopsNothingAndSaysNothingItself() = kotlinx.coroutines.test.runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val texts = object : ChatTexts by Texts {
                override fun screenClosed(mode: AgentMode, cause: ScreenCloseCause) =
                    if (cause == ScreenCloseCause.WINDOWS_CLOSED) null else Texts.screenClosed(mode, cause)
            }
            val chat = ChatSession(scope, texts, host)
            chat.attach(pilot)
            runCurrent()
            pilot.state.value = PilotState.Paused(PauseReason.LeftWaiting)
            runCurrent()
            events.emit(CoreEvent.ScreenClosed(AgentMode.VIRTUAL_SCREEN, ScreenCloseCause.WINDOWS_CLOSED))
            runCurrent()
            assertEquals(0, pilot.stops)
            assertTrue(chat.items.value.none { it is ChatItem.Agent })
            // Stop does stop.
            events.emit(CoreEvent.ScreenClosed(AgentMode.VIRTUAL_SCREEN, ScreenCloseCause.STOPPED))
            runCurrent()
            assertEquals(1, pilot.stops)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aTaskLeftWaitingIsReportedWithTheAlertsOwnWords() = kotlinx.coroutines.test.runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val reported = mutableListOf<Triple<NoticeKind, String, app.tapir.agent.notices.AlertText?>>()
        try {
            val sink = object : NoticeSink {
                override fun notice(kind: NoticeKind, text: String) = notice(kind, text, null)
                override fun notice(kind: NoticeKind, text: String, alert: app.tapir.agent.notices.AlertText?) {
                    reported += Triple(kind, text, alert)
                }
            }
            val chat = ChatSession(scope, Texts, host, notices = sink)
            chat.attach(pilot)
            runCurrent()
            chat.paused(PauseReason.LeftWaiting)
            chat.paused(PauseReason.TokenBudget)
            assertEquals(
                listOf(
                    // The inbox keeps what the chat said; the system notification has its own words.
                    Triple(NoticeKind.PAUSED, "paused LeftWaiting", app.tapir.agent.notices.AlertText("stopped waiting", "open Tapir")),
                    Triple(NoticeKind.PAUSED, "paused TokenBudget", null),
                ),
                reported,
            )
            // Continue and Stop, as after any pause.
            assertEquals(listOf(ChatSession.SYS_CONTINUE, ChatSession.SYS_STOP), chat.choices().last().choices.map { it.id })
        } finally {
            scope.cancel()
        }
    }
}
