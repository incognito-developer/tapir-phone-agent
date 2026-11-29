package app.tapir.agent.chat

import androidx.compose.ui.graphics.ImageBitmap
import app.tapir.agent.brain.OpenProblem
import app.tapir.agent.core.ActionProblem
import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.CoreEvent
import app.tapir.agent.core.CoreLog
import app.tapir.agent.core.ScreenCloseCause
import app.tapir.agent.notices.AlertText
import app.tapir.agent.notices.NoticeKind
import app.tapir.agent.notices.NoticeSink
import app.tapir.agent.pilot.AppAccess
import app.tapir.agent.pilot.AppRef
import app.tapir.agent.pilot.ConfirmCause
import app.tapir.agent.pilot.ConfirmReply
import app.tapir.agent.pilot.ConfirmRequest
import app.tapir.agent.pilot.HandBack
import app.tapir.agent.pilot.HandOverRequest
import app.tapir.agent.pilot.ScreenBlock
import app.tapir.agent.brain.toReason
import app.tapir.agent.core.BlockReason
import app.tapir.agent.pilot.BrainFailure
import app.tapir.agent.pilot.PauseReason
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.Region
import app.tapir.agent.pilot.Screenshot
import app.tapir.agent.pilot.TaskCard
import app.tapir.agent.pilot.TaskUi
import app.tapir.agent.pilot.TokenUsage
import app.tapir.agent.pilot.WaitReason
import app.tapir.agent.settings.DataNoticeSetting
import app.tapir.agent.ui.chat.ChatItem
import app.tapir.agent.ui.chat.Choice
import app.tapir.agent.ui.chat.ConfirmAnswer
import app.tapir.agent.ui.chat.TaskStep
import app.tapir.agent.ui.settings.LoginMethod
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Everything the conversation says by itself (not the model), so tests need no resources. */
internal interface ChatTexts {
    /** A note for the screen / session that ended, or null for none. */
    fun screenClosed(mode: AgentMode, cause: ScreenCloseCause): String?
    fun resumeRefused(problem: ActionProblem): String
    fun suggestion(mode: AgentMode): String
    fun suggestionAccept(mode: AgentMode): String
    fun suggestionDecline(): String
    fun modeSwitched(mode: AgentMode): String
    fun agentError(): String

    /** Why the task paused and what the user can do; [openProblem] says why the screen did not open, if it did not. */
    fun paused(reason: PauseReason, mode: AgentMode, openProblem: OpenProblem?): String

    /** The system notification's own words for a pause, where they differ from the chat's; null: the chat's. */
    fun pauseAlert(reason: PauseReason): AlertText? = null

    /** The extra line under a pause notice: what the service (or Brain) said, verbatim. */
    fun serviceDetail(detail: String): String
    fun continueLabel(): String
    fun stopLabel(): String

    /** The user holds the agent screen and the task waits: give it back. */
    fun handBackLabel(): String
    fun appAccessQuestion(app: AppRef): String
    fun accessLabel(access: AppAccess): String

    /** Under the app-access buttons: only they allow an app; an answer in the chat does not. */
    fun accessButtonsOnly(): String

    /** Why an action was held for approval, from its causes (when the model gave no reason). */
    fun confirmReason(request: ConfirmRequest): String?

    /** [app] is open on the phone's screen: close it there and open it on the agent screen? */
    fun closeOnPhoneQuestion(app: String): String

    /** The line under that question; [visibleNow]: the user is looking at it on the phone's screen. */
    fun closeOnPhoneDetail(visibleNow: Boolean?): String
    fun closeOnPhoneApprove(): String
    fun closeOnPhoneDeny(): String

    /** Said once when the user approves for the task: what it means, in [app]. */
    fun confirmTaskNote(app: String): String

    /** Closing [app] on the phone's screen did not work: close it from Recents and try again. */
    fun closeOnPhoneFailed(app: String): String
    fun handOverTitle(request: HandOverRequest): String
    fun handOverBody(request: HandOverRequest, login: LoginMethod, mode: AgentMode): String

