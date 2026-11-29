package app.tapir.agent.pilot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

/**
 * The agent: takes the user's messages and works on them with the step loop.
 *
 * - A message while nothing runs starts a run. If the model answers with a plain reply, that is
 *   all (no task card); otherwise the task card starts at the first screen action.
 * - A message while a task runs is queued and given to the model at the next step as an addition
 *   to the task. While a question is open, the message answers it.
 * - A message while a task is paused continues it as [continueTask] does (the limits count from
 *   zero again; an overall limit still holds it, [spendGate]), with the message as an addition.
 * - [stop] cancels the run at once (structured concurrency) and ends the task.
 *
 * All entry points are non-blocking and may be called from any thread. The work runs in [scope];
 * cancelling [scope] ends the pilot. A port that throws ends the task (reported to [onError], for
 * logs); the pilot stays usable.
 *
 * @param tokenBudget the per-task token budget, read at every step (default: [PilotConfig.tokenBudget]).
 * @param onTaskEnded called once per task when it ends (see [TaskEnd]); not for plain replies.
 * @param spendGate overall limits (e.g. daily spending), read before a task starts and before every
 *   step: a non-null answer refuses a new request ([TaskUi.refused]) or pauses the running task
 *   ([PauseReason.SpendingLimit]); Continue (or a message) runs again only once it answers null.
 * @param trace diagnostics for the log: each step's tool names (never arguments), which kind
 *   of hand-over happened (the model's hand_over or the automatic one for a Forbidden app) and,
 *   once per run, the language given to the model.
 * @param language the user's language as an English name (e.g. "Korean (South Korea)"), the one
 *   the model writes intent, questions, messages, replies and summaries in. Read when a run starts
 *   (a new request, a continue, a message to a paused task) and kept for that run; null or blank:
 *   not known, and the model follows the language of the request.
 */
