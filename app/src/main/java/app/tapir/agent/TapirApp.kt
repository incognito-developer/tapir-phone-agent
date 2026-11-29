package app.tapir.agent

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.widget.Toast
import app.tapir.agent.brain.AndroidAppFacts
import app.tapir.agent.brain.AndroidAppPolicy
import app.tapir.agent.brain.AndroidFrameGrabber
import app.tapir.agent.brain.AndroidKeyVault
import app.tapir.agent.brain.AndroidLocalModelAccess
import app.tapir.agent.brain.CostMeter
import app.tapir.agent.brain.LauncherApps
import app.tapir.agent.brain.LocalModelKeeper
import app.tapir.agent.brain.LocalTextGenerator
import app.tapir.agent.brain.ModelInfoCache
import app.tapir.agent.brain.OpenProblem
import app.tapir.agent.brain.PilotDevice
import app.tapir.agent.brain.PrefsBrainSettingsStore
import app.tapir.agent.brain.PrefsLevelStore
import app.tapir.agent.brain.Prices
import app.tapir.agent.brain.SelectedBrain
import app.tapir.agent.brain.SpendCheck
import app.tapir.agent.brain.UsageLedgerStore
import app.tapir.agent.brain.UserLanguage
import app.tapir.agent.brain.effectiveOffMain
import app.tapir.agent.chat.Conversations
import app.tapir.agent.chat.AndroidTargetCropper
import app.tapir.agent.chat.ConversationController
import app.tapir.agent.chat.ConversationPilot
import app.tapir.agent.chat.ConversationStore
import app.tapir.agent.chat.LegacyConversationFiles
import app.tapir.agent.chat.ChatHost
import app.tapir.agent.chat.ChatSession
import app.tapir.agent.chat.PilotControls
import app.tapir.agent.chat.ResourceChatTexts
import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.AgentScreenService
import app.tapir.agent.core.AgentWindows
import app.tapir.agent.core.BackgroundNote
import app.tapir.agent.core.FrontTracker
import app.tapir.agent.core.AndroidAdbGateway
import app.tapir.agent.core.AndroidCoreEnvironment
import app.tapir.agent.core.AndroidCoreLog
import app.tapir.agent.core.AndroidDirectGateway
import app.tapir.agent.core.AndroidHandGateway
import app.tapir.agent.core.AndroidPairingGateway
import app.tapir.agent.core.CoreConfig
import app.tapir.agent.core.CoreEvent
import app.tapir.agent.core.DirectNotification
import app.tapir.agent.core.CoreState
import app.tapir.agent.core.ModeSetting
import app.tapir.agent.core.PauseCause
import app.tapir.agent.core.PrefsModeStore
import app.tapir.agent.core.ResourceProblemTexts
import app.tapir.agent.core.ServiceSessionListener
import app.tapir.agent.core.TapirCore
import app.tapir.agent.direct.DirectConfig
import app.tapir.agent.direct.DirectControl
import app.tapir.agent.notices.NoticeKind
import app.tapir.agent.notices.NoticeStore
import app.tapir.agent.notices.TaskAlerts
import app.tapir.agent.overlay.TapirOverlayContent
import app.tapir.agent.pilot.AppLevel
import app.tapir.agent.pilot.Pilot
import app.tapir.agent.pilot.PilotConfig
import app.tapir.agent.pilot.PauseReason
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.TaskOutcome
import app.tapir.agent.records.TaskRecord
import app.tapir.agent.records.TaskRecordStore
import app.tapir.agent.settings.AccessibilityConsent
import app.tapir.agent.settings.AppLevelsController
import app.tapir.agent.settings.BrainSettingsController
import app.tapir.agent.settings.DataNoticeSetting
import app.tapir.agent.settings.PrefsVersionStore
import app.tapir.agent.settings.TermsConsent
import app.tapir.agent.settings.LocalModelsController
import app.tapir.agent.settings.PrefsFlagStore
import app.tapir.agent.settings.SmallWindowsSetting
import app.tapir.agent.ui.settings.BrainProvider
import app.tapir.agent.ui.settings.LoginMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import java.time.LocalDate