    /** Why the screen was handed over, in a sentence or two, for direct control's live log; null: nothing to say. Shown only, never sent. */
    fun handOverReason(request: HandOverRequest): String?

    /** Why the agent cannot see the screen (once per block); with a pointer to the small-windows option when that would help. */
    fun screenBlocked(reason: BlockReason): String

    /** The task card's footnote: tokens, and for Claude an estimated cost. */
    fun usage(tokens: Long, estimatedUsd: Double?): String

    /** Going back from Tapir's screen, [packageName] (null: not known) could not be brought back; the task stays paused. */
    fun returnFailed(packageName: String?): String = ""
}

/** What the conversation needs from the rest of Tapir. */
internal interface ChatHost {
    val events: Flow<CoreEvent>

    /** Called before the pilot sees each request (core: a paused direct session continues). */
    suspend fun onUserRequest()

    /** The user accepted a suggested way of working. The only path from the chat to a mode change. */
    fun userSelectedMode(mode: AgentMode)

    /** The chosen way of working (wording only). */
    val mode: AgentMode

    val loginMethod: LoginMethod

    /** True while the user drives the agent screen (see the pilot's device). */
    val userInControl: StateFlow<Boolean>

    /** Gives the screen to the user (virtual: touch forwarding; direct: pause). */
    fun takeOver()

    /** Gives it back to the agent. */
    fun handBack()

    /**
     * The user goes on while Tapir's own screen holds a direct-control task: back to the app
     * that was in front (the core ends that hold once it is there). Nothing otherwise. Called
     * before [handBack] / [onUserRequest] by every continue.
     */
    fun returnFromTapir() {}

    /** Why the screen could not be opened last time, if it could not. */
    fun openProblem(): OpenProblem?

    /** A request is about to run: keep the process in the foreground for it. */
    fun taskStarting()

    /**
     * The user stopped the task in the chat ([ChatSession.stopTask]): a virtual agent screen
     * closes with it, as with the notification's Stop. A direct-control session is left as it is
     * (it ends by itself when idle).
     */
    fun taskStopped() {}

    /** A new task begins: the cost estimate starts from zero. */
    fun resetCost()

    /** The current task's estimated Claude cost; null for other providers or unknown prices. */
    fun estimatedCostUsd(): Double?

    /** False until the first-run notice is accepted: no new task starts before that. */
    fun noticeAccepted(): Boolean = true

    /**
     * False until the terms of use of this version are agreed to: no task starts or continues
     * before that, not even one restored from before (unlike [noticeAccepted]).
     */
    fun termsAccepted(): Boolean = true
}

/** What the chat drives on the pilot. */
internal interface PilotControls {
    val state: StateFlow<PilotState>
    fun send(text: String)
    fun continueTask()
    fun stop()
}

/**
 * A failed model call as logcat gets it: the failure, the error's kind, its HTTP status and its
 * network problem, taken from the structured head of the detail ([app.tapir.agent.brain.CloudMapping.detail]:
 * "Kind[ http=N][ ...]: message"). Nothing of the message or a response body. Pure (unit-tested).
 */
internal object BrainFailureLog {
    private val KIND = Regex("[A-Z][A-Za-z]{0,40}")
    private val HTTP = Regex("http=\\d{3}")
    private val NETWORK = app.tapir.agent.cloud.NetworkProblem.entries.map { it.name }.toSet()

    fun line(failure: BrainFailure, detail: String?): String {
        val head = detail?.substringBefore(':')?.trim()?.split(' ').orEmpty()
        val kind = head.firstOrNull()?.takeIf { KIND.matches(it) }
        val rest = head.drop(1).filter { HTTP.matches(it) || it in NETWORK }
        return "task paused: brain ${failure.name}" + (listOfNotNull(kind) + rest).joinToString("") { " $it" }
    }
}

/** Cuts the part of a screenshot an action lands on (decoded off the main thread). */
internal fun interface TargetCropper {
    suspend fun crop(shot: Screenshot, focus: Region): ImageBitmap?

    companion object {
        val NONE = TargetCropper { _, _ -> null }
    }
}

