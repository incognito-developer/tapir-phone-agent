package app.tapir.agent.pilot

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// ---- tool-call builders ---------------------------------------------------------------------

private var nextCallId = 0

fun json(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is List<*> -> JsonArray(value.map(::json))
    else -> error("unsupported $value")
}

fun args(vararg pairs: Pair<String, Any?>) = JsonObject(pairs.associate { it.first to json(it.second) })

fun call(name: String, vararg args: Pair<String, Any?>) = ToolCall("c${nextCallId++}", name, args(*args))

fun tap(x: Number, y: Number, intent: String = "Tap the button", vararg extra: Pair<String, Any?>) =
    call("tap", "x" to x, "y" to y, "intent" to intent, *extra)

fun openApp(app: String, intent: String = "Open the app") = call("open_app", "app" to app, "intent" to intent)
fun typeText(text: String, intent: String = "Type the text") = call("type_text", "text" to text, "intent" to intent)
fun waitCall(seconds: Number = 2, intent: String = "Wait for the screen") = call("wait", "seconds" to seconds, "intent" to intent)
fun back(intent: String = "Go back") = call("back", "intent" to intent)
fun pressEnter(intent: String = "Search", vararg extra: Pair<String, Any?>) = call("press_enter", "intent" to intent, *extra)
fun finishCall(summary: String = "All done", success: Boolean = true) =
    call("finish", "success" to success, "summary" to summary, "rationale" to "The screen shows it", "intent" to "Finish")
fun replyCall(text: String) = call("reply", "text" to text)
fun askCall(question: String, choices: List<String> = emptyList()) =
    call("ask_user", "question" to question, "choices" to choices, "intent" to "Ask the user")
fun handOverCall(message: String = "Please log in") = call("hand_over", "message" to message, "intent" to "Let the user log in")

fun actions(vararg calls: ToolCall, usage: TokenUsage = TokenUsage(input = 100, output = 10)) =
    BrainResult.Reply("", "", calls.toList(), usage, StopReason.TOOL_USE)

fun textOnly(text: String) = BrainResult.Reply("", text, emptyList(), TokenUsage(input = 100, output = 10), StopReason.END_TURN)

// ---- request inspection ---------------------------------------------------------------------

val BrainRequest.parts: List<Part> get() = turns.single().parts
val BrainRequest.text: String get() = parts.filterIsInstance<Part.Text>().joinToString("\n") { it.text }
val BrainRequest.images: List<Screenshot> get() = parts.filterIsInstance<Part.Image>().map { it.image }

/** The parts up to and including the one that ends the stable prefix. */
val BrainRequest.stablePrefix: List<String>
    get() {
        val texts = parts.map { (it as? Part.Text)?.text ?: "<image>" }
        val end = parts.indexOfFirst { it is Part.Text && it.endsStablePrefix }
        return texts.take(end + 1)
    }

// ---- fakes ----------------------------------------------------------------------------------

class FakeBrain(override var profile: BrainProfile = BrainProfile(CoordinateConvention.PIXELS)) : Brain {
    val requests = mutableListOf<BrainRequest>()
    private val script = ArrayDeque<suspend (BrainRequest) -> BrainResult>()

    fun then(result: BrainResult) = apply { script.addLast { result } }
    fun then(block: suspend (BrainRequest) -> BrainResult) = apply { script.addLast(block) }
    fun thenActions(vararg calls: ToolCall) = then(actions(*calls))

    /** Step requests only (not summaries). */
    val steps get() = requests.filter { it.tools.isNotEmpty() }

    /** Answers the summary calls (those without tools), outside the script. */
    var summarise: (BrainRequest) -> BrainResult = { textOnly("SUMMARY of the older steps") }

    override suspend fun call(request: BrainRequest): BrainResult {
        requests += request
        if (request.tools.isEmpty()) return summarise(request)
        val next = script.removeFirstOrNull() ?: return BrainResult.Failed(BrainFailure.BAD_REQUEST, "script empty")
        return next(request)
    }
}

class FakeDevice : Device {
    val actions = mutableListOf<String>()
    var captures = 0
    var size: ScreenSize? = ScreenSize(1080, 2400)
    var foreground: String? = "com.example.maps"
    var staticFrame = false
    var nextCapture: (() -> Capture)? = null
    val results = ArrayDeque<DeviceResult>()
    var apps = listOf(
        LaunchableApp("com.example.maps", "Maps"),
        LaunchableApp("com.example.bank", "Bank"),
        LaunchableApp("com.example.chat", "Chat"),
        LaunchableApp("com.android.settings", "Settings"),
    )
    override val userInControl = MutableStateFlow(false)