/**
 * Holds the process-wide runtime: the core, the pilot (the model-driven step loop) with its
 * brain, device and policy, the conversation and the settings. All outlive activities.
 */
class TapirApp : Application() {
    internal lateinit var core: TapirCore
        private set
    internal lateinit var chat: ChatSession
        private set
    internal lateinit var pilot: Pilot
        private set
    internal lateinit var brainSettings: BrainSettingsController
        private set
    internal lateinit var appPolicy: AndroidAppPolicy
        private set

    /**
     * The terms of use, agreed to before anything else (first launch, and the first launch of a
     * version whose terms changed); nothing goes to an AI service and no task starts or continues
     * before that.
     */
    internal lateinit var terms: TermsConsent
        private set

    /** The first-run notice; nothing goes to an AI service and no task starts before it is accepted. */
    internal lateinit var dataNotice: DataNoticeSetting
        private set

    /** Direct control's accessibility disclosure; no direct session starts before it is agreed to. */
    internal lateinit var accessibilityConsent: AccessibilityConsent
        private set

    /** Direct control: cover small windows of Forbidden apps instead of stopping (Settings › App levels). */
    internal lateinit var smallWindows: SmallWindowsSetting
        private set

    /** One record per ended task, only on this phone (see [TaskRecord]). */
    internal lateinit var taskRecords: TaskRecordStore

    /** API usage per day, for the overall limits (not cleared with the conversation and records). */
    internal lateinit var usage: UsageLedgerStore

    /** The last model lists per provider (memory only), for choosing a model id in the price table. */
    internal lateinit var modelCatalog: ModelInfoCache
        private set

    /** The conversations: which one is open, the list, switching (see [ConversationController]). */
    internal lateinit var conversations: ConversationController
        private set

    /** The in-app inbox of events that needed or deserved the user's attention. */
    internal lateinit var notices: NoticeStore
        private set
    private lateinit var alerts: TaskAlerts

    /** Tapir activities currently resumed: none means the user is elsewhere (system notifications then). */
    private var resumedActivities = 0

    /** True while a task runs or waits for the user: the foreground service stays up meanwhile. */
    internal lateinit var taskActive: StateFlow<Boolean>
        private set

    /** Which agent-screen view (full or PiP) is up; reported by the activities. */
    internal val views = AgentViewTracker()

    /** Tapir's windows and the virtual screen: closing them, and a task left waiting (see [AgentWindows]). */
    internal lateinit var windows: AgentWindows
        private set

    private lateinit var scope: CoroutineScope
    private lateinit var keeper: LocalModelKeeper
    private lateinit var launcherApps: LauncherApps

    internal val localModels: LocalModelsController by lazy {
        LocalModelsController(
            this, scope,
            localReasoning = brainSettings.current.map { it.localReasoning }.stateIn(scope, SharingStarted.Eagerly, brainSettings.current.value.localReasoning),
            setLocalReasoning = brainSettings::setLocalReasoning,
            releaseModel = { keeper.releaseNow() },
        )
    }

    /**
     * The user picked a way of working (the picker, a suggestion, the chat). Direct control is
     * chosen only once its accessibility disclosure is agreed to; until then the disclosure is
     * asked for and nothing changes.
     */
    internal fun selectMode(mode: AgentMode) {
        if (mode == AgentMode.DIRECT_CONTROL && !accessibilityConsent.request(AccessibilityConsent.Then.USE_DIRECT_CONTROL)) return
        core.userSelectedMode(mode)
    }

    /**
     * "Agree" on the accessibility disclosure: recorded, direct control re-checked, and what the
     * user was doing continues (choosing direct control happens here; opening Accessibility
     * settings needs an activity, so it is returned for the screen to do).
     */
    internal fun agreeAccessibility(): AccessibilityConsent.Then? {
        val then = accessibilityConsent.agree()
        core.refresh()
        if (then == AccessibilityConsent.Then.USE_DIRECT_CONTROL) core.userSelectedMode(AgentMode.DIRECT_CONTROL)
        return then
    }

    /** The terms' agree button: recorded; after a change of terms the key is verified again now that requests may be made. */
    internal fun acceptTerms() {
        terms.accept()
        if (dataNotice.accepted.value) brainSettings.reloadModels()
    }

