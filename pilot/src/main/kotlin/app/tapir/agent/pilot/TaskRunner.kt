package app.tapir.agent.pilot

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** What a [TaskRunner] works with; shared by all tasks of one [Pilot]. */
internal class Env(
    val brain: Brain,
    val device: Device,
    val ui: TaskUi,
    val policy: AppPolicy,
    /** Replaced only between tasks ([Pilot.switchConversation]). */
    var store: TaskStore,
    val config: PilotConfig,
    val clock: Clock,
    val inbox: Inbox,
    val state: MutableStateFlow<PilotState>,
    val usage: MutableStateFlow<TokenUsage>,
    /** Read at every step, so a changed setting applies at once; null = no budget. */
    val tokenBudget: () -> Long?,
    /** Overall limits outside the task, read before every step; null = go on. */
    val spendGate: () -> SpendLimit? = { null },
    /** Diagnostics: shapes only (tool names, kinds), never arguments or text. */
    val trace: (String) -> Unit = {},
    /** The user's language as an English name, read when a run starts ([Pilot]'s language); null = not known. */
    val language: () -> String? = { null },
) {
    /**
     * A pause asked for while the task waits for the user ([Pilot.pauseWaiting]); only the wait
     * that is open when it is set answers it (each wait clears it first).
     */
    val leave = MutableStateFlow<PauseReason?>(null)

    /**
     * Packages the user allowed for the rest of the conversation ([AppAccess.CONVERSATION]). In
     * memory only: emptied when another or a new conversation is opened ([Pilot]); never an app
     * level, so [policy] is not touched.
     */
    val conversationApps: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
}

/** How a run of the loop ended (a cancelled run ends with CancellationException instead). */
internal sealed interface RunEnd {
    data class Finished(val summary: String, val success: Boolean) : RunEnd

    /** A plain reply to a message that needed no screen work. */
    data class Replied(val text: String) : RunEnd

    data class Paused(val reason: PauseReason) : RunEnd
}

/**
 * The step loop of one task: observe, ask the Brain, check, act, wait, repeat. One instance lives
 * as long as its task (across pauses); [run] is called again to continue.
 *
 * While Tapir's own screen holds the task ([Device.screenAway]) the user can still talk to it
 * there: a message (or an answer, or "done" on a hand-over) given there gets a talk turn, a model
 * call on the screenshots from before with [AWAY_NOTE], without a new look. A reply stays in
 * Tapir; a screen action chosen in a talk turn is not run: Tapir goes back to the app
 * ([Device.requestReturn]), looks again and asks again ([CHOSEN_AWAY]). Nothing is ever run while
 * Tapir's own screen is in front. Time spent so does not count against the time limit.
 */
internal class TaskRunner(val task: TaskState, private val env: Env) {
    /** The task card, once the first screen action came. */
    var card: TaskCard? = null
        private set

    /** Apps the user chose not to close on the phone's screen in this task (never asked again in it). */
    private val closeDeclined = mutableSetOf<String>()

    /** An approval whose action did not run only because the user had Tapir's panel ([HeldApproval]). */
    private val heldApproval = HeldApproval()

    private val config = env.config
    private val gate = AppGate(env.policy, config.ownPackageName)
    private val confirmWords = RiskWords(RiskWords.CONFIRM_ENGLISH + RiskWords.CONFIRM_KOREAN + config.extraConfirmWords)
    private val repeat = RepeatGuard()

    /** Newest last; at most three. Never persisted. */
    private val screens = ArrayDeque<Observation>()

    /** What blocks the screen since the last capture that showed it (already told to the user). */
    private var block: ScreenBlock? = null
    private var changedSinceCapture = true
    private var notes = mutableListOf<String>()
    private var apps: List<LaunchableApp>? = null
    private var lastCardLine: String? = null
    private var segmentStart: Long? = null

    /** The user said something from Tapir's own screen that the model has not seen yet: a talk turn is due. */
    private var talkPending = false

    /** Tapir's own screen held the task since the last look: the note after the return says so. */
    private var awaySinceLook = false

    /** Steps in a row with an action refused as a sign-in, password or code step ([Performed.secret]). */
    private var secretInARow = 0

    /** Tapir handed such a step to the user by itself, and no action has run since. */
    private var secretHandedBack = false

    /** The last aimed action was refused because the screen changed shape ([ScreenShape]); none ran since. */
    private var shapeRefusedLast = false

    /**
     * Whether home is among the tools of the current run: read from [Device.noHomeScreen] when the
     * run starts and kept for the whole run, so the tools and the rules stay the same from step to
     * step (prompt caching). A mode change reaches the model at the next run (a continue).
     */
    private var homeOffered = true

    /** The last step's home was not run: there is no home screen ([noHome]). */
    private var homeRefusedLast = false

    /** A message for this task while it is paused; [run] continues with it. */
    fun addMessage(text: String) {
        task.additions += text
        talkPending = true
    }

    /** The user chose to continue after a pause: the limits count from zero again. */
    fun prepareContinue() {
        task.resetLimits()
        repeat.reset()
        shapeRefusedLast = false
        homeRefusedLast = false
    }