class Pilot(
    brain: Brain,
    device: Device,
    private val ui: TaskUi,
    policy: AppPolicy,
    store: TaskStore,
    private val config: PilotConfig,
    scope: CoroutineScope,
    clock: Clock = Clock.SYSTEM,
    private val onError: (Throwable) -> Unit = {},
    tokenBudget: () -> Long? = { config.tokenBudget },
    private val onTaskEnded: (TaskEnd) -> Unit = {},
    private val spendGate: () -> SpendLimit? = { null },
    trace: (String) -> Unit = {},
    language: () -> String? = { null },
) {
    private val _state = MutableStateFlow<PilotState>(PilotState.Idle)

    /** What the pilot is doing now. */
    val state: StateFlow<PilotState> = _state.asStateFlow()

    private val _usage = MutableStateFlow(TokenUsage.ZERO)

    /** Tokens used by the current (or last) task. */
    val usage: StateFlow<TokenUsage> = _usage.asStateFlow()

    private val inbox = Inbox()
    private val clock = clock
    private val env = Env(brain, device, ui, policy, store, config, clock, inbox, _state, _usage, tokenBudget, spendGate, trace, language)

    /** Where the current conversation and task are kept; replaced by [switchConversation]. */
    private var store: TaskStore = store

    private sealed interface Command {
        /** Valid only for the pause it was given in ([generation] = runs started so far). */
        data class Continue(val generation: Long) : Command
        data object Stop : Command
        data object Restore : Command
        data object ClearConversation : Command
        data class Switch(val store: TaskStore) : Command
    }

    private val commands = Channel<Command>(Channel.UNLIMITED)

    @Volatile
    private var runJob: Job? = null

    /**
     * Makes [store] the place of the conversation from now on and loads it as [restore] does: its
     * context, and a task saved in it waits paused for [continueTask]. Nothing of the conversation
     * before is kept in memory. Handled in order after earlier calls (a [stop] sent before is
     * finished first); ignored while a task is still active then (the caller stops it first).
     */
    fun switchConversation(store: TaskStore) {
        commands.trySend(Command.Switch(store))
    }

    /** Runs started so far. */
    @Volatile
    private var generation = 0L

    // Owned by the worker coroutine.
    private var active: TaskRunner? = null

    /** Why [active] is paused; null while it runs. */
    private var pausedFor: PauseReason? = null
    private val conversation = mutableListOf<HistoryEntry>()

    init {
        scope.launch { work() }
    }

    /** The user wrote [text] in the chat. */
    fun send(text: String) {
        val t = text.trim()
        if (t.isNotEmpty()) inbox.send(t)
    }

    /** Continues a paused task (the user tapped "continue" or "retry"). Ignored unless paused. */
    fun continueTask() {
        if (_state.value is PilotState.Paused) commands.trySend(Command.Continue(generation))
    }

    /**
     * Pauses a task that waits for the user (any [WaitReason]) with [reason], as any pause:
     * what it waited for (a question, an approval, a hand-over, ...) is withdrawn unanswered,
     * and [continueTask] goes on from a new look (the model asks again if it still needs to).
     * Ignored unless the pilot is [PilotState.WaitingForUser]; a wait that ends before the pause
     * reaches it is not paused.
     */
    fun pauseWaiting(reason: PauseReason) {
        if (_state.value !is PilotState.WaitingForUser) return
        env.leave.value = reason
    }

    /** Stops at once: cancels any Brain call, wait or question, and ends the task. Queued messages are dropped. */
    fun stop() {
        inbox.clear()
        runJob?.cancel()
        commands.trySend(Command.Stop)
    }

    /**
     * Forgets the conversation kept for context, and any saved task. Only while no task runs, waits
     * or is paused: returns false then (the user stops the task first) and changes nothing.
     */
    fun clearConversation(): Boolean {
        val s = _state.value
        if (s is PilotState.Working || s is PilotState.WaitingForUser || s is PilotState.Paused || runJob != null) return false
        commands.trySend(Command.ClearConversation)
        return true
    }

    /**
     * Loads the conversation saved by [TaskStore] (the model's context continues after a restart)
     * and any task saved there (after the app was interrupted); that task waits paused for
     * [continueTask], with the conversation it started with.
     */
    fun restore() {
        commands.trySend(Command.Restore)
    }

    private sealed interface Input {
        data class Message(val text: String) : Input
        data class Cmd(val command: Command) : Input
    }

    private suspend fun work() {
        while (true) {
            val input = select<Input?> {
                commands.onReceive { Input.Cmd(it) }
                inbox.onMessage(this) { text -> text?.let { Input.Message(it) } }
            } ?: continue
            when (input) {
                is Input.Message -> onMessage(input.text)
                is Input.Cmd -> when (val c = input.command) {
                    is Command.Continue -> active?.takeIf { c.generation == generation }?.let {
                        it.prepareContinue()
                        drive(it)
                    }
                    Command.Stop -> active?.let { endStopped(it) }
                    Command.Restore -> if (active == null) restoreSaved()
                    is Command.Switch -> if (active == null) {
                        store = c.store
                        env.store = c.store
                        env.conversationApps.clear()
                        _usage.value = TokenUsage.ZERO
                        restoreSaved()
                    }
                    Command.ClearConversation -> if (active == null) {
                        conversation.clear()
                        env.conversationApps.clear()
                        saveConversation()
                        store.clear()
                        _usage.value = TokenUsage.ZERO
                    }
                }
            }
        }
    }

    private suspend fun onMessage(text: String) {
        val paused = active
        if (paused != null) {
            // Only a paused task is here (a running one reads its messages itself): go on exactly
            // as Continue does, with the message for the model.
            paused.addMessage(text)
            paused.prepareContinue()
            drive(paused)
            return
        }
        // A new request while an overall limit is reached: refused before any model call.
        spendGate()?.let {
            ui.refused(PauseReason.SpendingLimit(it))
            return
        }
        val runner = TaskRunner(TaskState(text, conversation.toList()).apply { startedAtMillis = clock.nowMillis() }, env)
        active = runner
        _usage.value = TokenUsage.ZERO
        drive(runner)
    }

    /** Runs [runner] until it ends, pauses or is stopped. */
    private suspend fun drive(runner: TaskRunner) {
        generation++
        pausedFor = null
        val epoch = inbox.currentEpoch()
        var end: RunEnd? = null
        try {
            coroutineScope {
                val job = launch { end = runner.run() }
                runJob = job
                if (inbox.currentEpoch() != epoch) job.cancel() // stop() came before runJob was set
                job.join()
            }
        } catch (e: CancellationException) {
            throw e // the pilot itself is being cancelled
        } catch (e: Exception) {
            onError(e)
            runner.card?.finish(success = false)
            remember(runner.task.request, HistoryEntry(HistoryEntry.Kind.TASK, "Ended by an internal error."))
            ended(runner, TaskOutcome.ERROR)
            close(PilotState.Idle)
            return
        } finally {
            runJob = null
        }
        when (val e = end) {
            null -> endStopped(runner)
            is RunEnd.Paused -> {
                store.save(runner.task.snapshot())
                pausedFor = e.reason
                _state.value = PilotState.Paused(e.reason)
                ui.paused(e.reason)
            }
            is RunEnd.Finished -> {
                remember(runner.task.request, HistoryEntry(HistoryEntry.Kind.TASK, (if (e.success) "Done. " else "Not done. ") + e.summary))
                ended(runner, if (e.success) TaskOutcome.SUCCESS else TaskOutcome.FAILED)
                close(PilotState.Finished(e.summary, e.success))
            }
            is RunEnd.Replied -> {
                remember(runner.task.request, HistoryEntry(HistoryEntry.Kind.AGENT, e.text))
                close(PilotState.Idle)
            }
        }
    }

    private suspend fun endStopped(runner: TaskRunner) {
        env.trace("task stopped by the user after ${runner.task.step} steps" + if (pausedFor != null) " (was paused)" else "")
        runner.card?.finish(success = false)
        remember(runner.task.request, HistoryEntry(HistoryEntry.Kind.TASK, "Stopped by the user after ${runner.task.step} steps."))
        // Stopped while paused: the task ended at that pause for good.
        ended(runner, if (pausedFor != null) TaskOutcome.PAUSED else TaskOutcome.STOPPED, pausedFor)
        close(PilotState.Idle)
    }

    private fun ended(runner: TaskRunner, outcome: TaskOutcome, pause: PauseReason? = null) {
        val t = runner.task
        try {
            onTaskEnded(TaskEnd(t.startedAtMillis, t.workedMillis, t.step, t.usage, outcome, pause, t.title))
        } catch (e: Exception) {
            onError(e) // a failing record never breaks the pilot
        }
    }

    private suspend fun close(state: PilotState) {
        active = null
        pausedFor = null
        store.clear()
        _state.value = state
    }

    private suspend fun restoreSaved() {
        val snapshot = store.load()
        conversation.clear()
        if (snapshot == null) {
            conversation += loadConversation().takeLast(config.historyEntries)
            return
        }
        conversation += snapshot.conversation
        saveConversation()
        val runner = TaskRunner(TaskState.from(snapshot), env)
        active = runner
        _usage.value = snapshot.usage
        pausedFor = PauseReason.Interrupted
        _state.value = PilotState.Paused(PauseReason.Interrupted)
        ui.paused(PauseReason.Interrupted)
    }

    /** A finished request leaves only its message and outcome in the conversation. */
    private suspend fun remember(request: String, outcome: HistoryEntry) {
        conversation += HistoryEntry(HistoryEntry.Kind.USER, request)
        conversation += outcome
        while (conversation.size > config.historyEntries) conversation.removeAt(0)
        saveConversation()
    }

    /** A store that fails only loses the saved context (reported to [onError]); the pilot goes on. */
    private suspend fun saveConversation() {
        try {
            store.saveConversation(conversation.toList())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onError(e)
        }
    }

    private suspend fun loadConversation(): List<HistoryEntry> = try {
        store.loadConversation()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onError(e)
        emptyList()
    }
}