    /** The first-run notice's button: recorded, and the key is verified now that requests may be made. */
    internal fun acceptDataNotice() {
        dataNotice.accept()
        brainSettings.reloadModels()
    }

    /** Nothing goes to an AI service before the terms and the first-run notice are agreed to. */
    private fun mayContactAi() = terms.accepted.value && dataNotice.accepted.value

    internal val appLevels: AppLevelsController by lazy { AppLevelsController(this, scope, appPolicy, launcherApps) }

    override fun onCreate() {
        super.onCreate()
        // Before anything can bind the service: our overlay look. Never enables the service.
        // Direct control refuses Tapir's own packages by itself; every other window follows the
        // user's level (Forbidden = not read, not touched, not launched). Fails closed until the
        // policy exists. Small passive windows of Forbidden apps are covered instead of stopping
        // the work only while the user's option is on (strict until the setting is read).
        smallWindows = SmallWindowsSetting(PrefsFlagStore(this, SmallWindowsSetting.KEY))
        terms = TermsConsent(PrefsVersionStore(this, TermsConsent.KEY))
        dataNotice = DataNoticeSetting(PrefsFlagStore(this, DataNoticeSetting.KEY))
        accessibilityConsent = AccessibilityConsent(PrefsFlagStore(this, AccessibilityConsent.KEY))
        DirectControl.configure(
            this,
            DirectConfig(
                overlay = TapirOverlayContent,
                deniedByHost = { pkg -> !::appPolicy.isInitialized || appPolicy.effective(pkg) == AppLevel.FORBIDDEN },
                coverSmallDeniedWindows = { ::smallWindows.isInitialized && smallWindows.on.value },
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        this.scope = scope
        core = TapirCore(
            scope = scope,
            adb = AndroidAdbGateway(this),
            hand = AndroidHandGateway,
            pairing = AndroidPairingGateway(this),
            env = AndroidCoreEnvironment(this),
            sessions = ServiceSessionListener(this),
            log = AndroidCoreLog,
            config = CoreConfig(alwaysUnlocked = ALWAYS_UNLOCKED_DISPLAY),
            direct = AndroidDirectGateway(scope),
            modes = ModeSetting(PrefsModeStore(this)),
            directAgreed = { accessibilityConsent.agreed.value },
        )
        val core = core
        notices = NoticeStore(File(filesDir, "records/notices.json"), scope, onProblem = { AndroidCoreLog.warn(it) })
        alerts = TaskAlerts(
            this, notices,
            inFront = { resumedActivities > 0 },
            floatingChatShown = { floatingChatShown(core.state.value) },
            // Events come from the task, which is in the open conversation (a switch stops it first).
            conversation = { if (::conversations.isInitialized) conversations.current.value else null },
        )
        registerActivityLifecycleCallbacks(ResumeCounter())
        val problems = ResourceProblemTexts(this)
        val keys = AndroidKeyVault(this)
        val catalog = ModelInfoCache()
        modelCatalog = catalog
        val costs = CostMeter()
        // Kept apart from the conversation and the task records: only "Reset usage" clears it.
        usage = UsageLedgerStore(File(filesDir, "usage/ledger.json"), scope, onProblem = { AndroidCoreLog.warn(it) })
        val usage = usage
        val localAccess = AndroidLocalModelAccess(this)
        launcherApps = LauncherApps(this)
        appPolicy = AndroidAppPolicy(AndroidAppFacts(this), PrefsLevelStore(this))

        lateinit var brain: SelectedBrain
        lateinit var device: PilotDevice
        brainSettings = BrainSettingsController(
            { getString(it) }, scope, PrefsBrainSettingsStore(this), keys, catalog,
            onChanged = { brain.invalidate() },
            mayContact = ::mayContactAi,
        )
        chat = ChatSession(
            scope = scope,
            texts = ResourceChatTexts(this, problems),
            host = object : ChatHost {
                override val events: Flow<CoreEvent> = core.events
                override suspend fun onUserRequest() = core.onUserRequest()
                override fun userSelectedMode(mode: AgentMode) = selectMode(mode)
                override val mode: AgentMode get() = core.mode.value
                override val loginMethod: LoginMethod get() = brainSettings.current.value.loginMethod
                override val userInControl: StateFlow<Boolean> get() = device.userInControl
                override fun takeOver() = core.takeOver()
                override fun handBack() = core.handBack()
                override fun returnFromTapir() = core.returnFromTapir()
                override fun openProblem(): OpenProblem? = device.openProblem.value
                override fun taskStarting() = AgentScreenService.startForTask(this@TapirApp)

                // As the notification's Stop: the virtual screen closes with the task (direct control stays).
                override fun taskStopped() = core.stopVirtualScreen()
                override fun resetCost() = costs.reset()
                override fun estimatedCostUsd(): Double? = costs.totalUsd()
                override fun noticeAccepted(): Boolean = dataNotice.accepted.value
                override fun termsAccepted(): Boolean = terms.accepted.value
            },
            log = AndroidCoreLog,
            cropper = AndroidTargetCropper,
            notices = alerts,
        )
        taskRecords = TaskRecordStore(File(filesDir, "records/tasks.jsonl"), scope, onProblem = { AndroidCoreLog.warn(it) })
        lateinit var pilot: Pilot
        val conversations = ConversationController(
            scope = scope,
            store = ConversationStore(
                root = File(filesDir, "conversations"),
                // Where the single conversation of earlier versions was kept: moved on the first start.
                legacy = LegacyConversationFiles(
                    chat = File(filesDir, "chat/conversation.json"),
                    context = File(filesDir, "pilot/conversation.json"),
                    task = File(filesDir, "pilot/task.json"),
                    records = File(filesDir, "records/tasks.jsonl"),
                ),
                onProblem = { AndroidCoreLog.warn(it) },
            ),
            chat = chat,
            pilot = object : ConversationPilot {
                override val state: StateFlow<PilotState> get() = pilot.state
                override fun stopTask() = this@TapirApp.stopTask()
                override fun switchConversation(store: app.tapir.agent.pilot.TaskStore) = pilot.switchConversation(store)
            },
        )
        this.conversations = conversations
        val running = { pilot.state.value.let { it is PilotState.Working || it is PilotState.WaitingForUser } }
        brain = SelectedBrain(
            settings = { brainSettings.current.value },
            keys = keys,
            catalog = catalog,
            localGenerator = { LocalTextGenerator(localAccess) },
            taskRunning = running,
            onThought = chat::thought,
            onUsage = { p, modelId, u ->
                val usd = Prices.estimate(p, modelId, u, brainSettings.current.value.prices)
                costs.add(usd)
                usage.add(SpendCheck.tokens(u), usd)
            },
        )
        device = PilotDevice(
            core = core,
            frames = AndroidFrameGrabber(core),
            apps = launcherApps::list,
            limits = brain::imageLimits,
            forbidden = { pkg -> appPolicy.effectiveOffMain(pkg) == AppLevel.FORBIDDEN },
            currentIntent = { (pilot.state.value as? PilotState.Working)?.intent },
            scope = scope,
            main = Dispatchers.Main.immediate,
            ownPackage = packageName,
            log = AndroidCoreLog::info,
        )
        pilot = Pilot(
            brain = brain,
            device = device,
            ui = chat,
            policy = appPolicy,
            // Replaced with each switch of conversation (between tasks).
            store = conversations.initialTaskStore(),
            // A non-null reasoning marks step calls; the brain sends the user's own choice for them.
            // No step or time limit (the owner's decision): only the token budget pauses a task.
            config = PilotConfig(ownPackageName = packageName, reasoning = STEP_REASONING_MARKER),
            scope = scope,
            onError = { e -> AndroidCoreLog.warn("task ended by an internal error: ${e.javaClass.simpleName}") },
            trace = { AndroidCoreLog.info("pilot $it") },
            // Tapir's own UI language (the phone's, unless a per-app language is set), read at each run's start.
            language = { UserLanguage.name(resources.configuration.locales[0]) },
            tokenBudget = { brainSettings.current.value.taskBudgetTokens },
            // The overall limits count API calls only: with the on-device model nothing is spent.
            spendGate = {
                val s = brainSettings.current.value
                if (s.provider == BrainProvider.Local) null else SpendCheck.blocked(usage.ledger.value, s.limits, LocalDate.now())
            },
            onTaskEnded = { end ->
                // Stopped or abandoned tasks were the user's own doing: no notice.
                when (end.outcome) {
                    TaskOutcome.SUCCESS -> NoticeKind.DONE
                    TaskOutcome.FAILED, TaskOutcome.ERROR -> NoticeKind.NOT_DONE
                    TaskOutcome.STOPPED, TaskOutcome.PAUSED -> null
                }?.let { kind -> alerts.notice(kind, end.title ?: getString(R.string.history_untitled)) }
                val (provider, cloudModel) = brain.lastUsed() ?: (brainSettings.current.value.provider to null)
                // Called before the task's state ends, so a switch (which waits for that) has not happened yet.
                val record = TaskRecord.of(
                    end,
                    provider = provider.name,
                    model = if (provider == BrainProvider.Local) localAccess.activeModelId() else cloudModel,
                    mode = if (core.mode.value == AgentMode.DIRECT_CONTROL) "direct" else "virtual",
                    costUsd = if (provider == BrainProvider.Local) null else costs.totalUsd(),
                    conversation = conversations.current.value,
                )
                taskRecords.add(record)
                conversations.taskEnded(
                    tokens = record.inputTokens + record.outputTokens + record.cacheReadTokens + record.cacheWriteTokens,
                    costUsd = record.costUsd,
                )
            },
        )
        this.pilot = pilot
        val p = pilot
        chat.attach(object : PilotControls {
            override val state = p.state
            override fun send(text: String) = p.send(text)
            override fun continueTask() = p.continueTask()
            override fun stop() = p.stop()
        })
        device.follow(pilot.state, scope)
        taskActive = pilot.state.map { it is PilotState.Working || it is PilotState.WaitingForUser }
            .stateIn(scope, SharingStarted.Eagerly, false)
        keeper = LocalModelKeeper(scope, localAccess) { brain.provider() == BrainProvider.Local }
        keeper.follow(pilot.state)
        // Answered or continued (here, in the floating chat or on the agent screen): the alert goes.
        scope.launch {
            pilot.state.collect { s ->
                when (s) {
                    is PilotState.Working -> alerts.cancelAll()
                    PilotState.Idle, is PilotState.Finished -> alerts.cancelWaiting()
                    is PilotState.WaitingForUser, is PilotState.Paused -> Unit
                }
            }
        }
        // A direct-control session with nothing in flight ends by itself after a short while.
        scope.launch { taskActive.collect(core::setAgentWorking) }
        // Only a task in progress is held when Tapir's own screen comes to the front.
        scope.launch { pilot.state.map(Conversations::taskInProgress).distinctUntilChanged().collect(core::setTaskInProgress) }
        // A task tried direct control before its disclosure was agreed to (an install that had
        // the service on before the disclosure existed): the disclosure comes up at that attempt.
        scope.launch {
            device.openProblem.collect { p ->
                if (p is OpenProblem.NotSetUp && p.mode == AgentMode.DIRECT_CONTROL) {
                    accessibilityConsent.request(AccessibilityConsent.Then.NOTHING)
                }
            }
        }
        // Switching away from the on-device model frees its memory at once.
        scope.launch {
            var last = brainSettings.current.value.provider
            brainSettings.current.collect { s ->
                if (last == BrainProvider.Local && s.provider != BrainProvider.Local) keeper.releaseNow()
                last = s.provider
            }
        }
        DirectNotification.follow(this, scope, core)
        windows = AgentWindows(
            scope = scope,
            pilot = pilot.state,
            mode = core.mode,
            screenOpen = { core.virtualScreen() != null },
            ports = object : AgentWindows.Ports {
                override fun note(note: BackgroundNote) {
                    val text = when (note) {
                        BackgroundNote.WORKING -> getString(R.string.background_working)
                        BackgroundNote.WAITING -> getString(R.string.background_waiting, AgentWindows.LEFT_WAITING_MINUTES)
                    }
                    Toast.makeText(this@TapirApp, text, Toast.LENGTH_LONG).show()
                }

                override fun closeScreen() = core.closeVirtualScreen()
                override fun pauseLeftWaiting() = pilot.pauseWaiting(PauseReason.LeftWaiting)
                override fun log(line: String) = AndroidCoreLog.info(line)
            },
        )
        // The conversation open last (kept until the user deletes it), with the model's context for
        // it and any task saved before the process ended: that waits, paused, for the user's
        // continue. The single conversation of earlier versions becomes the first one listed. From
        // then on the open conversation is saved as it changes, off the main thread.
        scope.launch { conversations.start() }
    }

    /**
     * Deletes every conversation (chats, the pilot's context, saved tasks), the task records and
     * the notifications; the usage ledger stays. False while a task runs, waits or is paused:
     * nothing is deleted then.
     */
    internal fun deleteConversationsAndRecords(): Boolean {
        if (conversations.taskInProgress()) return false
        alerts.cancelAll()
        scope.launch {
            if (!conversations.deleteAll()) return@launch
            taskRecords.clear()
            notices.clear()
        }
        return true
    }

    /**
     * Opens conversation [id] (null: a new one), stopping a task in progress first (the caller
     * asked the user). In the app's scope, so leaving the screen never cuts a switch in half.
     */
    internal fun openConversation(id: String?) {
        scope.launch { conversations.open(id) }
    }

    /**
     * Deletes conversation [id] with its task records and notifications; the open one is replaced
     * by a new empty conversation, its task stopped first (the caller asked the user).
     */
    internal fun deleteConversation(id: String) {
        scope.launch {
            conversations.delete(id)
            taskRecords.removeConversation(id)
            notices.removeConversation(id)
        }
    }

    /** Stop from a notification (or a switch of conversation the user agreed to): the task and the screen. */
    internal fun stopTask() {
        pilot.stop()
        core.stopScreen()
    }

    /**
     * Direct control's floating chat is on screen and already shows questions, approvals and
     * hand-overs; a heads-up notification would only cover the real screen the agent works on.
     * With the screen off or the phone locked nobody sees the floating chat: notify then.
     */
    private fun floatingChatShown(s: CoreState): Boolean {
        val direct = (s as? CoreState.ScreenActive)?.takeIf { it.mode == AgentMode.DIRECT_CONTROL } ?: return false
        return direct.pause != PauseCause.SCREEN_OFF && direct.pause != PauseCause.LOCKED
    }

    /** Tapir's screens in front or not (see [FrontTracker]); a direct-control task is held for it ([TapirCore.setTapirInFront]). */
    private val front = FrontTracker()

    /** Activities whose last stop came while in picture-in-picture (until they are destroyed). */
    private val stoppedInPip = mutableSetOf<Activity>()

    private inner class ResumeCounter : ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            core.setTapirInFront(front.started())
        }

        override fun onActivityStopped(activity: Activity) {
            core.setTapirInFront(front.stopped(activity.isChangingConfigurations))
            if (activity.isInPictureInPictureMode) stoppedInPip += activity else stoppedInPip -= activity
        }

        override fun onActivityResumed(activity: Activity) {
            resumedActivities++
            alerts.cancelAll() // Tapir is open: the chat shows it
        }

        override fun onActivityPaused(activity: Activity) {
            resumedActivities = (resumedActivities - 1).coerceAtLeast(0)
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            windows.activityCreated()
        }

        override fun onActivityDestroyed(activity: Activity) {
            // For the log only: a dismissed PiP window is usually stopped while still in PiP.
            val wasPip = stoppedInPip.remove(activity) || activity.isInPictureInPictureMode || activity is AgentPipActivity
            windows.activityDestroyed(activity.isChangingConfigurations, wasPip)
        }

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    }

    companion object {
        /**
         * Internal switch: VirtualScreen.Options.alwaysUnlocked (apps on the agent screen keep
         * running while the phone is locked). Unverified on devices; keep off until tested.
         */
        private const val ALWAYS_UNLOCKED_DISPLAY = false

        /** See [app.tapir.agent.brain.CloudBrain]: marks step calls; never sent to a provider. */
        private const val STEP_REASONING_MARKER = "step"


        fun from(context: Context): TapirApp = context.applicationContext as TapirApp
    }
}