/**
 * The conversation (app-scoped, so it survives activity recreation; saved by the app through
 * [ChatArchive] and put back with [restore] after process death) and
 * `:pilot`'s [TaskUi]. The chat screen and the floating chat both show [items] and send here.
 * Sending never waits: the pilot takes the message in its own loop. Questions, approvals and
 * hand-overs wait for the user's answer; when the pilot cancels one (the user typed instead, or
 * stopped), its card or buttons are withdrawn. Everything that waits for the user, and a pause,
 * is also reported to [notices] (the inbox and the system notification). Main thread only.
 */
internal class ChatSession(
    private val scope: CoroutineScope,
    private val texts: ChatTexts,
    private val host: ChatHost,
    private val log: CoreLog = CoreLog.NONE,
    private val cropper: TargetCropper = TargetCropper.NONE,
    private val notices: NoticeSink = NoticeSink.NONE,
) : TaskUi {
    private val _items = MutableStateFlow<List<ChatItem>>(emptyList())
    val items: StateFlow<List<ChatItem>> = _items.asStateFlow()

    private val _busy = MutableStateFlow(false)

    /** True while the pilot works on (or waits inside) a request, or one was just sent. */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private var pilot: PilotControls? = null
    private var nextId = 0L
    private var sentNotSeen = false
    private var currentTask: String? = null

    /** Open questions: Choices item id → its answer. */
    private val pendingChoices = HashMap<String, CompletableDeferred<String>>()
    private val pendingConfirms = HashMap<String, CompletableDeferred<ConfirmAnswer>>()
    private val pendingHandOvers = LinkedHashMap<String, CompletableDeferred<Unit>>()

    /** The buttons a pause offered: superseded (and withdrawn) once the task goes on or ends. */
    private val pauseChoiceIds = HashSet<String>()

    init {
        scope.launch {
            host.events.collect { e ->
                when (e) {
                    is CoreEvent.ScreenClosed -> {
                        // Stop on the agent screen, its notification or direct control's stop control stops the task too.
                        if (e.cause == ScreenCloseCause.STOPPED) pilot?.stop()
                        texts.screenClosed(e.mode, e.cause)?.let(::say)
                    }
                    is CoreEvent.ResumeRefused -> say(texts.resumeRefused(e.problem))
                    is CoreEvent.ReturnFailed -> say(texts.returnFailed(e.packageName))
                }
            }
        }
    }

    /** Connects the pilot (built after this session, since it talks to it). */
    fun attach(p: PilotControls) {
        pilot = p
        scope.launch { p.state.collect(::onPilotState) }
    }

    private fun inFlight(s: PilotState) = s is PilotState.Working || s is PilotState.WaitingForUser || s is PilotState.Paused

    fun send(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        val p = pilot ?: return
        if (!host.termsAccepted()) {
            // The chat screen shows the terms instead; nothing else gets here before them.
            log.warn("request not sent: the terms of use are not agreed to")
            return
        }
        if (!DataNoticeSetting.mayStartTask(host.noticeAccepted(), inFlight(p.state.value))) {
            // Only reachable from the floating chat: the chat screen shows the notice instead.
            log.warn("request not sent: the first-run notice is not accepted")
            return
        }
        // Unanswered buttons belong to the previous question (a pause's Continue and Stop
        // included: a message continues the task); the pilot withdraws its own too.
        removeItems { it is ChatItem.Choices && it.id !in pendingChoices && it.id != STOP_ITEM && it.id != HAND_BACK_ITEM }
        pauseChoiceIds.clear()
        add(ChatItem.User(newId("u"), t))
        val s = p.state.value
        if (s !is PilotState.Working && s !is PilotState.WaitingForUser && s !is PilotState.Paused) host.resetCost()
        sentNotSeen = true
        updateBusy(s)
        host.taskStarting()
        // A user's message means "go on". While a hand-over waits for them it hands the screen
        // back as its done control does; to a paused task it is Continue (the pilot resets the
        // limits; the gates above are Continue's). Either way back from Tapir's own screen first,
        // as every continue does, and the message goes to the model with the next step. A
        // question or an approval the pilot asked is answered (never approved) by the pilot.
        val handOver = pendingHandOvers.keys.lastOrNull()
        val continues = s is PilotState.Paused
        scope.launch {
            if (handOver != null) {
                host.returnFromTapir()
                // Into the pilot's inbox before the hand-over ends, so the next step reads it.
                p.send(t)
                onHandOverDone(handOver)
                host.onUserRequest()
                return@launch
            }
            if (continues) host.returnFromTapir()
            host.onUserRequest()
            p.send(t)
        }
    }

    /** A choice button was tapped: the buttons go away and the answer goes where it belongs. */
    fun choose(itemId: String, choiceId: String) {
        val item = _items.value.firstOrNull { it.id == itemId } as? ChatItem.Choices ?: return
        val choice = item.choices.firstOrNull { it.id == choiceId } ?: return
        removeItems { it.id == itemId }
        pendingChoices.remove(itemId)?.let {
            it.complete(choiceId)
            return
        }
        when {
            choiceId.startsWith(SYS_MODE) -> {
                val mode = AgentMode.entries.firstOrNull { it.name == choiceId.removePrefix(SYS_MODE) } ?: return
                // The user's own tap: the one way the chat changes the mode.
                host.userSelectedMode(mode)
                say(texts.modeSwitched(mode))
            }
            choiceId == SYS_DECLINE -> Unit
            choiceId == SYS_CONTINUE -> {
                if (!host.termsAccepted()) return
                if (!DataNoticeSetting.mayStartTask(host.noticeAccepted(), pilot?.state?.value?.let(::inFlight) == true)) return
                host.taskStarting()
                scope.launch {
                    host.returnFromTapir()
                    host.onUserRequest()
                    pilot?.continueTask()
                }
            }
            choiceId == SYS_STOP -> stopTask(StopFrom.CHAT)
            choiceId == SYS_HAND_BACK -> scope.launch {
                host.returnFromTapir()
                host.handBack()
                host.onUserRequest()
            }
            else -> log.warn("unknown choice ${choice.id.take(16)}")
        }
    }

    /**
     * Direct control's continue control ([ResumeOffer]): exactly what the choice or button it
     * stands for does. A refused resume is said in the chat ([CoreEvent.ResumeRefused]).
     */
    fun resume(offer: ResumeOffer) {
        log.info("floating chat: continue (${offer.javaClass.simpleName})")
        when (offer) {
            is ResumeOffer.HandOverDone -> onHandOverDone(offer.itemId)
            is ResumeOffer.ContinueTask -> choose(offer.itemId, SYS_CONTINUE)
            // The give-back item (if any) stays until the pilot stops waiting: a refused resume
            // must not take the button away.
            ResumeOffer.HandBack -> scope.launch {
                host.returnFromTapir()
                host.handBack()
                host.onUserRequest()
            }
        }
    }

    /** Where in the chat the user stopped the task, for the log. */
    enum class StopFrom(val label: String) {
        /** The plain stop button, or a pause's Stop. */
        CHAT("chat"),

        /** The pause bar's End task. */
        PAUSE_BAR("pause bar"),
    }

    /** The user stopped the task in the chat: the task ends, and a virtual agent screen closes with it ([ChatHost.taskStopped]). */
    fun stopTask(from: StopFrom) {
        log.info("chat: stop (${from.label})")
        pilot?.stop()
        host.taskStopped()
    }

    fun onConfirm(itemId: String, answer: ConfirmAnswer) {
        val d = pendingConfirms.remove(itemId) ?: return
        // The third answer only where it was offered; anywhere else it is a plain approval.
        val offered = (items.value.firstOrNull { it.id == itemId } as? ChatItem.Confirm)?.offerTask == true
        val given = if (answer == ConfirmAnswer.ApprovedForTask && !offered) ConfirmAnswer.Approved else answer
        update(itemId) { (it as? ChatItem.Confirm)?.copy(answer = given) ?: it }
        d.complete(given)
    }

    fun onHandOverDone(itemId: String) {
        val d = pendingHandOvers[itemId] ?: return
        host.handBack()
        d.complete(Unit)
    }

    /**
     * The saved conversation ([ChatArchive]), put before anything said since the start. New ids
     * continue after the restored ones.
     */
    fun restore(saved: List<ChatItem>) {
        if (saved.isEmpty()) return
        nextId = maxOf(nextId, ChatArchive.nextId(saved))
        _items.value = saved + _items.value
    }

    /** Empties the chat (the user deleted the conversation; no task runs or waits then). */
    fun clear() = load(emptyList())

    /**
     * Shows another saved conversation in place of this one (only while no task runs, waits or
     * is paused: nothing is pending then). New ids continue after its own.
     */
    fun load(saved: List<ChatItem>) {
        currentTask = null
        pauseChoiceIds.clear()
        sentNotSeen = false
        nextId = ChatArchive.nextId(saved)
        _items.value = saved
        pilot?.state?.value?.let(::updateBusy)
    }

    /**
     * Applies the pilot's current state to the items now (stop button gone, no spinning card)
     * instead of when the state collector next runs: before the chat is saved for a switch.
     */
    fun settle() {
        pilot?.state?.value?.let(::onPilotState)
    }

    /** The model's reasoning for a step, folded. */
    fun thought(text: String) {
        if (text.isNotBlank()) add(ChatItem.Thought(newId("th"), text))
    }

    // ---- TaskUi ------------------------------------------------------------------------------

    override fun say(text: String) {
        if (text.isNotBlank()) add(ChatItem.Agent(newId("a"), text))
    }

    override fun startTask(title: String): TaskCard {
        val id = newId("t")
        currentTask = id
        add(ChatItem.Task(id, title, emptyList(), running = true))
        return object : TaskCard {
            override fun step(text: String) = updateTask(id) { t ->
                t.copy(steps = t.steps.allDone() + TaskStep(text, done = false), running = true)
            }

            override fun finish(success: Boolean) = updateTask(id) { t -> t.copy(steps = t.steps.allDone(), running = false) }
        }
    }

    override suspend fun ask(question: String, choices: List<String>): String {
        say(question)
        notices.notice(NoticeKind.QUESTION, question)
        if (choices.isEmpty()) return CompletableDeferred<String>().await() // a typed message answers it
        val id = newId("q")
        val answers = choices.mapIndexed { i, label -> Choice("ask:$i", label, primary = i == 0) }
        return waitForChoice(id, answers).let { picked -> answers.first { it.id == picked }.label }
    }

    override suspend fun confirm(request: ConfirmRequest): ConfirmReply {
        val id = newId("k")
        val target = request.screenshot?.let { shot -> request.focus?.let { f -> runCatching { cropper.crop(shot, f) }.getOrNull() } }
        val answer = CompletableDeferred<ConfirmAnswer>()
        pendingConfirms[id] = answer
        val closing = request.app?.takeIf { ConfirmCause.CLOSE_ON_PHONE_SCREEN in request.causes }
        val item = if (closing != null) {
            // Not the model's action: Tapir asks to close the app on the phone's own screen.
            ChatItem.Confirm(
                id, texts.closeOnPhoneQuestion(closing.label), texts.closeOnPhoneDetail(request.visibleOnPhone), closing.label, null,
                approveLabel = texts.closeOnPhoneApprove(), denyLabel = texts.closeOnPhoneDeny(),
            )
        } else {
            val reason = request.reason.trim().takeIf { it.isNotEmpty() } ?: texts.confirmReason(request)
            ChatItem.Confirm(id, request.description, reason, request.app?.label, target, offerTask = request.taskApproval && request.app != null)
        }
        add(item)
        notices.notice(NoticeKind.CONFIRM, item.action)
        try {
            return when (answer.await()) {
                ConfirmAnswer.Approved -> ConfirmReply.APPROVED
                ConfirmAnswer.ApprovedForTask -> ConfirmReply.APPROVED_FOR_TASK.also {
                    // Once, when it is given; later steps it covers just run.
                    request.app?.let { say(texts.confirmTaskNote(it.label)) }
                }
                ConfirmAnswer.Denied -> ConfirmReply.NOT_APPROVED
            }
        } finally {
            if (pendingConfirms.remove(id) != null) removeItems { it.id == id } // withdrawn unanswered
        }
    }

    override suspend fun askAppAccess(app: AppRef): AppAccess {
        val question = texts.appAccessQuestion(app)
        say(question)
        notices.notice(NoticeKind.APP_ACCESS, question)
        val options = listOf(AppAccess.ONCE, AppAccess.CONVERSATION, AppAccess.ALWAYS, AppAccess.NO)
        val picked = waitForChoice(
            newId("p"),
            options.map { Choice("access:${it.name}", texts.accessLabel(it), primary = it == AppAccess.ONCE) },
            note = texts.accessButtonsOnly(),
        )
        return options.first { "access:${it.name}" == picked }
    }

    override suspend fun handOver(request: HandOverRequest): HandBack {
        val id = newId("h")
        val done = CompletableDeferred<Unit>()
        pendingHandOvers[id] = done
        host.takeOver()
        val title = texts.handOverTitle(request)
        add(ChatItem.HandOver(id, title, texts.handOverBody(request, host.loginMethod, host.mode), waiting = true, reason = texts.handOverReason(request)))
        notices.notice(NoticeKind.HAND_OVER, (request as? HandOverRequest.Requested)?.message?.trim()?.takeIf { it.isNotEmpty() } ?: title)
        var finished = false
        try {
            coroutineScope {
                // "I'm done" in the chat, or the user gave the screen back on the agent screen.
                val tapped = async { done.await() }
                val returned = async {
                    host.userInControl.first { it }
                    host.userInControl.first { !it }
                }
                select<Unit> {
                    tapped.onAwait { returned.cancel() }
                    returned.onAwait { tapped.cancel() }
                }
            }
            finished = true
            return HandBack.DONE
        } finally {
            pendingHandOvers.remove(id)
            if (finished) update(id) { (it as? ChatItem.HandOver)?.copy(waiting = false) ?: it } else removeItems { it.id == id }
        }
    }

    override fun paused(reason: PauseReason) {
        val openProblem = if (reason == PauseReason.ScreenGone) host.openProblem() else null
        val text = texts.paused(reason, host.mode, openProblem)
        val detail = pauseDetail(reason)
        // Once per pause, for logcat: the kind, the HTTP status and the network problem only (never the message).
        if (reason is PauseReason.BrainFailed) log.warn(BrainFailureLog.line(reason.failure, detail))
        if (text.isNotBlank()) add(ChatItem.Agent(newId("a"), text, detail?.let(texts::serviceDetail)))
        // A task restored after the process ended is no new event (it would repeat on every start).
        if (reason != PauseReason.Interrupted) notices.notice(NoticeKind.PAUSED, text, texts.pauseAlert(reason))
        val suggestion = (openProblem as? OpenProblem.NotSetUp)?.suggestion
        if (suggestion != null) {
            say(texts.suggestion(suggestion))
            add(
                ChatItem.Choices(
                    newId("c").also(pauseChoiceIds::add),
                    listOf(Choice(SYS_MODE + suggestion.name, texts.suggestionAccept(suggestion), primary = true), Choice(SYS_DECLINE, texts.suggestionDecline())),
                ),
            )
        }
        add(ChatItem.Choices(newId("c").also(pauseChoiceIds::add), listOf(Choice(SYS_CONTINUE, texts.continueLabel(), primary = true), Choice(SYS_STOP, texts.stopLabel()))))
    }

    /** A new request was not started (an overall limit is reached): the reason, nothing to continue. */
    override fun refused(reason: PauseReason) {
        say(texts.paused(reason, host.mode, null))
    }

    override fun couldNotCloseOnPhoneScreen(app: AppRef) {
        say(texts.closeOnPhoneFailed(app.label))
    }

    override fun screenBlocked(block: ScreenBlock) {
        say(texts.screenBlocked(block.toReason()))
    }

    override fun showUsage(usage: TokenUsage) {
        val id = currentTask ?: return
        val note = texts.usage(usage.total, host.estimatedCostUsd())
        updateTask(id) { it.copy(footnote = note) }
    }

    // ---- pilot state -------------------------------------------------------------------------

    private fun onPilotState(s: PilotState) {
        if (s is PilotState.Working || s is PilotState.WaitingForUser || s is PilotState.Paused) sentNotSeen = false
        if (s is PilotState.Idle || s is PilotState.Finished) sentNotSeen = false
        updateBusy(s)
        // A pause's buttons answer that pause only (continue does nothing otherwise): once the
        // task goes on, is stopped or ends, they are withdrawn, so nothing claims to wait.
        if (s !is PilotState.Paused && pauseChoiceIds.isNotEmpty()) {
            removeItems { it.id in pauseChoiceIds }
            pauseChoiceIds.clear()
        }
        val running = s is PilotState.Working || s is PilotState.WaitingForUser
        // One plain stop button while a task runs.
        val hasStop = _items.value.any { it.id == STOP_ITEM }
        if (running && currentTaskRunning() && !hasStop) {
            add(ChatItem.Choices(STOP_ITEM, listOf(Choice(SYS_STOP, texts.stopLabel()))))
        } else if (!running && hasStop) {
            removeItems { it.id == STOP_ITEM }
        }
        // The user holds the screen without being asked: a way to give it back.
        val holding = s == PilotState.WaitingForUser(WaitReason.USER_IN_CONTROL)
        val hasHandBack = _items.value.any { it.id == HAND_BACK_ITEM }
        if (holding && !hasHandBack) add(ChatItem.Choices(HAND_BACK_ITEM, listOf(Choice(SYS_HAND_BACK, texts.handBackLabel(), primary = true))))
        else if (!holding && hasHandBack) removeItems { it.id == HAND_BACK_ITEM }
        // A paused, stopped or finished task does not spin.
        if (!running) _items.value = _items.value.map { if (it is ChatItem.Task && it.running) it.copy(running = false) else it }
        if (s is PilotState.Idle || s is PilotState.Finished) currentTask = currentTask.takeIf { s is PilotState.Finished }
    }

    private fun updateBusy(s: PilotState) {
        _busy.value = sentNotSeen || s is PilotState.Working || s is PilotState.WaitingForUser
    }

    private fun currentTaskRunning(): Boolean = _items.value.any { it is ChatItem.Task && it.id == currentTask }

    // ---- helpers -----------------------------------------------------------------------------

    private suspend fun waitForChoice(id: String, choices: List<Choice>, note: String? = null): String {
        val answer = CompletableDeferred<String>()
        pendingChoices[id] = answer
        add(ChatItem.Choices(id, choices, note))
        try {
            return answer.await()
        } finally {
            if (pendingChoices.remove(id) != null) removeItems { it.id == id } // withdrawn unanswered
        }
    }

    private fun add(item: ChatItem) {
        // The stop and give-back buttons stay last.
        val (sticky, rest) = _items.value.partition { it.id == STOP_ITEM || it.id == HAND_BACK_ITEM }
        _items.value = rest + item + sticky
    }

    private fun removeItems(predicate: (ChatItem) -> Boolean) {
        _items.value = _items.value.filterNot(predicate)
    }

    private fun update(id: String, change: (ChatItem) -> ChatItem) {
        _items.value = _items.value.map { if (it.id == id) change(it) else it }
    }

    private fun updateTask(id: String, change: (ChatItem.Task) -> ChatItem.Task) {
        _items.value = _items.value.map { if (it.id == id && it is ChatItem.Task) change(it) else it }
    }

    private fun List<TaskStep>.allDone() = map { if (it.done) it else it.copy(done = true) }

    private fun newId(prefix: String) = prefix + (nextId++)

    companion object {
        /** Choices the chat answers itself (never passed to the model). */
        internal const val SYS_MODE = "sys:mode:"
        internal const val SYS_DECLINE = "sys:decline"
        internal const val SYS_CONTINUE = "sys:continue"
        internal const val SYS_STOP = "sys:stop"
        internal const val SYS_HAND_BACK = "sys:handback"
        internal const val STOP_ITEM = "stop"
        internal const val HAND_BACK_ITEM = "handback"
    }
}