    suspend fun run(): RunEnd {
        val profile = env.brain.profile
        homeOffered = env.device.noHomeScreen() == null
        // Like home: read once per run, so the rules stay the same from step to step (prompt caching).
        val language = env.language()?.trim()?.takeIf { it.isNotEmpty() }
        env.trace("language: ${language ?: "not known (the request's)"}")
        val prompts = PromptBuilder(profile, config, homeOffered, language)
        task.title?.let { if (card == null) card = env.ui.startTask(it) }
        startTimer()
        try {
            var retriedNoAction = false
            while (true) {
                drainMessages()
                limitReached()?.let { return RunEnd.Paused(it) }
                val held = task.screenWorkStarted && env.device.userInControl.value
                val talking = held && env.device.screenAway.value && talkPending
                if (held && !talking) {
                    // The user has the screen: wait for it (or for a message from Tapir's own screen).
                    if (!waitForControl()) talkPending = true
                    continue
                }
                if (talking) {
                    awaySinceLook = true
                } else if (task.screenWorkStarted) {
                    if (awaySinceLook) {
                        awaySinceLook = false
                        changedSinceCapture = true
                        notes += USER_HAD_TAPIR
                    }
                    when (lookOnce()) {
                        Look.SEEN -> Unit
                        Look.GONE -> return RunEnd.Paused(PauseReason.ScreenGone)
                        Look.USER -> continue // taken again meanwhile; the top of the loop waits
                    }
                }
                if (!talking) summariseIfNeeded(prompts)
                env.state.value = PilotState.Working(task.step + 1, null)
                val request = prompts.step(task, screens.toList(), if (talking) notes + AWAY_NOTE else notes)
                talkPending = false
                val call = if (talking) talkCall(request) else unlessUserTakesOver { env.brain.call(request) }
                val reply = when (val r = call) {
                    null -> continue // the user took the screen; the top of the loop waits for them
                    is BrainResult.Failed -> return RunEnd.Paused(PauseReason.BrainFailed(r.failure, r.detail?.trim()?.takeIf { it.isNotEmpty() }))
                    is BrainResult.Reply -> r
                }
                addUsage(reply.usage)
                if (reply.toolCalls.isEmpty()) {
                    env.trace("step ${task.step + 1}: no tool call")
                    // Shown to the user with the pause: never with leaked tool-call markup.
                    val said = LeakedMarkup.cut(reply.answer, "text")
                    if (reply.stopReason == StopReason.REFUSAL) return RunEnd.Paused(PauseReason.Refused(said))
                    if (retriedNoAction) return RunEnd.Paused(PauseReason.NoAction(said))
                    retriedNoAction = true
                    notes += NO_TOOL_CALL
                    if (talking) talkPending = true
                    continue
                }
                retriedNoAction = false
                if (talking && reply.toolCalls.any { it.name in ToolNames.SCREEN }) {
                    // Chosen on the old screenshot: not run, not a step. Back to the app, look, ask again.
                    env.trace("step ${task.step + 1}: screen action chosen on Tapir's screen; going back first")
                    notes = mutableListOf(CHOSEN_AWAY)
                    env.device.requestReturn()
                    continue
                }
                notes = mutableListOf()
                env.trace("step ${task.step + 1}: ${reply.toolCalls.joinToString(",") { toolLabel(it.name) }}")
                task.step++
                task.stepsSinceContinue++
                val next = step(reply.toolCalls, profile.coordinates)
                env.store.save(task.snapshot())
                when (next) {
                    // Cut short when the user takes the screen: that wait is theirs, off the clock.
                    is StepEnd.Next -> if (next.delayMillis > 0) {
                        withTimeoutOrNull(next.delayMillis) { env.device.userInControl.first { it } }
                    }
                    is StepEnd.Stop -> return next.end
                }
            }
        } catch (e: LeftWhileWaiting) {
            // The step that waited is counted but left no log line: the note tells the model.
            env.trace("step ${task.step}: wait withdrawn; pauses")
            notes += LEFT_WAITING
            changedSinceCapture = true
            return RunEnd.Paused(e.reason)
        } finally {
            stopTimer()
        }
    }

    /** Ends a wait for the user and the run with it ([Env.leave]). */
    private class LeftWhileWaiting(val reason: PauseReason) : Exception() {
        override fun fillInStackTrace(): Throwable = this
    }

    // ---- one step ---------------------------------------------------------------------------

    private sealed interface StepEnd {
        data class Next(val delayMillis: Long) : StepEnd
        data class Stop(val end: RunEnd) : StepEnd
    }

    /** What happened to one action. */
    private data class Performed(
        val result: String,
        val executed: Boolean = false,
        val failed: Boolean = false,
        val stopBatch: Boolean = false,
        val delayMillis: Long = 0,
        val end: RunEnd? = null,
        /** Not run because the user had the screen or Tapir's panel ([DeviceResult.UserInControl]). */
        val userHadScreen: Boolean = false,
        /** Refused as a sign-in, password, code or card step ([SecretSteps], [DeviceResult.SecretField]). */
        val secret: Boolean = false,
        /** Which rule left it not run (or which known way it failed), for the log; null: none to say. */
        val kind: OutcomeKind? = null,
    )

    private suspend fun step(calls: List<ToolCall>, convention: CoordinateConvention): StepEnd {
        val image = (screens.lastOrNull() as? Observation.Image)?.shot
        val parser = ActionParser(convention, image?.let { ScreenSize(it.width, it.height) })
        val parsed = calls.map { it to parser.parse(it) }
        val valid = parsed.mapNotNull { (it.second as? Parsed.Ok)?.action }
        valid.forEach { a -> a.meta?.let { task.addMemo(it.memo) } }
        if (calls.any { it.name in ToolNames.SCREEN }) ensureCard()

        val entries = mutableListOf<String>()
        var failed = false
        var executed = false
        var delayMillis = 0L
        var end: RunEnd? = null
        var secret = false
        var shapeChanged = false
        var homeRefused = false

        val structure = batchProblem(calls)
        // Only open_app helps on an empty screen; nothing seen yet in this run: look first.
        val needsApp = structure == null && calls.any { it.name in ToolNames.SCREEN && it.name != ToolNames.OPEN_APP }
        if (needsApp && screens.isEmpty() && !observe(afterStep = task.step - 1)) {
            entries += calls.joinToString(", ") { it.name } + " → not run: the screen is gone"
            writeLog(valid, entries)
            return StepEnd.Stop(RunEnd.Paused(PauseReason.ScreenGone))
        }
        val emptyScreen = screens.lastOrNull() is Observation.Empty
        // On the virtual screen a home call gets its own answer (there is no home screen), also when it is empty.
        val noHome = env.device.noHomeScreen()
        val verdict = when {
            structure != null -> RepeatGuard.Verdict.OK
            valid.size == calls.size -> repeat.check(valid, image?.let(RepeatGuard::hash))
            else -> repeat.check(emptyList(), null)
        }
        when {
            structure != null -> {
                env.trace("step ${task.step}: not run (batch rules)")
                entries += calls.joinToString(", ") { it.name } + " → not run: $structure"
                notes += structure
                failed = true
            }
            verdict == RepeatGuard.Verdict.SKIP_AND_WARN -> {
                env.trace("step ${task.step}: not run (repeated)")
                entries += valid.joinToString(", ") { it.label } + " → not run: same as the last step on an unchanged screen"
                notes += REPEATED
                failed = true
            }
            verdict == RepeatGuard.Verdict.STOP -> {
                env.trace("step ${task.step}: not run (repeated again; pauses)")
                entries += valid.joinToString(", ") { it.label } + " → not run: repeated again; paused for the user"
                end = RunEnd.Paused(PauseReason.Repeating)
            }
            else -> for ((call, p) in parsed) {
                // No touch into nothing; counts as a failure, so a model that never opens an app ends at the failure limit.
                if (emptyScreen && call.name in ToolNames.SCREEN && call.name != ToolNames.OPEN_APP && !(call.name == ToolNames.HOME && noHome != null)) {
                    env.trace("step ${task.step}: ${toolLabel(call.name)} -> not run (empty screen)")
                    entries += "${call.name} → not run: $EMPTY_NOT_RUN"
                    notes += "Not run: $EMPTY_NOT_RUN"
                    failed = true
                    break
                }
                if (p is Parsed.Invalid) {
                    env.trace("step ${task.step}: ${toolLabel(call.name)} -> not run (invalid)")
                    entries += "${call.name} → not run: ${p.problem}"
                    notes += "Not run: ${p.problem}"
                    failed = true
                    break
                }
                val action = (p as Parsed.Ok).action
                val r = perform(action, calls.size)
                env.trace("step ${task.step}: ${toolLabel(call.name)} -> ${outcome(r)}")
                entries += "${action.label} → ${r.result}"
                failed = failed || r.failed
                executed = executed || r.executed
                secret = secret || r.secret
                shapeChanged = shapeChanged || r.kind == OutcomeKind.SCREEN_SHAPE
                homeRefused = homeRefused || r.kind == OutcomeKind.NO_HOME_SCREEN
                delayMillis = maxOf(delayMillis, r.delayMillis)
                if (r.end != null) {
                    end = r.end
                    break
                }
                if (r.stopBatch) break
            }
        }
        if (executed) secretHandedBack = false
        if (!secret) {
            secretInARow = 0
        } else if (++secretInARow >= SECRET_STEPS_TO_HAND_OVER && end == null) {
            secretInARow = 0
            if (secretHandedBack) {
                // Handed over once already and nothing has run since: no second round of the same.
                env.trace("step ${task.step}: sign-in step refused again after the hand-back; pauses")
                end = RunEnd.Paused(PauseReason.SecretStep)
            } else {
                entries += secretHandOver()
            }
        }
        writeLog(valid, entries)
        homeRefusedLast = homeRefused
        // A step that only met a changed screen, or a home with no home screen, neither failed nor
        // did anything: the count stays.
        if (failed) task.consecutiveFailures++ else if (executed || !(shapeChanged || homeRefused)) task.consecutiveFailures = 0
        if (executed) changedSinceCapture = true
        if (shapeChanged) {
            // Look again for a new screenshot; the same choice on it is not a repeat (it never ran).
            changedSinceCapture = true
            repeat.reset()
        }
        return end?.let { StepEnd.Stop(it) } ?: StepEnd.Next(if (executed) maxOf(delayMillis, config.stepDelayMillis) else 0)
    }

    /** What became of one action, for the log: a kind only, never the result text. */
    private fun outcome(r: Performed): String =
        outcomeLabel(executed = r.executed, notRun = r.result.startsWith("not run"), failed = r.failed, ends = r.end != null, kind = r.kind)

    /** A tool name for the log: one of ours, else just "unknown" (the model chose the string). */
    private fun toolLabel(name: String) = if (name in ToolNames.SCREEN || name in ToolNames.CONTROL) name else "unknown"

    private fun batchProblem(calls: List<ToolCall>): String? = when {
        calls.size > MAX_BATCH -> "Too many actions in one reply (${calls.size}); send at most $MAX_BATCH."
        calls.size > 1 && calls.any { it.name in ToolNames.CONTROL } -> "ask_user, hand_over, finish and reply must be sent alone."
        calls.dropLast(1).any { it.name in ToolNames.CHANGING } -> "${ToolNames.changingList(homeOffered)} may only come last in a batch."
        else -> null
    }

    private fun writeLog(valid: List<Action>, entries: List<String>) {
        val intent = valid.mapNotNull { it.meta?.intent }.distinct().joinToString(" / ").ifEmpty { "(no valid action)" }
        val judged = valid.firstOrNull()?.meta?.takeIf { it.previous != Outcome.NONE && task.step > 1 }?.let {
            " | step ${task.step - 1} judged ${it.previous.name.lowercase()}" + (if (it.previousNote.isEmpty()) "" else ": ${it.previousNote}")
        }.orEmpty()
        task.log += "${task.step}. $intent | ${entries.joinToString("; ")}$judged"
    }

    private suspend fun perform(action: Action, count: Int): Performed = when (action) {
        is Action.Reply -> {
            env.ui.say(action.text)
            if (task.screenWorkStarted) Performed("said ${ActionParser.quote(action.text)}")
            else Performed("said", end = RunEnd.Replied(action.text))
        }
        is Action.Finish -> {
            env.ui.say(action.summary)
            card?.finish(action.success)
            Performed(action.rationale.ifEmpty { "finished" }, end = RunEnd.Finished(action.summary, action.success))
        }
        is Action.AskUser -> ask(action)
        is Action.HandOver -> handOver(action)
        is Action.Screen -> screenAction(action, count)
    }

    private suspend fun ask(a: Action.AskUser): Performed {
        val answer = userWait(WaitReason.QUESTION) {
            coroutineScope {
                val asked = async { env.ui.ask(a.question, a.choices) }
                when (val r = env.inbox.race(asked)) {
                    is Inbox.Answer.Ui -> r.value
                    is Inbox.Answer.Typed -> r.text.also { asked.cancel() }
                }
            }
        }
        task.additions += "Answer to \"${a.question}\": $answer"
        // Answered on Tapir's own screen: the model answers from there first.
        if (task.screenWorkStarted && env.device.screenAway.value) talkPending = true
        return Performed("the user answered (see their messages)")
    }

    /**
     * Two steps in a row refused as a sign-in, password or code step: Tapir hands the screen over
     * itself instead of waiting for the model to. Returns the log entry.
     */
    private suspend fun secretHandOver(): String {
        env.trace("hand-over: automatic, sign-in step")
        notes.remove("Not run: $SECRET_STEP")
        val back = userWait(WaitReason.HAND_OVER) { env.ui.handOver(HandOverRequest.SecretStep) }
        afterHandOver()
        secretHandedBack = true
        return if (back == HandBack.DONE) {
            notes += SECRET_HANDED_BACK
            "Tapir handed this part to the user → the user did it and handed the screen back"
        } else {
            notes += SECRET_HAND_OVER_DECLINED
            "Tapir handed this part to the user → the user declined to do it"
        }
    }

    private suspend fun handOver(a: Action.HandOver): Performed {
        env.trace("hand-over: the model's hand_over")
        val back = userWait(WaitReason.HAND_OVER) { env.ui.handOver(HandOverRequest.Requested(a.message, blockedBy = block)) }
        afterHandOver()
        return Performed(if (back == HandBack.DONE) "the user handed the screen back" else "the user declined to take over")
    }

    private suspend fun screenAction(a: Action.Screen, count: Int): Performed {
        if (env.device.userInControl.value) return Performed("not run: the user has taken the screen", stopBatch = true, kind = OutcomeKind.USER_HAS_SCREEN)
        if (a is Action.Home) env.device.noHomeScreen()?.let { return noHome(it) }

        var level = AppLevel.ALLOWED
        var app: AppRef? = null
        when (a) {
            is Action.OpenApp -> {
                val installed = apps()
                // Tapir itself is always among them: none at all means the list could not be read (not kept, read again next time).
                if (installed.isEmpty()) return notRun(NO_APP_LIST, OutcomeKind.NO_APP_LIST)
                val found = when (val r = AppResolver.resolve(a.app, installed)) {
                    is AppResolver.Result.Found -> r.app
                    is AppResolver.Result.Problem -> return notRun(r.problem, if (r.several) OutcomeKind.SEVERAL_APPS else OutcomeKind.NO_SUCH_APP)
                }
                app = AppRef(found.packageName, found.label)
            }
            is Action.Tap, is Action.LongPress, is Action.Swipe, is Action.TypeText, is Action.EditText, is Action.PressEnter ->
                // Not known which app is in front: its level cannot be checked, so nothing is done there.
                app = env.device.foregroundApp()?.let { ref(it) } ?: return unknownApp()
            is Action.Back, is Action.Home, is Action.Wait -> Unit // ways out of an app, or no touch at all
        }
        if (app != null) {
            when (val access = access(app)) {
                is Access.Allowed -> level = access.level
                is Access.Blocked -> return notRun(access.problem, access.kind)
            }
        }

        val secret = SecretSteps.refuses(a) {
            env.device.focusedFieldKind().also { env.trace("sign-in wording on typing: focused field ${it?.name?.lowercase() ?: "unknown"}") }
        }
        if (secret) return notRun(SECRET_STEP, OutcomeKind.SIGN_IN_STEP).copy(secret = true)

        val causes = buildSet {
            if (a.meta.risky) add(ConfirmCause.MODEL_FLAGGED)
            // Wording is checked for actions that can commit something (swipe-to-pay and
            // swipe-to-delete exist; Enter sends messages and submits forms), not for type_text and
            // the text edits (changing a field commits nothing by itself) or open_app (opening an
            // app is gated by the app levels).
            if (a is Action.Tap || a is Action.LongPress || a is Action.Swipe || a is Action.PressEnter) {
                if (confirmWords.match(a.meta.intent, a.meta.riskReason) != null) add(ConfirmCause.RISKY_WORDING)
            }
            if (a is Action.Tap || a is Action.LongPress || a is Action.PressEnter) {
                if (level == AppLevel.EXTRA_CONFIRM) add(ConfirmCause.APP_EXTRA_CONFIRM)
            }
        }
        val pkg = app?.packageName
        val money = causes.isNotEmpty() && TaskApproval.moneyWording(a.meta.intent, a.meta.riskReason)
        // Approved for the task in this app: no question, so it may run in a batch like any other.
        val covered = TaskApproval.covers(task.approvedForTask, causes, pkg, money)
        val asks = causes.isNotEmpty() && !covered
        // Called for every screen action: anything in between uses a held approval up.
        val carried = heldApproval.take(a, pkg, causes, env.clock.nowMillis()) && asks
        if (covered) {
            env.trace("confirmation: covered by the task approval (${TaskApproval.causesLabel(causes)})")
        } else if (carried) {
            env.trace("confirmation: the approval of the step that did not run is used for its retry")
        } else if (asks) {
            if (count > 1) return notRun("it needs the user's approval, so send it alone in its own reply", OutcomeKind.NEEDS_APPROVAL_ALONE, failed = false)
            val shot = (screens.lastOrNull() as? Observation.Image)?.shot
            val tier = TaskApproval.tier(causes, pkg, money)
            val request = ConfirmRequest(
                a.meta.intent, a.meta.riskReason, causes, app, shot, Focus.of(a), taskApproval = tier == TaskApproval.Tier.COVERABLE,
            )
            when (confirm(request, tier)) {
                ConfirmReply.NOT_APPROVED -> {
                    notes += "The user did not approve \"${a.meta.intent}\". $DECLINED_ACTION"
                    return Performed("not run: the user did not approve it", stopBatch = true, kind = OutcomeKind.NOT_APPROVED)
                }
                ConfirmReply.APPROVED_FOR_TASK -> task.approvedForTask += requireNotNull(pkg)
                ConfirmReply.APPROVED -> Unit
            }
        }
        // Never while Tapir's own screen is in front (an answer given there brings the run here):
        // back to the app first. An approval given there carries to the same action at the same
        // place in the same app, once it looks again ([HeldApproval]).
        if (env.device.screenAway.value) {
            if (asks) heldApproval.keep(a, pkg, causes, env.clock.nowMillis())
            awaySinceLook = true
            env.trace("step ${task.step}: not run (Tapir's screen in front); going back first")
            env.device.requestReturn()
            notes += if (asks) NOT_RUN_AWAY_APPROVED else NOT_RUN_AWAY
            return Performed("not run: Tapir's own screen was in front", stopBatch = true, userHadScreen = true, kind = OutcomeKind.TAPIR_IN_FRONT)
        }
        val done = execute(a, pkg)
        // Approved, then not run only because the user still had Tapir's panel: the retry of the
        // same step is not asked about again. Not if they drove the screen (it may have changed).
        if (asks && done.userHadScreen && !env.device.userDriving.value) {
            env.trace("confirmation: approved step not run (panel); kept for its retry")
            heldApproval.keep(a, pkg, causes, env.clock.nowMillis())
        }
        return done
    }

    /** [openPackage]: the resolved package of an [Action.OpenApp]. */
    private suspend fun execute(a: Action.Screen, openPackage: String?): Performed {
        // Read right before the touch, after any approval: the screen must still have the shape
        // the screenshot was taken in, or the fractions land somewhere else.
        val size = if (a is Action.Aimed) env.device.screenSize() ?: return gone() else null
        if (a is Action.Aimed) {
            val seen = (screens.lastOrNull() as? Observation.Image)?.screen
            if (!ScreenShape.same(seen, size!!)) return shapeChanged(seen, size)
            shapeRefusedLast = false
        }
        env.state.value = PilotState.Working(task.step, a.meta.intent)
        if (a.meta.intent != lastCardLine) {
            card?.step(a.meta.intent)
            lastCardLine = a.meta.intent
        }
        if (a is Action.Wait) return Performed("waited", executed = true, delayMillis = a.seconds * 1_000L)
        fun px(p: Point) = Coordinates.toScreen(p.x, size!!.width) to Coordinates.toScreen(p.y, size.height)
        val result = when (a) {
            is Action.Tap -> px(a.at).let { (x, y) -> env.device.tap(x, y) }
            is Action.LongPress -> px(a.at).let { (x, y) -> env.device.longPress(x, y) }
            is Action.Swipe -> {
                val (x1, y1) = px(a.from)
                val (x2, y2) = px(a.to)
                env.device.swipe(x1, y1, x2, y2, a.durationMillis)
            }
            is Action.TypeText -> env.device.typeText(a.text, a.replace)
            is Action.EditText -> env.device.editText(a.edit)
            is Action.PressEnter -> env.device.pressEnter()
            is Action.Back -> env.device.back()
            is Action.Home -> env.device.home()
            is Action.OpenApp -> openApp(requireNotNull(openPackage))
            is Action.Wait -> error("handled above")
        }
        return when (result) {
            DeviceResult.Done -> Performed("done", executed = true)
            is DeviceResult.Noted -> Performed("done: ${result.note}", executed = true)
            is DeviceResult.Failed -> Performed("failed: ${result.reason}", failed = true, stopBatch = true, kind = failedKind(result.reason))
            is DeviceResult.SecretField -> Performed("not run: ${result.reason}", failed = true, stopBatch = true, secret = true, kind = OutcomeKind.SECRET_FIELD)
            DeviceResult.UserInControl -> Performed("not run: the user has taken the screen", stopBatch = true, userHadScreen = true, kind = OutcomeKind.DEVICE_USER_IN_CONTROL)
            DeviceResult.ScreenGone -> gone()
            is DeviceResult.OpenOnPhoneScreen -> Performed("failed: $CLOSE_FAILED", failed = true, stopBatch = true, kind = OutcomeKind.CLOSE_FAILED)
        }
    }

    /**
     * open_app. An app that is open on the phone's own screen (the virtual screen cannot open it
     * without pulling the user's task over) is closed there first only if the user agrees, every
     * time; then it is opened again. Declined: not asked again in this task.
     */
    private suspend fun openApp(pkg: String): DeviceResult {
        if (pkg in closeDeclined) return DeviceResult.Failed(CLOSE_DECLINED_BEFORE)
        val first = env.device.openApp(pkg)
        if (first !is DeviceResult.OpenOnPhoneScreen) return first
        val app = ref(pkg)
        if (pkg == config.ownPackageName) return DeviceResult.Failed(CLOSE_FAILED)
        env.trace("open_app: open on the phone's screen (visible=${first.visibleNow}); asking to close it there")
        val agreed = confirm(
            ConfirmRequest("", "", setOf(ConfirmCause.CLOSE_ON_PHONE_SCREEN), app, null, null, first.visibleNow),
            TaskApproval.Tier.ALWAYS,
        ) != ConfirmReply.NOT_APPROVED
        if (!agreed) {
            closeDeclined += pkg
            env.trace("close on the phone's screen: declined")
            return DeviceResult.Failed(CLOSE_DECLINED)
        }
        when (val closed = env.device.closeOnPhoneScreen(pkg)) {
            DeviceResult.Done, is DeviceResult.Noted -> Unit
            DeviceResult.UserInControl, DeviceResult.ScreenGone -> return closed
            is DeviceResult.Failed, is DeviceResult.SecretField, is DeviceResult.OpenOnPhoneScreen -> {
                env.trace("close on the phone's screen: failed")
                env.ui.couldNotCloseOnPhoneScreen(app)
                return DeviceResult.Failed(CLOSE_FAILED)
            }
        }
        val again = env.device.openApp(pkg)
        if (again is DeviceResult.OpenOnPhoneScreen) {
            env.trace("close on the phone's screen: closed, still refused")
            env.ui.couldNotCloseOnPhoneScreen(app)
            return DeviceResult.Failed(CLOSE_FAILED)
        }
        env.trace("close on the phone's screen: closed, then open_app ${if (again == DeviceResult.Done) "done" else "not done"}")
        return again
    }

    /**
     * An aimed action not run: the screen is not the shape it had at the look ([seen]; null: not
     * known for sure). Not a failure; the rest of the batch is dropped and the run looks again.
     * The second time in a row (nothing aimed ran in between) the task pauses.
     */
    private fun shapeChanged(seen: ScreenSize?, now: ScreenSize): Performed {
        env.trace("screen shape: ${seen?.let { "${it.width}x${it.height}" } ?: "unknown"} -> ${now.width}x${now.height}")
        notes += "Not run: $SHAPE_CHANGED"
        val twice = shapeRefusedLast
        shapeRefusedLast = !twice
        return Performed(
            "not run: $SHAPE_CHANGED",
            stopBatch = true,
            kind = OutcomeKind.SCREEN_SHAPE,
            end = if (twice) RunEnd.Paused(PauseReason.ScreenTurning) else null,
        )
    }

    /**
     * A home call where there is no home screen (the virtual screen; not offered there): not run,
     * answered with the device's [reason]. Not a failure by itself (a habit, or an old task's
     * history); home again in the very next step, after that answer, counts as one.
     */
    private fun noHome(reason: String): Performed {
        notes += "Not run: $reason"
        return Performed("not run: $reason", failed = homeRefusedLast, stopBatch = true, kind = OutcomeKind.NO_HOME_SCREEN)
    }

    /**
     * A touch or typing while the device cannot say which app is in front: not run, as the app's
     * level cannot be checked. The user sees the screen as blocked by a window Tapir cannot
     * identify ([ScreenBlock.Unidentified]), the next look captures nothing until that clears,
     * and it counts as a failure, so it ends at the failure limit (a pause) if it does not clear.
     */
    private fun unknownApp(): Performed {
        if (block != ScreenBlock.Unidentified) {
            env.trace("screen blocked: Unidentified (app in front not known)")
            env.ui.screenBlocked(ScreenBlock.Unidentified)
            block = ScreenBlock.Unidentified
        }
        return notRun(UNKNOWN_APP, OutcomeKind.UNKNOWN_APP)
    }

    private fun gone() = Performed("not run: the screen is gone", end = RunEnd.Paused(PauseReason.ScreenGone), kind = OutcomeKind.SCREEN_GONE)

    /** The known ways open_app fails on the phone's own screen ([openApp]); null for any other failure. */
    private fun failedKind(reason: String): OutcomeKind? = when (reason) {
        CLOSE_DECLINED_BEFORE -> OutcomeKind.CLOSE_DECLINED_BEFORE
        CLOSE_DECLINED -> OutcomeKind.CLOSE_DECLINED
        CLOSE_FAILED -> OutcomeKind.CLOSE_FAILED
        else -> null
    }

    private fun notRun(problem: String, kind: OutcomeKind, failed: Boolean = true): Performed {
        notes += "Not run: $problem"
        return Performed("not run: $problem", failed = failed, stopBatch = true, kind = kind)
    }

    // ---- app scope --------------------------------------------------------------------------

    private sealed interface Access {
        data class Allowed(val level: AppLevel) : Access
        data class Blocked(val problem: String, val kind: OutcomeKind) : Access
    }

    private suspend fun access(app: AppRef): Access {
        val pkg = app.packageName
        return when (val level = gate.levelOf(pkg)) {
            AppLevel.FORBIDDEN -> Access.Blocked(forbidden(app), OutcomeKind.APP_FORBIDDEN)
            AppLevel.ASK_EVERY_TIME -> when (pkg) {
                in task.allowedOnce, in env.conversationApps -> Access.Allowed(AppLevel.ALLOWED)
                in task.deniedApps -> Access.Blocked(declinedApp(app), OutcomeKind.APP_DECLINED)
                else -> when (askAccess(app)) {
                    AppAccess.ONCE -> Access.Allowed(AppLevel.ALLOWED).also { task.allowedOnce += pkg }
                    AppAccess.CONVERSATION -> Access.Allowed(AppLevel.ALLOWED).also {
                        // In the task too, so a task saved and restored keeps it.
                        task.allowedOnce += pkg
                        env.conversationApps += pkg
                    }
                    AppAccess.ALWAYS -> Access.Allowed(AppLevel.ALLOWED).also { env.policy.setLevel(pkg, AppLevel.ALLOWED) }
                    AppAccess.NO -> {
                        task.deniedApps += pkg
                        Access.Blocked(declinedApp(app), OutcomeKind.APP_DECLINED)
                    }
                }
            }
            else -> Access.Allowed(level)
        }
    }

    /**
     * An app the user declined in this task: binding on the agent's own initiative, not on the
     * user's (see [SystemPrompt]: a refusal binds the agent, not the user).
     */
    private fun declinedApp(app: AppRef): String =
        "the user did not allow ${app.label} in this task; do not use it, and do not reach the same thing another way on your own. " +
            "You may offer another way with ask_user; if the user asks for another app or the website, use that."

    /**
     * Explains a forbidden app to the model; the first time, offers the user a hand-over. Firm
     * even against the user's own request (unlike an app the user declined): the setting decides.
     */
    private suspend fun forbidden(app: AppRef): String {
        val text = "${app.label} (${app.packageName}) is off limits to Tapir; do not act in it. " +
            if (app.packageName == config.ownPackageName) {
                "It is Tapir's own app, which you may never operate."
            } else {
                "It is set as not allowed in Tapir's settings: do not reach it or its service another way (a browser, another app), " +
                    "even if the user asks; tell the user it is set as not allowed in Tapir's settings, where they can change it."
            }
        if (app.packageName == config.ownPackageName || app.packageName in task.handOverOffered) return text
        task.handOverOffered += app.packageName
        env.trace("hand-over: automatic, Forbidden app")
        val back = userWait(WaitReason.HAND_OVER) { env.ui.handOver(HandOverRequest.ForbiddenApp(app)) }
        afterHandOver()
        return text + if (back == HandBack.DONE) " The user took over and has handed the screen back." else " The user declined to do it themselves."
    }

    private suspend fun askAccess(app: AppRef): AppAccess {
        // Sent before the question was put (while the model chose the step): not an answer to it.
        drainMessages()
        env.trace("app access: asked")
        val access = userWait(WaitReason.APP_ACCESS) {
            coroutineScope {
                val asked = async { env.ui.askAppAccess(app) }
                when (val r = env.inbox.race(asked)) {
                    is Inbox.Answer.Ui -> r.value
                    // The user's own words, marked as their reply: "use the browser instead" is their instruction.
                    is Inbox.Answer.Typed -> null.also { asked.cancel(); task.additions += "Asked whether Tapir may use ${app.label}, the user wrote instead: ${r.text}" }
                }
            }
        }
        env.trace("app access: ${accessLabel(access)}")
        return access ?: AppAccess.NO
    }

    /** Asks [request] ([tier]: whether the task approval is offered, for the log). */
    private suspend fun confirm(request: ConfirmRequest, tier: TaskApproval.Tier): ConfirmReply = userWait(WaitReason.CONFIRMATION) {
        // Sent before the approval was asked for: not an answer to it (a denial nobody saw).
        drainMessages()
        env.trace("confirmation: asked (${TaskApproval.causesLabel(request.causes)}; ${tier.label})")
        coroutineScope {
            val asked = async { env.ui.confirm(request) }
            when (val r = env.inbox.race(asked)) {
                is Inbox.Answer.Ui -> {
                    // The third answer only where it was offered.
                    val reply = if (r.value == ConfirmReply.APPROVED_FOR_TASK && !request.taskApproval) ConfirmReply.APPROVED else r.value
                    env.trace("confirmation: " + when (reply) {
                        ConfirmReply.APPROVED -> "approved"
                        ConfirmReply.APPROVED_FOR_TASK -> "approved for this task"
                        ConfirmReply.NOT_APPROVED -> "not approved"
                    })
                    reply
                }
                is Inbox.Answer.Typed -> ConfirmReply.NOT_APPROVED.also {
                    asked.cancel()
                    env.trace("confirmation: typed instead")
                    val what = request.description.takeIf { it.isNotBlank() }?.let { "to approve \"$it\"" } ?: "for their approval"
                    task.additions += "Asked $what, the user wrote instead: ${r.text}"
                }
            }
        }
    }

    /** Read once per task; an empty list (a failed read: Tapir itself is always on it) is not kept. */
    private suspend fun apps(): List<LaunchableApp> = apps ?: env.device.launchableApps().also { if (it.isNotEmpty()) apps = it }

    private suspend fun ref(pkg: String) = AppRef(pkg, apps().firstOrNull { it.packageName == pkg }?.label ?: pkg)

    private fun ensureCard() {
        if (card != null) return
        val title = task.title ?: titleFor(task.request).also { task.title = it }
        card = env.ui.startTask(title)
    }

    // ---- observing, the user's control, the Brain -------------------------------------------

    /** Captures the screen, after waiting for the user if they hold it. False: the screen is gone. */
    private suspend fun observe(afterStep: Int = task.step): Boolean {
        while (true) {
            awaitControlReturned()
            when (lookOnce(afterStep)) {
                Look.SEEN -> return true
                Look.GONE -> return false
                Look.USER -> Unit
            }
        }
    }

    private enum class Look { SEEN, GONE, USER }

    /** One capture, recorded. [Look.USER]: the user has the screen (nothing recorded). */
    private suspend fun lookOnce(afterStep: Int = task.step): Look {
        val before = env.device.screenSize()
        val c = env.device.capture()
        noteBlock(c)
        when (c) {
            is Capture.Frame -> record(Observation.Image(c.screenshot, afterStep, c.covered, ScreenShape.atLook(before, env.device.screenSize(), c.screenshot)))
            Capture.Secure -> record(Observation.Secure(afterStep))
            is Capture.Forbidden -> record(Observation.Forbidden(c.app, afterStep))
            Capture.Unidentified -> record(Observation.Unidentified(afterStep))
            Capture.Empty -> record(Observation.Empty(afterStep))
            Capture.ScreenGone -> return Look.GONE
            Capture.UserInControl -> {
                // The flag may lag behind the capture; look again shortly.
                if (!env.device.userInControl.value) delay(config.stepDelayMillis)
                return Look.USER
            }
        }
        return Look.SEEN
    }

    /** Tells the user once when the screen becomes blocked (or blocked by something else). */
    private fun noteBlock(c: Capture) {
        if (c == Capture.UserInControl || c == Capture.ScreenGone) return
        val now = ScreenBlock.of(c)
        if (now != null && now != block) {
            env.trace("screen blocked: ${now.javaClass.simpleName}" + if ((now as? ScreenBlock.ForbiddenApp)?.smallWindow == true) " (small window)" else "")
            env.ui.screenBlocked(now)
        } else if (now == null && block != null) {
            env.trace("screen no longer blocked")
        }
        block = now
    }

    /** A capture after a change is a new screenshot; otherwise it replaces the current one. */
    private fun record(o: Observation) {
        if (changedSinceCapture || screens.isEmpty()) {
            screens.addLast(o)
            while (screens.size > MAX_SCREENS) screens.removeFirst()
        } else {
            screens[screens.lastIndex] = o
        }
        changedSinceCapture = false
    }

    /**
     * The run loop's wait while the user has the screen. While Tapir's own screen holds the task,
     * a message ends it too (false: answer it from there first, [talkPending]). True: the screen is
     * back (the note for the model comes at the next look, [USER_HAD_TAPIR] or [USER_HAD_SCREEN]).
     */
    private suspend fun waitForControl(): Boolean {
        var back = false
        userWait(WaitReason.USER_IN_CONTROL) {
            coroutineScope {
                // Driving the screen (not just typing in Tapir's panel) drops a held approval.
                val driving = if (heldApproval.holding) launch { env.device.userDriving.first { it }; heldApproval.userDrove() } else null
                val both = combine(env.device.userInControl, env.device.screenAway) { c, a -> c to a }
                while (true) {
                    if (!env.device.userInControl.value) {
                        back = true
                        break
                    }
                    val away = env.device.screenAway.value
                    if (away) awaySinceLook = true
                    val changed = async { both.first { it != (true to away) } }
                    val message: String? = if (away) {
                        select {
                            changed.onAwait { null }
                            env.inbox.onMessage(this) { it }
                        }
                    } else {
                        changed.await()
                        null
                    }
                    changed.cancel()
                    if (message != null) {
                        task.additions += message
                        break
                    }
                }
                driving?.cancel()
            }
        }
        if (back) {
            changedSinceCapture = true
            if (!awaySinceLook) notes += USER_HAD_SCREEN
        }
        return back
    }

    /** A hand-over ended: wait for the screen to come back, unless Tapir's own screen holds it (the model answers from there first). */
    private suspend fun afterHandOver() {
        changedSinceCapture = true
        if (task.screenWorkStarted && env.device.screenAway.value) {
            talkPending = true
            return
        }
        awaitControlReturned()
    }

    /** A talk turn's model call: no look, and the clock stands still (the task is paused for the user). */
    private suspend fun talkCall(request: BrainRequest): BrainResult {
        stopTimer()
        try {
            return env.brain.call(request)
        } finally {
            startTimer()
        }
    }

    private suspend fun awaitControlReturned() {
        if (!env.device.userInControl.value) return
        userWait(WaitReason.USER_IN_CONTROL) {
            coroutineScope {
                // Driving the screen (not just typing in Tapir's panel) drops a held approval.
                val driving = if (heldApproval.holding) launch { env.device.userDriving.first { it }; heldApproval.userDrove() } else null
                env.device.userInControl.first { !it }
                driving?.cancel()
            }
        }
        changedSinceCapture = true
        notes += USER_HAD_SCREEN
    }

    /**
     * Runs [block] (a Brain call) unless the user takes the screen first or meanwhile; then the
     * call is cancelled and null returned. Before any screen work the user's control is irrelevant.
     */
    private suspend fun <T> unlessUserTakesOver(block: suspend () -> T): T? {
        if (!task.screenWorkStarted) return block()
        return coroutineScope {
            val work = async { block() }
            val watch = async { env.device.userInControl.first { it } }
            select<T?> {
                work.onAwait { watch.cancel(); it }
                watch.onAwait { work.cancel(); null }
            }
        }
    }

    private suspend fun summariseIfNeeded(prompts: PromptBuilder) {
        val profile = env.brain.profile
        val budget = profile.logBudgetChars ?: config.logBudgetChars
        val keep = profile.keepRecentLogLines ?: config.keepRecentLogLines
        if (task.log.size <= keep || task.log.sumOf { it.length + 1 } <= budget) return
        val older = task.log.take(task.log.size - keep)
        val r = unlessUserTakesOver { env.brain.call(prompts.summary(task.summary, older)) } as? BrainResult.Reply ?: return
        addUsage(r.usage)
        val text = r.answer.trim()
        if (text.isEmpty() || r.toolCalls.isNotEmpty()) return // keep everything; try again next step
        task.summary = text
        task.log.subList(0, older.size).clear()
        env.store.save(task.snapshot())
    }

    // ---- limits, time, usage ----------------------------------------------------------------

    private fun limitReached(): PauseReason? {
        env.spendGate()?.let { return PauseReason.SpendingLimit(it) }
        return when {
            config.maxSteps != null && task.stepsSinceContinue >= config.maxSteps -> PauseReason.StepLimit
            config.maxActiveMillis != null && activeMillis() >= config.maxActiveMillis -> PauseReason.TimeLimit
            task.consecutiveFailures >= config.maxConsecutiveFailures -> PauseReason.FailureLimit
            else -> env.tokenBudget()?.takeIf { task.budgetTokens >= it }?.let { PauseReason.TokenBudget }
        }
    }

    private fun drainMessages() {
        while (true) {
            task.additions += env.inbox.poll() ?: return
            talkPending = true
        }
    }

    private fun addUsage(u: TokenUsage) {
        task.usage += u
        task.budgetTokens += u.total
        env.usage.value = task.usage
        env.ui.showUsage(task.usage)
    }

    /** Time spent waiting for the user does not count against the time limit. */
    private suspend fun <T> userWait(reason: WaitReason, block: suspend () -> T): T {
        // A pause asked for before this wait is not for it.
        env.leave.value = null
        env.state.value = PilotState.WaitingForUser(reason)
        stopTimer()
        try {
            return coroutineScope {
                val waited = async { block() }
                val left = async { env.leave.filterNotNull().first() }
                select {
                    waited.onAwait { left.cancel(); it }
                    // What was waited for is withdrawn (its card or buttons go with the cancellation).
                    left.onAwait { waited.cancel(); throw LeftWhileWaiting(it) }
                }
            }
        } finally {
            startTimer()
            env.state.value = PilotState.Working(task.step, null)
        }
    }

    private fun startTimer() {
        if (segmentStart == null) segmentStart = env.clock.nowMillis()
    }

    private fun stopTimer() {
        segmentStart?.let {
            val worked = env.clock.nowMillis() - it
            task.activeMillis += worked
            task.workedMillis += worked
        }
        segmentStart = null
    }

    private fun activeMillis() = task.activeMillis + (segmentStart?.let { env.clock.nowMillis() - it } ?: 0)

    companion object {
        const val CLOSE_DECLINED = "The app is open on the phone's own screen, and the user chose not to close it there, so it cannot be " +
            "opened on the agent screen. Do not call open_app for it again; ask the user (ask_user) or finish."
        const val CLOSE_DECLINED_BEFORE = "The user already chose not to close this app on the phone's own screen in this task, so it " +
            "cannot be opened on the agent screen. Do not try again; ask the user (ask_user) or finish."
        const val CLOSE_FAILED = "The app is open on the phone's own screen and could not be closed there, so it is not open on the " +
            "agent screen. The user was told to close it from Recents; ask the user (ask_user) to tell you when they have, " +
            "then try open_app again, or finish."
        /** After a declined action: firm on the agent's own initiative, not on the user's. */
        const val DECLINED_ACTION = "Do not reach the same result another way on your own; you may offer another way with ask_user. " +
            "If the user asks for another way themselves, that is a new instruction: follow it."
        const val MAX_BATCH = 3
        const val MAX_SCREENS = 3
        private const val MAX_TITLE = 60

        const val NO_TOOL_CALL = "Your last reply contained no tool call. Every reply must call one of the tools; use reply to just answer the user."
        const val REPEATED = "You chose the same action at the same place as in the last step, and the screen has not changed since, " +
            "so it was not run. Try a different approach, or ask the user."
        const val USER_HAD_SCREEN = "The user had control of the screen and has given it back; the screen may have changed."
        const val USER_HAD_TAPIR = "The user had the phone: Tapir's own screen was open and the task was paused. Tapir has gone back " +
            "to the app; the screen may have changed."
        const val AWAY_NOTE = "Tapir's own screen is open now: the user is in Tapir's chat and the task is paused. The latest " +
            "screenshot shows the screen from before the pause, not what the phone shows now. If the user's message needs no " +
            "action on the screen, answer with reply. A screen action you choose now is not run: Tapir first goes back to the " +
            "app, takes a new screenshot and asks you again."
        const val CHOSEN_AWAY = "Your last choice was a screen action, chosen on the screenshot from before the pause while " +
            "Tapir's own screen was open, so it was not run. Tapir has gone back to the app; choose again for the new screenshot."
        const val NOT_RUN_AWAY = "Not run: Tapir's own screen was in front. Tapir is going back to the app; choose again for the new screenshot."
        const val NOT_RUN_AWAY_APPROVED = "Not run: Tapir's own screen was in front when the user approved it. Tapir is going back to " +
            "the app; if the new screenshot still shows the same thing at the same place, choose the same action again (the " +
            "approval holds for it), otherwise choose again."
        const val EMPTY_NOT_RUN = "the agent screen is empty (no app is open on it); open an app with open_app first."
        const val UNKNOWN_APP = "Tapir cannot tell which app is in front, so nothing was done. Wait a moment (wait) and look again, " +
            "or ask the user (ask_user)."
        const val SECRET_STEP = "this looks like a sign-in, password, one-time-code or payment-card step (typing into a sign-in " +
            "form, or a key of a PIN or password keypad). Tapir never does these. Do not try it another way: your next step " +
            "is hand_over, so the user can do it."
        const val SECRET_HANDED_BACK = "Tapir handed the sign-in, password or code step to the user, and they did it and handed " +
            "the screen back. Look at the new screenshot and continue from there."
        const val SECRET_HAND_OVER_DECLINED = "Tapir handed the sign-in, password or code step to the user, and they declined to " +
            "do it. Do not do it yourself; ask the user (ask_user) how to go on, or finish."
        const val SECRET_STEPS_TO_HAND_OVER = 2
        const val SHAPE_CHANGED = "the screen changed shape (it turned or was resized) after the screenshot was taken, so nothing " +
            "was run. Choose again on the new screenshot."
        const val NO_APP_LIST = "Tapir could not read the list of installed apps, so nothing was opened. Try open_app again."
        const val LEFT_WAITING = "While Tapir waited for the user, no Tapir window was open for a long time, so the task was paused " +
            "and what it waited for (a question, an approval, an app-access request, a hand-over or the user's own turn on the " +
            "screen) was withdrawn unanswered. The agent screen was closed meanwhile and has been opened again, so it may show " +
            "no app. If it is still needed, ask or hand over again."

        fun titleFor(request: String): String {
            val line = request.trim().lineSequence().first().trim()
            return if (line.length <= MAX_TITLE) line else line.take(MAX_TITLE - 1).trimEnd() + "…"
        }
    }
}

/**
 * Why a screen action ended "not run", or a known way it failed, as the log says it: fixed English
 * words only, never an app, a package or anyone's text.
 */
internal enum class OutcomeKind(val label: String) {
    /** The runner's own check: the user has the screen. */
    USER_HAS_SCREEN("the user has the screen"),
    NO_SUCH_APP("no such app"),
    SEVERAL_APPS("several apps match"),

    /** The list of installed apps came back empty (it never is: Tapir itself is on it). */
    NO_APP_LIST("no app list"),
    APP_DECLINED("app declined in this task"),
    APP_FORBIDDEN("app forbidden"),

    /** The device could not say which app is in front, so its level could not be checked. */
    UNKNOWN_APP("app in front not known"),
    SIGN_IN_STEP("sign-in step"),
    NEEDS_APPROVAL_ALONE("needs approval alone"),
    NOT_APPROVED("not approved"),
    TAPIR_IN_FRONT("Tapir's screen in front"),

    /** The device refused it: the user had the screen or Tapir's panel ([DeviceResult.UserInControl]). */
    DEVICE_USER_IN_CONTROL("device: user in control"),
    SECRET_FIELD("secret field"),
    SCREEN_GONE("screen gone"),

    /** The screen turned or was resized between the look and the touch ([ScreenShape]). */
    SCREEN_SHAPE("screen changed shape"),

    /** home where there is no home screen (the virtual screen, [Device.noHomeScreen]). */
    NO_HOME_SCREEN("no home screen"),
    CLOSE_DECLINED_BEFORE("closing on the phone's screen declined before"),
    CLOSE_DECLINED("closing on the phone's screen declined"),
    CLOSE_FAILED("closing on the phone's screen failed"),
}

/** One action's outcome for the log: "done", "not run (kind)", "failed (kind)", ... Pure. */
internal fun outcomeLabel(executed: Boolean, notRun: Boolean, failed: Boolean, ends: Boolean, kind: OutcomeKind?): String {
    val suffix = kind?.let { " (${it.label})" }.orEmpty()
    return when {
        executed -> "done"
        notRun -> "not run$suffix"
        failed -> "failed$suffix"
        ends -> "ends the run"
        else -> "no screen action"
    }
}

/** How the app-access question ended, for the log; null: the user typed a message instead. Pure. */
internal fun accessLabel(access: AppAccess?): String = when (access) {
    AppAccess.ONCE -> "once"
    AppAccess.CONVERSATION -> "conversation"
    AppAccess.ALWAYS -> "always"
    AppAccess.NO -> "no"
    null -> "typed instead"
}