    /** Follows [userInControl] unless a test sets it apart (the user only in Tapir's panel). */
    override var userDriving: StateFlow<Boolean> = userInControl

    override val screenAway = MutableStateFlow(false)
    var returnRequests = 0

    /** What a return does; by default Tapir's screen leaves and the screen is the agent's again. */
    var onReturn: () -> Unit = { comeBack() }

    override fun requestReturn() {
        returnRequests++
        onReturn()
    }

    /** Tapir's own screen comes to the front during the task: the task is held for it. */
    fun openTapir() {
        screenAway.value = true
        userInControl.value = true
    }

    /** Back in the work app, the hold released. */
    fun comeBack() {
        screenAway.value = false
        userInControl.value = false
    }

    fun frame(n: Int) = Screenshot("frame-$n".toByteArray(), "image/png", 1080, 2400)

    override suspend fun screenSize() = size
    override suspend fun capture(): Capture {
        captures++
        nextCapture?.let { return it() }
        return Capture.Frame(frame(if (staticFrame) 0 else captures))
    }

    private fun act(what: String): DeviceResult {
        actions += what
        return results.removeFirstOrNull() ?: DeviceResult.Done
    }

    override suspend fun tap(x: Float, y: Float) = act("tap ${x.toInt()},${y.toInt()}")
    override suspend fun longPress(x: Float, y: Float) = act("long ${x.toInt()},${y.toInt()}")
    override suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long) =
        act("swipe ${x1.toInt()},${y1.toInt()}->${x2.toInt()},${y2.toInt()} $durationMillis")
    override suspend fun typeText(text: String, replace: Boolean) = act(if (replace) "replace $text" else "type $text")
    override suspend fun editText(edit: TextEditRequest) = act("edit $edit")
    override suspend fun back() = act("back")
    override suspend fun pressEnter() = act("enter")
    override suspend fun home() = act("home")

    /** What [noHomeScreen] answers: non-null models Tapir's virtual screen (no home screen there). */
    var noHome: String? = null
    override fun noHomeScreen() = noHome
    override suspend fun openApp(packageName: String) = act("open $packageName").also {
        if (it == DeviceResult.Done) foreground = packageName
    }
    override suspend fun launchableApps() = apps
    override suspend fun foregroundApp() = foreground

    /** What [focusedFieldKind] answers (null: not known), and how often it was asked. */
    var fieldKind: FieldKind? = null
    var fieldKindReads = 0
    override suspend fun focusedFieldKind(): FieldKind? {
        fieldKindReads++
        return fieldKind
    }

    /** Answers for closeOnPhoneScreen, in order (then Done). */
    val closeResults = ArrayDeque<DeviceResult>()
    override suspend fun closeOnPhoneScreen(packageName: String): DeviceResult {
        actions += "close on phone $packageName"
        return closeResults.removeFirstOrNull() ?: DeviceResult.Done
    }
}

class FakeCard(val title: String) : TaskCard {
    val steps = mutableListOf<String>()
    var finished: Boolean? = null
    override fun step(text: String) {
        steps += text
    }
    override fun finish(success: Boolean) {
        finished = success
    }
}

class FakeUi : TaskUi {
    val said = mutableListOf<String>()
    val cards = mutableListOf<FakeCard>()
    val paused = mutableListOf<PauseReason>()
    val questions = mutableListOf<String>()
    val confirms = mutableListOf<ConfirmRequest>()
    val accessAsks = mutableListOf<AppRef>()
    val handOvers = mutableListOf<HandOverRequest>()
    val refusals = mutableListOf<PauseReason>()
    var lastUsage: TokenUsage? = null

    var answer: suspend (String) -> String = { "yes" }
    var approve: suspend (ConfirmRequest) -> Boolean = { true }

    /** When set, answers confirmations instead of [approve] (for the third answer). */
    var reply: (suspend (ConfirmRequest) -> ConfirmReply)? = null
    var access: suspend (AppRef) -> AppAccess = { AppAccess.ONCE }
    var handBack: suspend (HandOverRequest) -> HandBack = { HandBack.DONE }

