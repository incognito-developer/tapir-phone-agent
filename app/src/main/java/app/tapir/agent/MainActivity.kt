package app.tapir.agent

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.rememberCoroutineScope
import androidx.core.app.PictureInPictureModeChangedInfo
import androidx.core.util.Consumer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.tapir.agent.chat.ChatSession
import app.tapir.agent.chat.Conversations
import app.tapir.agent.chat.PauseBar
import app.tapir.agent.core.AgentNotification
import app.tapir.agent.core.ActionResult
import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.CoreState
import app.tapir.agent.core.Driver
import app.tapir.agent.core.TapirCore
import app.tapir.agent.core.VirtualScreenSurface
import app.tapir.agent.ui.agentscreen.AgentPings
import app.tapir.agent.ui.agentscreen.AgentScreenState
import app.tapir.agent.ui.chat.ChatScreen
import app.tapir.agent.ui.chat.ConfirmDialog
import app.tapir.agent.ui.chat.PauseBarView
import app.tapir.agent.ui.chat.TapirTab
import app.tapir.agent.ui.history.HistorySection
import app.tapir.agent.ui.notices.NoticesSection
import app.tapir.agent.legal.LegalLinks
import app.tapir.agent.legal.LegalPage
import app.tapir.agent.legal.OssLicences
import app.tapir.agent.legal.TextBlocks
import app.tapir.agent.ui.settings.AboutSection
import app.tapir.agent.ui.settings.AppLevelsEntry
import app.tapir.agent.ui.settings.LegalTextScreen
import app.tapir.agent.ui.settings.OssLicencesScreen
import app.tapir.agent.ui.settings.AppLevelsScreen
import app.tapir.agent.ui.settings.BrainSetup
import app.tapir.agent.ui.settings.DeleteConversationEntry
import app.tapir.agent.ui.settings.LimitsEntry
import app.tapir.agent.ui.settings.LimitsScreen
import app.tapir.agent.ui.settings.usageText
import app.tapir.agent.settings.LimitsMapping
import java.time.LocalDate
import app.tapir.agent.ui.settings.LocalModels
import app.tapir.agent.ui.settings.LoginMethodPicker
import app.tapir.agent.settings.AccessibilityConsent
import app.tapir.agent.ui.setup.AccessibilityDisclosureDialog
import app.tapir.agent.ui.setup.DataNoticeScreen
import app.tapir.agent.ui.setup.TermsConsentScreen
import app.tapir.agent.settings.TermsConsent
import app.tapir.agent.ui.setup.SettingsTab
import app.tapir.agent.ui.setup.SetupCard
import app.tapir.agent.ui.setup.SetupController
import app.tapir.agent.ui.setup.canForgetPairing
import app.tapir.agent.ui.setup.modeStatusTag
import app.tapir.agent.ui.setup.setupStepFor
import app.tapir.agent.ui.theme.TapirTheme
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private lateinit var setup: SetupController
    private val app: TapirApp get() = TapirApp.from(this)

    /** The chat is shrunk to the agent screen's PiP window (Home while a virtual screen runs). */
    private var inPip by mutableStateOf(false)
    private val exits = PipExitTracker()

    /** Tapir itself is opening an agent-screen view: leaving now must not shrink the chat to PiP. */
    private var openingAgentView = false

    /** Asked (through [expandAgentScreenIntent]) to open the full agent screen on the next resume. */
    private var openFullOnResume: String? = null

    /** Bumped when a task alert is tapped: the chat (of its conversation) comes to the front. */
    private var chatRequest by mutableStateOf(ChatRequest(0, null))

    private val pipListener = Consumer<PictureInPictureModeChangedInfo> { info ->
        inPip = info.isInPictureInPictureMode
        app.views.chatPip(inPip)
        // Dismissed (stopped first) or expanded (a resume follows): see onResume.
        exits.pipChanged(info.isInPictureInPictureMode, started = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val app = app
        setup = SetupController(this, app.core, selectMode = app::selectMode, consent = app.accessibilityConsent)
        inPip = isInPictureInPictureMode
        if (inPip) exits.pipChanged(inPip = true, started = false)
        app.views.chatPip(inPip)
        addOnPictureInPictureModeChangedListener(pipListener)
        if (savedInstanceState == null) takeRequest(intent)
        getOutOfTheWayForDirectControl(app.core)
        followPipConditions(app.core)
        setContent {
            TapirTheme {
                val termsAccepted by app.terms.accepted.collectAsState()
                val noticeAccepted by app.dataNotice.accepted.collectAsState()
                if (!termsAccepted) {
                    // Before everything else (setup, the notice, the chat): the terms of use.
                    // "Don't agree" closes the app and keeps nothing: asked again next time.
                    TermsHost(app.terms.lead, onAgree = app::acceptTerms, onDecline = { finishAndRemoveTask() })
                } else if (inPip) {
                    ChatPipContent(app.core, onGone = { leavePip() })
                } else if (!noticeAccepted) {
                    // Before anything else, once: what is sent where. Only its button gets past it.
                    DataNoticeHost(onAccept = app::acceptDataNotice)
                } else {
                    ChatHost(
                        app = app,
                        core = app.core,
                        chat = app.chat,
                        setup = setup,
                        chatRequest = chatRequest,
                        onOpenAgentScreen = {
                            if (app.core.mode.value == AgentMode.DIRECT_CONTROL) {
                                // The real screen is the agent's screen: step aside, the capsule stays.
                                moveTaskToBack(true)
                            } else {
                                openAgentScreen()
                            }
                        },
                        onOpenFullAgentScreen = {
                            if (app.core.mode.value == AgentMode.DIRECT_CONTROL) {
                                moveTaskToBack(true)
                            } else {
                                openFullAgentScreen()
                            }
                        },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeRequest(intent)
    }

    private fun takeRequest(intent: Intent?) {
        if (intent == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        when (intent.action) {
            ACTION_EXPAND_AGENT -> openFullOnResume = AgentScreenActivity.ACTION_OPEN
            ACTION_EXPAND_TAKE_OVER -> openFullOnResume = AgentScreenActivity.ACTION_TAKE_OVER
            ACTION_OPEN_CHAT -> chatRequest = ChatRequest(
                chatRequest.n + 1,
                intent.getStringExtra(EXTRA_CONVERSATION)?.takeIf(Conversations::validId),
            )
        }
    }

    /**
     * The pill and a running task card (virtual screen): the agent screen comes up as a PiP window
     * over the chat, or expands to full screen when a view is already up ([agentScreenEntry]).
     */
    private fun openAgentScreen() {
        val intent = when (agentScreenEntryNow(this)) {
            AgentScreenEntry.CHAT -> null // nothing to show; already here
            AgentScreenEntry.EXPAND, AgentScreenEntry.FULL_SCREEN -> AgentScreenActivity.intent(this)
            AgentScreenEntry.LAUNCH_INTO_PIP -> AgentPipHostActivity.intent(this)
            AgentScreenEntry.START_THEN_ENTER_PIP -> AgentScreenActivity.startInPipIntent(this)
        } ?: return
        // Our own view, not the user leaving: no auto-enter, no leave hint.
        openingAgentView = true
        updatePipParams()
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION))
    }

    /**
     * The hand-over card (virtual screen): the full agent screen, never the PiP window, whose
     * touch is off and the user has to touch the screen. When the chat itself is the PiP window it
     * is expanded first and opens the full screen from there.
     */
    private fun openFullAgentScreen() {
        if (agentScreenEntryNow(this) == AgentScreenEntry.CHAT) return // nothing to show
        openingAgentView = true
        updatePipParams()
        val intent = if (app.views.chatIsPip) expandAgentScreenIntent(this) else AgentScreenActivity.intent(this)
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION))
    }

    /**
     * Keeps the chat's PiP params (auto-enter for gesture navigation, the window's shape) in step
     * with the screen, its size (it turns with a landscape app) and the views.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun followPipConditions(core: TapirCore) {
        val size = core.surface.flatMapLatest { (it as? VirtualScreenSurface)?.screen?.size ?: flowOf(null) }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(core.state, size, app.views.view) { _, _, _ -> }.collect {
                    updatePipParams()
                    // The full agent screen came up while the chat is the PiP window (should not
                    // happen: expanding goes through the chat), or the screen ended: leave PiP.
                    if (inPip && (core.virtualScreen() == null || app.views.view.value == AgentView.FULL)) leavePip()
                }
            }
        }
    }

    private fun leavesIntoPip(): Boolean = chatLeavesIntoPip(
        virtualScreenActive = app.core.virtualScreen() != null,
        view = app.views.view.value,
        pipAllowed = pipAllowed(this),
        openingAgentView = openingAgentView,
    )

    private fun updatePipParams() {
        if (isFinishing) return
        try {
            setPictureInPictureParams(
                agentPipParams(this, app.core, autoEnter = !inPip && leavesIntoPip(), takeOver = takeOverPendingIntent(this)),
            )
        } catch (e: IllegalStateException) {
            Log.w(TAG, "picture-in-picture params not set: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Home / Recents with button navigation (auto-enter covers the gesture-navigation swipe home;
     * then the chat is already in PiP here). Not called when Tapir opens its own views: those are
     * started with NO_USER_ACTION.
     */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (isFinishing || isChangingConfigurations || isInPictureInPictureMode || !leavesIntoPip()) return
        try {
            enterPictureInPictureMode(agentPipParams(this, app.core, autoEnter = true, takeOver = takeOverPendingIntent(this)))
        } catch (e: IllegalStateException) {
            Log.w(TAG, "picture-in-picture not entered: ${e.javaClass.simpleName}")
        }
    }

    /** The screen ended (or the full screen is up) while the chat is the PiP window: the window goes. */
    private fun leavePip() {
        if (!isInPictureInPictureMode || isFinishing) return
        // A PiP window cannot be expanded from inside; finishing removes it. The conversation is
        // app-wide, so the chat comes back as it was when opened again.
        finish()
    }

    /**
     * When direct control starts working while the chat is in front (a new session, or the agent
     * starting an action), Tapir moves out of the way so the agent works on the app underneath
     * and the floating capsule takes over. Only on those transitions, so reopening Tapir during a
     * session keeps it open.
     */
    private fun getOutOfTheWayForDirectControl(core: TapirCore) {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                var last = (core.state.value as? CoreState.ScreenActive)?.takeIf { it.mode == AgentMode.DIRECT_CONTROL }
                core.state.collect { s ->
                    val now = (s as? CoreState.ScreenActive)?.takeIf { it.mode == AgentMode.DIRECT_CONTROL }
                    val started = now != null && now.driver == Driver.AGENT &&
                        (last == null || last?.surfaceId != now.surfaceId || (now.agentBusy && last?.agentBusy == false))
                    last = now
                    if (started) moveTaskToBack(true)
                }
            }
        }
        // The user went on from here while Tapir's screen held a direct-control task: step aside,
        // so the app underneath comes back (the core checks it is the one the task works in).
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                core.stepAside.collect { moveTaskToBack(true) }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        exits.started()
        // Also re-reads permissions/settings the user may have changed meanwhile.
        TapirApp.from(this).core.setUiVisible(true)
    }

    override fun onResume() {
        super.onResume()
        openingAgentView = false
        val expanded = exits.resumed(isInPictureInPictureMode)
        val asked = openFullOnResume
        openFullOnResume = null
        updatePipParams()
        // The chat's PiP window was expanded (tapped, or brought forward for the agent screen):
        // the full agent screen comes up, as from the PiP-only view.
        if ((expanded || asked != null) && app.core.virtualScreen() != null && !isInPictureInPictureMode) {
            openingAgentView = true
            updatePipParams()
            startActivity(AgentScreenActivity.intent(this, asked ?: AgentScreenActivity.ACTION_OPEN).addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION))
        }
    }

    override fun onStop() {
        exits.stopped()
        TapirApp.from(this).core.setUiVisible(false)
        super.onStop()
    }

    override fun onDestroy() {
        removeOnPictureInPictureModeChangedListener(pipListener)
        if (!isChangingConfigurations) app.views.chatPip(false)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TapirChat"
        private const val ACTION_EXPAND_AGENT = "app.tapir.agent.action.EXPAND_AGENT_SCREEN"
        private const val ACTION_EXPAND_TAKE_OVER = "app.tapir.agent.action.EXPAND_TAKE_OVER"
        private const val ACTION_OPEN_CHAT = "app.tapir.agent.action.OPEN_CHAT"
        private const val EXTRA_CONVERSATION = "app.tapir.agent.extra.CONVERSATION"

        /**
         * Expands the chat's PiP window (bringing its task forward takes it out of PiP) and opens
         * the full agent screen from there.
         */
        fun expandAgentScreenIntent(context: Context, takeOver: Boolean = false): Intent =
            Intent(context, MainActivity::class.java)
                .setAction(if (takeOver) ACTION_EXPAND_TAKE_OVER else ACTION_EXPAND_AGENT)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        /** Take over on the chat's PiP window. */
        fun takeOverPendingIntent(context: Context): PendingIntent = PendingIntent.getActivity(
            context, REQUEST_TAKE_OVER, expandAgentScreenIntent(context, takeOver = true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        private const val REQUEST_TAKE_OVER = 5

        /** Brings Tapir's screen to the front as it was (direct control's notification, the floating chat's Tapir button). */
        fun openIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        /** Opens the chat (direct control's notification). */
        fun openPendingIntent(context: Context): PendingIntent = PendingIntent.getActivity(
            context,
            REQUEST_OPEN,
            openIntent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        private const val REQUEST_OPEN = 3

        /**
         * Opens Tapir on the chat of [conversation] while it still exists, otherwise on the chat
         * (task alerts; one at a time, so one request code).
         */
        fun openChatPendingIntent(context: Context, conversation: String? = null): PendingIntent = PendingIntent.getActivity(
            context,
            REQUEST_OPEN_CHAT,
            Intent(context, MainActivity::class.java)
                .setAction(ACTION_OPEN_CHAT)
                .apply { conversation?.let { putExtra(EXTRA_CONVERSATION, it) } }
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        private const val REQUEST_OPEN_CHAT = 6
    }
}

/** The chat's PiP window: only the live agent screen, as in the PiP-only view. */
@Composable
private fun ChatPipContent(core: TapirCore, onGone: () -> Unit) {
    val state by core.state.collectAsState()
    val surface by core.surface.collectAsState()
    val screen = (surface as? VirtualScreenSurface)?.screen
    val active = (state as? CoreState.ScreenActive)?.takeIf { it.mode == AgentMode.VIRTUAL_SCREEN }
    val pings = remember { AgentPings() }
    LaunchedEffect(active == null) {
        if (active == null) onGone()
    }
    val noApp = noAppShown(core) && active != null && screen != null
    AgentPipFrame(state = active?.agentScreenState() ?: AgentScreenState.Stopped, pings = pings) {
        LiveAgentScreen(screen = screen, pings = pings, touchEnabled = false, noApp = noApp, compact = true)
    }
}

/** Binds the real state to the designed chat screen. */
@Composable
private fun ChatHost(
    app: TapirApp,
    core: TapirCore,
    chat: ChatSession,
    setup: SetupController,
    chatRequest: ChatRequest,
    onOpenAgentScreen: () -> Unit,
    onOpenFullAgentScreen: () -> Unit,
) {
    val state by core.state.collectAsState()
    val items by chat.items.collectAsState()
    val mode by core.mode.collectAsState()
    val suggestion by core.suggestion.collectAsState()
    val virtualStatus by core.statusOf(AgentMode.VIRTUAL_SCREEN).collectAsState()
    val directStatus by core.statusOf(AgentMode.DIRECT_CONTROL).collectAsState()
    val task by app.pilot.state.collectAsState()
    var tab by rememberSaveable { mutableStateOf(TapirTab.Chat) }
    // The per-app levels list, opened from its Settings entry.
    var showLevels by rememberSaveable { mutableStateOf(false) }
    // "Limits and prices", opened from its Settings entry.
    var showLimits by rememberSaveable { mutableStateOf(false) }
    // Settings > About: the licences list, and a licence or notice text opened from it.
    var showLicences by rememberSaveable { mutableStateOf(false) }
    var legalText by rememberSaveable { mutableStateOf<List<String>?>(null) } // title, asset
    val unread by app.notices.unreadCount.collectAsState()
    val scope = rememberCoroutineScope()
    val conversations by app.conversations.headers.collectAsState()
    val currentConversation by app.conversations.current.collectAsState()
    // A switch asked for while a task is in progress: the question, then the switch (null id = new).
    var askSwitch by remember { mutableStateOf<SwitchTo?>(null) }
    fun switchNow(to: SwitchTo) {
        tab = TapirTab.Chat
        app.openConversation(to.id)
    }
    fun requestSwitch(to: SwitchTo) {
        when (Conversations.switchStep(to.id, app.conversations.current.value, app.conversations.taskInProgress())) {
            Conversations.SwitchStep.SHOW_CHAT -> tab = TapirTab.Chat
            Conversations.SwitchStep.ASK -> askSwitch = to
            Conversations.SwitchStep.SWITCH -> switchNow(to)
        }
    }

    /** A task alert or inbox row: its conversation while it exists (asked first if that stops a task), else the chat. */
    suspend fun openFromNotice(conversation: String?) {
        app.conversations.awaitStarted() // opened from a notification at a cold start: the list is read first
        val c = app.conversations
        requestSwitch(SwitchTo(Conversations.noticeTarget(conversation, c.current.value, c.headers.value)))
    }
    LaunchedEffect(chatRequest) { if (chatRequest.n > 0) openFromNotice(chatRequest.conversation) }
    // A conversation to delete, asked first; the open one with a task in progress says it stops it.
    var askDelete by remember { mutableStateOf<String?>(null) }
    askDelete?.let { id ->
        val stops = id == currentConversation && app.conversations.taskInProgress()
        ConfirmDialog(
            text = stringResource(if (stops) R.string.conversation_delete_busy else R.string.conversation_delete_confirm),
            confirm = stringResource(if (stops) R.string.conversation_stop_and_delete else R.string.data_delete_confirm),
            dismiss = stringResource(R.string.setup_cancel),
            onConfirm = {
                askDelete = null
                app.deleteConversation(id)
            },
            onDismiss = { askDelete = null },
        )
    }
    askSwitch?.let { to ->
        ConfirmDialog(
            text = stringResource(if (to.id == null) R.string.switch_busy_new else R.string.switch_busy_open),
            confirm = stringResource(if (to.id == null) R.string.switch_stop_and_start else R.string.switch_stop_and_open),
            dismiss = stringResource(R.string.setup_cancel),
            onConfirm = {
                askSwitch = null
                switchNow(to)
            },
            onDismiss = { askSwitch = null },
        )
    }
    // Direct control's accessibility disclosure, over whatever is open, when asked for.
    val disclosure by app.accessibilityConsent.asking.collectAsState()
    if (disclosure != null) {
        AccessibilityDisclosureDialog(
            onAgree = {
                if (app.agreeAccessibility() == AccessibilityConsent.Then.OPEN_ACCESSIBILITY_SETTINGS) setup.openAccessibilitySettings()
            },
            onDecline = app.accessibilityConsent::decline,
        )
    }
    // Opening the inbox reads it (also what arrives while it is open).
    LaunchedEffect(tab, unread) { if (tab == TapirTab.Notifications && unread > 0) app.notices.markAllRead() }
    // Back from another section returns to the chat. Registered before the app-levels screen's
    // own handler, which therefore goes first while it is open.
    BackHandler(enabled = tab != TapirTab.Chat) { tab = TapirTab.Chat }
    val step = setupStepFor(state)
    val active = state as? CoreState.ScreenActive
    // A paused task's go-ahead sits fixed above the input; its inline buttons step aside meanwhile.
    val pauseBar = remember(state, task, items) { PauseBar.of(state, task, items) }
    ChatScreen(
        items = if (pauseBar == null) items else items.filterNot(pauseBar::hides),
        screenState = pillState(state, task),
        selectedTab = tab,
        unreadNotifications = unread,
        onOpenAgentScreen = onOpenAgentScreen,
        onSend = chat::send,
        onChoice = chat::choose,
        onTab = { tab = it },
        banner = step?.let { s -> { SetupCard(s, setup, suggestion = suggestion) } },
        // Virtual screen only: direct control's agent screen is the real one.
        taskPreview = if (mode == AgentMode.VIRTUAL_SCREEN) ({ _ -> TaskPreview(core) }) else null,
        tabContent = { t ->
            when (t) {
                TapirTab.Chat -> Unit
                TapirTab.History -> HistorySection(
                    conversations = conversations,
                    current = currentConversation,
                    onOpen = { requestSwitch(SwitchTo(it)) },
                    onDelete = { askDelete = it },
                )
                TapirTab.Notifications -> {
                    val events by app.notices.events.collectAsState()
                    NoticesSection(events, onOpen = { e -> scope.launch { openFromNotice(e.conversation) } })
                }
                TapirTab.Settings -> if (showLevels) {
                    AppLevelsHost(app, onBack = { showLevels = false })
                } else if (showLimits) {
                    LimitsHost(app, onBack = { showLimits = false })
                } else if (legalText != null) {
                    val (title, asset) = legalText!!
                    LegalTextHost(title, asset, onBack = { legalText = null })
                } else if (showLicences) {
                    LicencesHost(onOpenText = { title, asset -> legalText = listOf(title, asset) }, onBack = { showLicences = false })
                } else {
                    SettingsTab(
                        selected = mode,
                        virtualScreen = modeStatusTag(virtualStatus, inUse = active?.mode == AgentMode.VIRTUAL_SCREEN),
                        directControl = modeStatusTag(directStatus, inUse = active?.mode == AgentMode.DIRECT_CONTROL),
                        canForget = canForgetPairing(virtualStatus),
                        onSelect = app::selectMode,
                        onOpenAccessibility = setup::openAccessibilitySettings,
                        onForgetPairing = setup::forgetPairing,
                        brainSetup = { BrainSetupHost(app) },
                        loginMethod = {
                            val brain by app.brainSettings.current.collectAsState()
                            LoginMethodPicker(selected = brain.loginMethod, onSelect = app.brainSettings::setLoginMethod)
                        },
                        appLevels = {
                            val rows by app.appLevels.rows.collectAsState()
                            AppLevelsEntry(
                                summary = app.appLevels.summary(rows),
                                onOpen = {
                                    app.appLevels.refresh()
                                    showLevels = true
                                },
                            )
                        },
                        limits = {
                            val s by app.brainSettings.current.collectAsState()
                            val ledger by app.usage.ledger.collectAsState()
                            val today = LimitsMapping.state(s, ledger, LocalDate.now(), emptyList()).today
                            LimitsEntry(summary = stringResource(R.string.limits_used, usageText(today)), onOpen = { showLimits = true })
                        },
                        dataEntry = {
                            val records by app.taskRecords.count.collectAsState()
                            DeleteConversationEntry(
                                records = pluralStringResource(R.plurals.data_task_records, records, records),
                                onDelete = app::deleteConversationsAndRecords,
                            )
                        },
                        about = { AboutHost(onLicences = { showLicences = true }) },
                    )
                }
            }
        },
        onConfirm = chat::onConfirm,
        onHandOverDone = chat::onHandOverDone,
        onOpenFullAgentScreen = onOpenFullAgentScreen,
        onNewConversation = { requestSwitch(SwitchTo(null)) },
        pauseBar = pauseBar?.let { bar ->
            {
                val reason = when (val r = bar.reason) {
                    is PauseBar.Reason.Said -> r.text
                    is PauseBar.Reason.Direct -> stringResource(AgentNotification.pauseLabel(r.cause))
                }
                PauseBarView(reason, onContinue = { chat.resume(bar.offer) }, onEnd = { chat.stopTask(ChatSession.StopFrom.PAUSE_BAR) })
            }
        },
    )
}

/** A tapped task alert ([n] counts them) for [conversation], if it named one. */
internal data class ChatRequest(val n: Int, val conversation: String?)

/** The conversation to open; null id: a new one. */
private data class SwitchTo(val id: String?)

/** The model settings, with the on-device models in the "on this phone" choice. */
@Composable
private fun BrainSetupHost(app: TapirApp) {
    val c = app.brainSettings
    val state by c.state.collectAsState()
    BrainSetup(
        state = state,
        onProvider = c::selectProvider,
        onSaveKey = c::saveKey,
        onForgetKey = c::forgetKey,
        onSaveBaseUrl = c::saveBaseUrl,
        onModel = c::chooseModel,
        onReasoning = c::chooseReasoning,
        onCheck = c::check,
        local = { LocalModelsHost(app) },
        onBaseUrlChange = c::baseUrlChanged,
        onReloadModels = c::reloadModels,
    )
    // Opening the settings verifies the key again when there is no list yet (e.g. it failed offline).
    LaunchedEffect(Unit) { c.onScreenOpened() }
}

@Composable
private fun LocalModelsHost(app: TapirApp) {
    val c = app.localModels
    val state by c.state.collectAsState()
    // The system file picker: a .litertlm file has no registered type, so any file can be picked.
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(c::import) }
    LocalModels(
        state = state,
        onUse = c::use,
        onDownload = c::download,
        onCancel = c::cancel,
        onDelete = c::delete,
        onUnload = c::unload,
        onAddAddress = c::addAddress,
        onPickFile = { pick.launch(arrayOf("*/*")) },
        onReasoning = c::setReasoning,
    )
}

/** Per-task budget, overall limits with usage, and the price table (persisted with the brain settings). */
@Composable
private fun LimitsHost(app: TapirApp, onBack: () -> Unit) {
    val c = app.brainSettings
    val settings by c.current.collectAsState()
    val ledger by app.usage.ledger.collectAsState()
    val scope = rememberCoroutineScope()
    BackHandler(onBack = onBack)
    val models = app.modelCatalog.all(settings.provider).map { it.id }
    LimitsScreen(
        state = LimitsMapping.state(settings, ledger, LocalDate.now(), models),
        onTaskBudget = c::setTaskBudget,
        onLimits = { c.setLimits(LimitsMapping.limits(it)) },
        onResetUsage = { scope.launch { app.usage.reset() } },
        onSavePrice = { p ->
            val e = LimitsMapping.entry(p.modelId, p.input, p.output, p.cacheRead, p.cacheWrite)
            if (e != null) c.putPrice(e)
            e != null
        },
        onDeletePrice = c::removePrice,
        onBack = onBack,
    )
}

@Composable
private fun AppLevelsHost(app: TapirApp, onBack: () -> Unit) {
    val rows by app.appLevels.rows.collectAsState()
    val smallWindows by app.smallWindows.on.collectAsState()
    BackHandler(onBack = onBack)
    AppLevelsScreen(
        rows = rows,
        onLevel = app.appLevels::setLevel,
        onBack = onBack,
        smallWindows = smallWindows,
        onSmallWindows = app.smallWindows::set,
    )
}

/** The terms of use, with the legal addresses for the app's language (as in Settings > About). */
@Composable
private fun TermsHost(lead: TermsConsent.Lead, onAgree: () -> Unit, onDecline: () -> Unit) {
    val context = LocalContext.current
    val language = LocalConfiguration.current.locales[0].language
    TermsConsentScreen(
        lead = lead,
        termsAddress = LegalLinks.address(LegalPage.TERMS, language),
        privacyAddress = LegalLinks.address(LegalPage.PRIVACY_POLICY, language),
        onOpenAddress = { openWebAddress(context, it) },
        onAgree = onAgree,
        onDecline = onDecline,
    )
}

/** The first-run notice, with the legal addresses for the app's language. */
@Composable
private fun DataNoticeHost(onAccept: () -> Unit) {
    val context = LocalContext.current
    val language = LocalConfiguration.current.locales[0].language
    DataNoticeScreen(
        termsAddress = LegalLinks.address(LegalPage.TERMS, language),
        privacyAddress = LegalLinks.address(LegalPage.PRIVACY_POLICY, language),
        onOpenAddress = { openWebAddress(context, it) },
        onAccept = onAccept,
    )
}

/** Settings > About, with the addresses for the app's language. */
@Composable
private fun AboutHost(onLicences: () -> Unit) {
    val context = LocalContext.current
    val language = LocalConfiguration.current.locales[0].language
    AboutSection(
        privacyAddress = LegalLinks.address(LegalPage.PRIVACY_POLICY, language),
        termsAddress = LegalLinks.address(LegalPage.TERMS, language),
        version = stringResource(R.string.about_version_value, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
        onLicences = onLicences,
        onOpenAddress = { openWebAddress(context, it) },
    )
}

/** Opens a legal page in the browser; says so when no app can. */
internal fun openWebAddress(context: Context, address: String) {
    if (!LegalLinks.open(context, address)) Toast.makeText(context, R.string.about_no_browser, Toast.LENGTH_SHORT).show()
}

/** The open-source list the build put into the assets, read off the main thread. */
@Composable
private fun LicencesHost(onOpenText: (String, String) -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    var components by remember { mutableStateOf<List<OssLicences.Component>?>(null) }
    LaunchedEffect(Unit) {
        components = withContext(Dispatchers.IO) {
            try {
                OssLicences.parse(context.assets.open(OssLicences.LIST_ASSET).bufferedReader().use { it.readText() })
            } catch (e: IOException) {
                Log.w("TapirLegal", "no open-source list in this build")
                emptyList()
            }
        }
    }
    BackHandler(onBack = onBack)
    OssLicencesScreen(components, onOpenText = onOpenText, onBack = onBack)
}

/** A licence or notice text from the assets, read in blocks off the main thread (a notice file is a few MB). */
@Composable
private fun LegalTextHost(title: String, asset: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val blocks = remember(asset) { mutableStateListOf<String>() }
    var done by remember(asset) { mutableStateOf(false) }
    LaunchedEffect(asset) {
        val channel = Channel<String>(capacity = 64)
        launch(Dispatchers.IO) {
            try {
                context.assets.open(asset).reader().use { r -> TextBlocks.read(r) { b -> channel.trySendBlocking(b) } }
            } catch (e: IOException) {
                Log.w("TapirLegal", "could not read a licence text")
            } finally {
                channel.close()
            }
        }
        for (b in channel) blocks += b
        done = true
    }
    BackHandler(onBack = onBack)
    LegalTextScreen(title, blocks, done, onBack)
}

/**
 * A small, slow picture of the virtual screen for the running task card: about one frame a
 * second, only while the card is on screen and the chat is started, scaled down off the main
 * thread. No second live view of the display.
 */
@Composable
private fun BoxScope.TaskPreview(core: TapirCore) {
    val surface by core.surface.collectAsState()
    val virtual = surface as? VirtualScreenSurface ?: return
    var frame by remember(virtual) { mutableStateOf<ImageBitmap?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(virtual, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                // An empty screen renders no frame: do not wait out a capture timeout for it.
                val empty = core.foregroundApp().let { it is ActionResult.Done && it.value == null }
                if (empty) frame = null
                val full = if (empty) null else core.capture()
                if (full != null) {
                    val small = withContext(Dispatchers.Default) {
                        try {
                            scaleDown(full)
                        } finally {
                            full.recycle()
                        }
                    }
                    frame = small.asImageBitmap()
                }
                delay(PREVIEW_INTERVAL_MILLIS)
            }
        }
    }
    // A turned (landscape) screen is shown whole, upright in its own shape; a portrait one fills the card's frame.
    frame?.let {
        val scale = if (it.width > it.height) ContentScale.Fit else ContentScale.Crop
        Image(it, contentDescription = null, contentScale = scale, modifier = Modifier.fillMaxSize())
    }
}

private fun scaleDown(b: Bitmap): Bitmap {
    val w = PREVIEW_WIDTH_PX
    if (b.width <= w) return b.copy(Bitmap.Config.ARGB_8888, false)
    val h = (b.height.toLong() * w / b.width).toInt().coerceAtLeast(1)
    return Bitmap.createScaledBitmap(b, w, h, true)
}

private const val PREVIEW_INTERVAL_MILLIS = 1_000L
private const val PREVIEW_WIDTH_PX = 160