    override fun say(text: String) {
        said += text
    }
    override fun startTask(title: String) = FakeCard(title).also { cards += it }
    override suspend fun ask(question: String, choices: List<String>): String {
        questions += question
        return answer(question)
    }
    override suspend fun confirm(request: ConfirmRequest): ConfirmReply {
        confirms += request
        reply?.let { return it(request) }
        return if (approve(request)) ConfirmReply.APPROVED else ConfirmReply.NOT_APPROVED
    }
    override suspend fun askAppAccess(app: AppRef): AppAccess {
        accessAsks += app
        return access(app)
    }
    override suspend fun handOver(request: HandOverRequest): HandBack {
        handOvers += request
        return handBack(request)
    }
    override fun paused(reason: PauseReason) {
        paused += reason
    }
    override fun showUsage(usage: TokenUsage) {
        lastUsage = usage
    }
    override fun refused(reason: PauseReason) {
        refusals += reason
    }
    val closeFailures = mutableListOf<AppRef>()
    override fun couldNotCloseOnPhoneScreen(app: AppRef) {
        closeFailures += app
    }
    val blocks = mutableListOf<ScreenBlock>()
    override fun screenBlocked(block: ScreenBlock) {
        blocks += block
    }
}

class FakePolicy : AppPolicy {
    val levels = mutableMapOf<String, AppLevel>()
    var default: AppLevel? = AppLevel.ALLOWED
    val financial = mutableSetOf<String>()
    val sensitive = mutableSetOf<String>()

    override suspend fun level(packageName: String) = levels[packageName] ?: default
    override suspend fun setLevel(packageName: String, level: AppLevel) {
        levels[packageName] = level
    }
    override suspend fun isFinancial(packageName: String) = packageName in financial
    override suspend fun isSensitive(packageName: String) = packageName in sensitive
}

class FakeStore : TaskStore {
    var saved: TaskSnapshot? = null
    var saves = 0
    var clears = 0
    override suspend fun save(snapshot: TaskSnapshot) {
        saved = snapshot
        saves++
    }
    override suspend fun load() = saved
    override suspend fun clear() {
        saved = null
        clears++
    }

    /** What [saveConversation] stored, encoded like a file would hold it; null = nothing stored. */
    var conversationText: String? = null
    override suspend fun saveConversation(entries: List<HistoryEntry>) {
        conversationText = if (entries.isEmpty()) null else SavedConversation.encode(entries)
    }
    override suspend fun loadConversation() = conversationText?.let(SavedConversation::decode).orEmpty()
}

/** A pilot wired to fakes, running on the test scheduler (virtual time). */
@OptIn(ExperimentalCoroutinesApi::class)
class Harness(
    scope: TestScope,
    config: PilotConfig = PilotConfig(ownPackageName = OWN),
    val brain: FakeBrain = FakeBrain(),
    /** Pass another harness's store to model a restart of the app on the same storage. */
    val store: FakeStore = FakeStore(),
) {
    val device = FakeDevice()
    val ui = FakeUi()
    val policy = FakePolicy()
    private val test = scope
    private val errors = mutableListOf<Throwable>()

    /**
     * Not backgroundScope: advanceUntilIdle ignores background work. A separate job on the test
     * scheduler, so the pilot's endless worker does not keep runTest waiting.
     */
    val pilotScope = CoroutineScope(
        StandardTestDispatcher(scope.testScheduler) + Job() + CoroutineExceptionHandler { _, e -> errors += e },
    )
    /** The token budget the pilot reads at every step (starts as the config's). */
    var budget: Long? = config.tokenBudget

    /** The overall limit the pilot's spend gate reports (null = none reached). */
    var spend: SpendLimit? = null

    /** What [Pilot]'s onTaskEnded reported, oldest first. */
    val ended = mutableListOf<TaskEnd>()

    /** The pilot's state at each onTaskEnded call (the app reads the open conversation then). */
    val statesAtEnd = mutableListOf<PilotState>()

    private fun stateNow(): PilotState = pilot.state.value

    /** What the pilot traced for the log, oldest first. */
    val traces = mutableListOf<String>()

    /** The user's language the pilot reads when a run starts (null: not known). */
    var language: String? = null

    val pilot = Pilot(
        brain, device, ui, policy, store, config, pilotScope, Clock { scope.testScheduler.currentTime },
        tokenBudget = { budget },
        onTaskEnded = {
            ended += it
            statesAtEnd += stateNow()
        },
        spendGate = { spend },
        trace = { traces += it },
        language = { language },
    )

    val card get() = ui.cards.single()

    /** Runs everything that can run now (virtual time included) and fails on a pilot crash. */
    fun settle() {
        test.advanceUntilIdle()
        errors.firstOrNull()?.let { throw AssertionError("pilot crashed", it) }
    }

    companion object {
        const val OWN = "app.tapir.agent"
    }
}
