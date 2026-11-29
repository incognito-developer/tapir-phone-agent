package app.tapir.agent.brain

import app.tapir.agent.core.ActionProblem
import app.tapir.agent.core.ActionResult
import app.tapir.agent.core.CoreConfig
import app.tapir.agent.core.FakeAdb
import app.tapir.agent.core.FakeEnv
import app.tapir.agent.core.FakeHand
import app.tapir.agent.core.FakePairing
import app.tapir.agent.core.FakeSessions
import app.tapir.agent.core.ItemBounds
import app.tapir.agent.core.ItemRole
import app.tapir.agent.core.PauseCause
import app.tapir.agent.core.ScreenItem
import app.tapir.agent.pilot.TextEditRequest
import app.tapir.agent.core.ScreenReading
import app.tapir.agent.core.TapirCore
import app.tapir.agent.pilot.AppAccess
import app.tapir.agent.pilot.AppLevel
import app.tapir.agent.pilot.AppPolicy
import app.tapir.agent.pilot.AppRef
import app.tapir.agent.pilot.Brain
import app.tapir.agent.pilot.BrainProfile
import app.tapir.agent.pilot.BrainRequest
import app.tapir.agent.pilot.BrainResult
import app.tapir.agent.pilot.Capture
import app.tapir.agent.pilot.Clock
import app.tapir.agent.pilot.ConfirmRequest
import app.tapir.agent.pilot.CoordinateConvention
import app.tapir.agent.pilot.DeviceResult
import app.tapir.agent.pilot.HandBack
import app.tapir.agent.pilot.HandOverRequest
import app.tapir.agent.pilot.HistoryEntry
import app.tapir.agent.pilot.LaunchableApp
import app.tapir.agent.pilot.Part
import app.tapir.agent.pilot.PauseReason
import app.tapir.agent.pilot.Pilot
import app.tapir.agent.pilot.PilotConfig
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.Screenshot
import app.tapir.agent.pilot.StopReason
import app.tapir.agent.pilot.TaskCard
import app.tapir.agent.pilot.TaskSnapshot
import app.tapir.agent.pilot.TaskStore
import app.tapir.agent.pilot.TaskUi
import app.tapir.agent.pilot.TokenUsage
import app.tapir.agent.pilot.ToolCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pilot's device on the real core with the fake hand (virtual screen, 1080 x 2340). */
@OptIn(ExperimentalCoroutinesApi::class)
class PilotDeviceTest {
    private val hand = FakeHand()
    private val adb = FakeAdb(hand)
    private lateinit var scope: CoroutineScope
    private lateinit var main: CoroutineContext

    private var limits: ImageSizing.Limits? = null
    private var black = false
    private var forbiddenApps = setOf<String>()
    private val grabs = mutableListOf<ImageSizing.Limits?>()

    /** Stands in for the Android grabber: the frame at the size it would be encoded at. */
    /** No frame ever comes (an empty display): the grab waits out the hand's timeout and fails. */
    private var noFrame: () -> Boolean = { false }

    private val frames = FrameGrabber { l ->
        grabs += l
        if (noFrame()) {
            kotlinx.coroutines.delay(3_000)
            return@FrameGrabber Grab.Problem(ActionProblem.CaptureFailed)
        }
        val (w, h) = ImageSizing.fit(1080, 2340, l)
        Grab.Frame(Screenshot(ByteArray(4), "image/jpeg", w, h), black)
    }

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        val d = StandardTestDispatcher(testScheduler)
        scope = CoroutineScope(SupervisorJob() + d)
        main = d
        try {
            body()
        } finally {
            scope.cancel()
        }
    }

    private fun TestScope.core(): TapirCore =
        TapirCore(scope, adb, hand, FakePairing(), FakeEnv(), FakeSessions(), config = CoreConfig(handAttachTimeoutMillis = 5_000, reconnectDelayMillis = 1_000))
            .also {
                it.setUiVisible(true)
                advanceUntilIdle()
            }

    private fun device(core: TapirCore, intent: () -> String? = { "Tap" }) = PilotDevice(
        core = core,
        frames = frames,
        apps = { listOf(LaunchableApp("com.example.maps", "Maps")) },
        limits = { limits },
        forbidden = { it in forbiddenApps },
        currentIntent = intent,
        scope = scope,
        main = main,
    )

    @Test
    fun theScreenOpensOnTheFirstAction() = runTest {
        val core = core()
        val device = device(core)
        runCurrent()
        assertTrue(hand.surfaces.isEmpty())
        assertNull(device.foregroundApp())
        assertTrue(hand.surfaces.isEmpty())
        assertEquals(DeviceResult.Done, device.tap(10f, 20f))
        assertEquals(1, hand.surfaces.size)
        assertEquals(listOf(10f to 20f), hand.surfaces.single().taps)
        assertEquals(DeviceResult.Done, device.longPress(30f, 40f))
        assertEquals(listOf(30f to 40f), hand.surfaces.single().longPresses)
        assertEquals(1, hand.surfaces.size)
    }

    @Test
    fun noHomeOnTheVirtualScreen() = runTest {
        val device = device(core())
        // Left out of the tools there (before any surface exists), and answered the same if called anyway.
        assertEquals("There is no home screen on Tapir's virtual screen; use open_app.", device.noHomeScreen())
        assertTrue(hand.surfaces.isEmpty())
        assertEquals(DeviceResult.Failed("There is no home screen on Tapir's virtual screen; use open_app."), device.home())
        assertEquals(0, hand.surfaces.single().homes)
    }

    @Test
    fun foregroundAppComesFromTheSurface() = runTest {
        val device = device(core())
        device.tap(1f, 1f)
        hand.surfaces.single().foreground = "com.example.maps"
        assertEquals("com.example.maps", device.foregroundApp())
    }

    @Test
    fun capturesAtTheModelsSize() = runTest {
        limits = ImageSizing.Limits(1568, 1568L * 750)
        val device = device(core())
        val c = device.capture()
        assertIs<Capture.Frame>(c)
        assertEquals(723, c.screenshot.width)
        assertEquals(1567, c.screenshot.height)
        assertEquals(listOf(limits), grabs)
        assertEquals(1080 to 2340, device.screenSize()!!.let { it.width to it.height })
    }

    @Test
    fun noFrameInAForbiddenApp() = runTest {
        forbiddenApps = setOf("com.example.bank")
        val device = device(core())
        device.tap(1f, 1f)
        hand.surfaces.single().foreground = "com.example.bank"
        // Named, not passed off as a screen the app protects.
        assertEquals(Capture.Forbidden(AppRef("com.example.bank", "com.example.bank")), device.capture())
        assertTrue(grabs.isEmpty())
    }

    @Test
    fun aFrameIsTakenInSettingsOnceTheUserAllowsItAndNotWhileForbidden() = runTest {
        val policy = AndroidAppPolicy(
            object : AppFacts {
                override val ownPackage = "app.tapir.agent"
                override fun label(packageName: String): String? = null
                override fun homePackages() = emptySet<String>()
                override fun deviceAdmins() = emptySet<String>()
            },
            MemoryLevelStore(),
        )
        val device = PilotDevice(
            core = core(),
            frames = frames,
            apps = { emptyList() },
            limits = { limits },
            forbidden = { policy.effective(it) == AppLevel.FORBIDDEN },
            currentIntent = { "Tap" },
            scope = scope,
            main = main,
        )
        device.tap(1f, 1f)
        hand.surfaces.single().foreground = "com.android.settings"
        assertEquals(Capture.Forbidden(AppRef("com.android.settings", "com.android.settings")), device.capture(), "settings start forbidden")
        assertTrue(grabs.isEmpty())
        policy.choose("com.android.settings", AppLevel.ALLOWED)
        assertIs<Capture.Frame>(device.capture())
        policy.choose("com.android.settings", AppLevel.FORBIDDEN)
        assertIs<Capture.Forbidden>(device.capture())
        assertEquals(1, grabs.size)
        hand.surfaces.single().foreground = "app.tapir.agent"
        policy.choose("app.tapir.agent", AppLevel.ALLOWED)
        assertIs<Capture.Forbidden>(device.capture(), "Tapir itself stays forbidden")
    }

    @Test
    fun aBlackFrameInAnAppIsSecureButOnAnEmptyScreenItIsEmpty() = runTest {
        black = true
        val device = device(core())
        assertEquals(Capture.Empty, device.capture())
        hand.surfaces.single().foreground = "com.example.maps"
        assertEquals(Capture.Secure, device.capture())
    }

    @Test
    fun anEmptyScreenWithNoFrameIsEmptyAfterOneShortWait() = runTest {
        noFrame = { true }
        val device = device(core())
        val start = testScheduler.currentTime
        assertEquals(Capture.Empty, device.capture())
        assertEquals(PilotDevice.EMPTY_WAIT_MILLIS, testScheduler.currentTime - start)
        assertEquals(1, grabs.size)
        assertNull(device.openProblem.value, "an empty screen is not a failure")
        assertNull(device.foregroundApp())
        assertEquals(1080 to 2340, device.screenSize()!!.let { it.width to it.height })
        assertEquals(1, hand.surfaces.size, "the screen it opened stays; nothing is reopened")
    }

    @Test
    fun aFrameOnAScreenWithNoTaskIsStillPassedOn() = runTest {
        val device = device(core())
        assertIs<Capture.Frame>(device.capture())
    }

    @Test
    fun noFrameWithAnAppInFrontIsStillAFailedCapture() = runTest {
        val device = device(core())
        device.tap(1f, 1f)
        hand.surfaces.single().foreground = "com.example.maps"
        noFrame = { true }
        assertEquals(Capture.ScreenGone, device.capture())
        assertEquals(3, grabs.size)
        assertIs<OpenProblem.Failed>(device.openProblem.value)
    }

    @Test
    fun theUserHoldingAnEmptyScreenIsNotEmpty() = runTest {
        noFrame = { true }
        val core = core()
        val device = device(core)
        device.tap(1f, 1f)
        core.takeOver()
        runCurrent()
        assertEquals(Capture.UserInControl, device.capture())
        assertTrue(grabs.isEmpty())
    }

    @Test
    fun nothingWhileTheUserHasTheScreen() = runTest {
        val core = core()
        val device = device(core)
        device.tap(1f, 1f)
        core.takeOver()
        runCurrent()
        assertTrue(device.userInControl.value)
        assertEquals(Capture.UserInControl, device.capture())
        assertEquals(DeviceResult.UserInControl, device.tap(5f, 5f))
        assertEquals(1, hand.surfaces.single().taps.size)
        core.handBack()
        runCurrent()
        assertFalse(device.userInControl.value)
        // Busy in Tapir's own panel counts too.
        hand.surfaces.single().userEngaged.value = true
        runCurrent()
        assertTrue(device.userInControl.value)
        assertTrue(grabs.isEmpty())
    }

    @Test
    fun theUsersTypingFocusInThePanelDoesNotDropAnActionTheSurfaceDecides() = runTest {
        val core = core()
        val device = device(core)
        device.tap(1f, 1f)
        val s = hand.surfaces.single()
        // The user is busy in Tapir's panel (its typing focus), not driving the screen.
        s.userEngaged.value = true
        runCurrent()
        assertTrue(device.userInControl.value)
        assertFalse(device.userDriving.value)
        // The step is handed to the surface (direct control's waits for the focus to go), not dropped.
        assertEquals(DeviceResult.Done, device.tap(5f, 5f))
        assertEquals(2, s.taps.size)
        // Driving the screen still stops it on the spot.
        core.takeOver()
        runCurrent()
        assertTrue(device.userDriving.value)
        assertEquals(DeviceResult.UserInControl, device.tap(6f, 6f))
        assertEquals(2, s.taps.size)
    }

    private fun reading(password: Boolean, hint: String? = if (password) "Password" else "Search", description: String? = null) = ActionResult.Done(
        ScreenReading(
            1, 1080, 2340, "com.example.maps",
            listOf(ScreenItem(1, ItemRole.TEXT_FIELD, null, description, hint, ItemBounds(0, 0, 100, 100), "com.example.maps", editable = true, focused = true, password = password)),
            truncated = false,
        ),
    )

    @Test
    fun neverTypesIntoAPasswordField() = runTest {
        val device = device(core())
        device.tap(1f, 1f)
        val s = hand.surfaces.single()
        s.reading = reading(password = true)
        assertEquals(DeviceResult.SecretField(PilotDevice.PASSWORD_FIELD), device.typeText("hunter2"))
        assertTrue(s.texts.isEmpty())
        s.reading = reading(password = false)
        assertEquals(DeviceResult.Done, device.typeText("서울역"))
        assertEquals(listOf("서울역"), s.texts)
    }

    @Test
    fun aFieldThatCouldNotBeCheckedIsNotTypedInto() = runTest {
        val device = device(core())
        device.tap(1f, 1f)
        val s = hand.surfaces.single()
        for (p in listOf(ActionProblem.ScreenReadingBusy, ActionProblem.ScreenReadingUnavailable, ActionProblem.Failed, ActionProblem.NotAvailable)) {
            s.reading = ActionResult.NotDone(p)
            assertEquals(DeviceResult.Failed(PilotDevice.FIELD_NOT_CHECKED), device.typeText("abc"), "$p")
            assertEquals(DeviceResult.Failed(PilotDevice.FIELD_NOT_CHECKED), device.typeText("", replace = true), "$p")
            assertEquals(DeviceResult.Failed(PilotDevice.FIELD_NOT_CHECKED), device.editText(TextEditRequest.Delete(1)), "$p")
        }
        // A screen Tapir may not read says so (the surface's own reason), and is not typed into either.
        s.reading = ActionResult.NotDone(ActionProblem.UnknownScreen)
        assertEquals(DeviceMapping.result(ActionProblem.UnknownScreen), device.typeText("abc"))
        s.reading = ActionResult.NotDone(ActionProblem.ProtectedScreen(app.tapir.agent.core.ProtectedArea.SETTINGS))
        assertEquals(DeviceMapping.result(ActionProblem.ProtectedScreen(app.tapir.agent.core.ProtectedArea.SETTINGS)), device.typeText("abc"))
        assertTrue(s.texts.isEmpty())
        assertTrue(s.edits.isEmpty())
        // Enter writes nothing: the surface decides.
        s.reading = ActionResult.NotDone(ActionProblem.ScreenReadingBusy)
        assertEquals(DeviceResult.Done, device.pressEnter())
    }

    @Test
    fun anAppInFrontThatCannotBeLookedUpIsNotCaptured() = runTest {
        val device = device(core())
        device.tap(1f, 1f)
        val s = hand.surfaces.single()
        s.foreground = "com.example.maps"
        s.foregroundAnswer = { ActionResult.NotDone(ActionProblem.Failed) }
        val reads = s.foregroundReads
        assertEquals(Capture.Unidentified, device.capture())
        assertTrue(grabs.isEmpty(), "no frame for the model")
        assertEquals(PilotDevice.FOREGROUND_TRIES, s.foregroundReads - reads, "looked again briefly first")
        assertNull(device.foregroundApp(), "unknown: :pilot refuses touches and typing")
        // A failure that passes within the retries is not one.
        var failures = 1
        s.foregroundAnswer = { if (failures-- > 0) ActionResult.NotDone(ActionProblem.ScreenReadingBusy) else ActionResult.Done("com.example.maps") }
        assertIs<Capture.Frame>(device.capture())
        // A lost screen is still that.
        s.foregroundAnswer = { ActionResult.NotDone(ActionProblem.ScreenGone) }
        assertEquals(Capture.ScreenGone, device.capture())
    }

    @Test
    fun neverTypesIntoAFieldWhoseLabelNamesAPasswordCodeOrCard() = runTest {
        val device = device(core())
        device.tap(1f, 1f)
        val s = hand.surfaces.single()
        for ((hint, desc) in listOf("Password" to null, "인증번호 6자리" to null, null to "Enter your PIN", "Card number" to null)) {
            s.reading = reading(password = false, hint = hint, description = desc)
            assertEquals(DeviceResult.SecretField(PilotDevice.SECRET_FIELD), device.typeText("x"))
            assertEquals(DeviceResult.SecretField(PilotDevice.SECRET_FIELD), device.editText(TextEditRequest.Delete(1)))
        }
        assertTrue(s.texts.isEmpty())
        // Enter keeps its own check (the password flag only): it is not typing a value.
        s.reading = reading(password = false, hint = "Password")
        assertEquals(DeviceResult.Done, device.pressEnter())
        // An e-mail or search field is typed into.
        s.reading = reading(password = false, hint = "Email or phone")
        assertEquals(DeviceResult.Done, device.typeText("me@example.com"))
        assertEquals(listOf("me@example.com"), s.texts)
    }

    @Test
    fun aFieldsLabelIsJudgedOnItsHintAndDescriptionOnly() {
        fun item(text: String?, desc: String?, hint: String?) =
            ScreenItem(1, ItemRole.TEXT_FIELD, text, desc, hint, ItemBounds(0, 0, 1, 1), "p", editable = true, focused = true)
        assertTrue(SecretFields.looksSecret(item(null, null, "Password")))
        assertTrue(SecretFields.looksSecret(item(null, "보안코드", null)))
        assertTrue(SecretFields.looksSecret(item(null, null, "One-time code")))
        // The field's content is not its label; sign-in wording alone is not a value.
        assertFalse(SecretFields.looksSecret(item("my password is long", null, "Notes")))
        assertFalse(SecretFields.looksSecret(item(null, null, "Sign in with your e-mail")))
        assertFalse(SecretFields.looksSecret(item(null, null, null)))
    }

    @Test
    fun aFieldsKindComesFromItsInputTypeThenItsOwnSearchLabel() {
        fun item(input: app.tapir.agent.core.FieldInput?, hint: String? = null, desc: String? = null, text: String? = null) =
            ScreenItem(1, ItemRole.TEXT_FIELD, text, desc, hint, ItemBounds(0, 0, 1, 1), "p", editable = true, focused = true, input = input)
        assertEquals(app.tapir.agent.pilot.FieldKind.ADDRESS, FieldKinds.of(item(app.tapir.agent.core.FieldInput.ADDRESS)))
        assertEquals(app.tapir.agent.pilot.FieldKind.EMAIL, FieldKinds.of(item(app.tapir.agent.core.FieldInput.EMAIL, hint = "Search")))
        assertEquals(app.tapir.agent.pilot.FieldKind.SEARCH, FieldKinds.of(item(null, desc = "Google 검색")))
        assertEquals(app.tapir.agent.pilot.FieldKind.SEARCH, FieldKinds.of(item(app.tapir.agent.core.FieldInput.OTHER, hint = "Search Maps")))
        // Not a search field: sign-in, e-mail, ID or secret wording, or an '@', in its label; its content is no label.
        for (label in listOf("Search by e-mail", "Sign in or search", "검색할 아이디", "Search PIN", "search@site")) {
            assertEquals(app.tapir.agent.pilot.FieldKind.OTHER, FieldKinds.of(item(app.tapir.agent.core.FieldInput.OTHER, hint = label)), label)
            assertNull(FieldKinds.of(item(null, hint = label)), label)
        }
        assertNull(FieldKinds.of(item(null, hint = "Name", text = "search")))
    }

    @Test
    fun problemsBecomeShortSentences() {
        assertEquals(DeviceResult.ScreenGone, DeviceMapping.result(ActionProblem.ScreenGone))
        assertEquals(DeviceResult.UserInControl, DeviceMapping.result(ActionProblem.UserInControl))
        assertEquals(DeviceResult.UserInControl, DeviceMapping.result(ActionProblem.Paused(PauseCause.YOUR_TOUCH)))
        val locked = DeviceMapping.result(ActionProblem.Paused(PauseCause.LOCKED))
        assertEquals(DeviceResult.Failed("The phone is locked. Ask the user to unlock it."), locked)
        val r = DeviceMapping.result(ActionProblem.NothingThere) as DeviceResult.Failed
        assertTrue(r.reason.endsWith(".") && r.reason.length < 120)
    }

    // ---- the pilot on this device ------------------------------------------------------------

    private class ScriptBrain(override val profile: BrainProfile, private val replies: ArrayDeque<List<ToolCall>>) : Brain {
        val images = mutableListOf<Screenshot>()
        val requests = mutableListOf<String>()
        override suspend fun call(request: BrainRequest): BrainResult {
            request.turns.flatMap { it.parts }.filterIsInstance<Part.Image>().forEach { images += it.image }
            requests += request.turns.flatMap { it.parts }.filterIsInstance<Part.Text>().joinToString("\n") { it.text }
            val calls = replies.removeFirstOrNull() ?: return BrainResult.Reply("", "done", emptyList(), TokenUsage(1, 1), StopReason.END_TURN)
            return BrainResult.Reply("", "", calls, TokenUsage(1, 1), StopReason.TOOL_USE)
        }
    }

    private object Ui : TaskUi {
        override fun say(text: String) = Unit
        override fun startTask(title: String) = object : TaskCard {
            override fun step(text: String) = Unit
            override fun finish(success: Boolean) = Unit
        }
        override suspend fun ask(question: String, choices: List<String>) = error("not asked")
        override suspend fun confirm(request: ConfirmRequest) = app.tapir.agent.pilot.ConfirmReply.APPROVED
        override suspend fun askAppAccess(app: AppRef) = AppAccess.ONCE
        override suspend fun handOver(request: HandOverRequest) = HandBack.DONE
        override fun paused(reason: PauseReason) = Unit
        override fun showUsage(usage: TokenUsage) = Unit
    }

    private object Policy : AppPolicy {
        override suspend fun level(packageName: String) = AppLevel.ALLOWED
        override suspend fun setLevel(packageName: String, level: AppLevel) = Unit
        override suspend fun isFinancial(packageName: String) = false
        override suspend fun isSensitive(packageName: String) = false
    }

    private object Store : TaskStore {
        override suspend fun save(snapshot: TaskSnapshot) = Unit
        override suspend fun load(): TaskSnapshot? = null
        override suspend fun clear() = Unit
        override suspend fun saveConversation(entries: List<HistoryEntry>) = Unit
        override suspend fun loadConversation(): List<HistoryEntry> = emptyList()
    }

    private fun call(name: String, vararg args: Pair<String, Any>) = ToolCall(
        "c$name${args.size}", name,
        JsonObject(
            args.associate { (k, v) ->
                k to when (v) {
                    is Number -> JsonPrimitive(v)
                    is Boolean -> JsonPrimitive(v)
                    else -> JsonPrimitive(v.toString())
                }
            },
        ),
    )

    @Test
    fun aTapOnAScaledScreenshotLandsOnTheSameSpotOfTheScreen() = runTest {
        limits = ImageSizing.Limits(1568, 1568L * 750)
        hand.launchShowsApp = true
        val core = core()
        lateinit var pilot: Pilot
        val device = device(core) { (pilot.state.value as? PilotState.Working)?.intent }
        // The screenshot is 723 x 1567; the button the model aims at is at screen (540, 1755).
        val ix = 540.0 * 723 / 1080
        val iy = 1755.0 * 1567 / 2340
        val brain = ScriptBrain(
            BrainProfile(CoordinateConvention.PIXELS),
            ArrayDeque(
                listOf(
                    listOf(call("open_app", "app" to "com.example.maps", "intent" to "Open Maps")),
                    listOf(call("tap", "x" to ix, "y" to iy, "intent" to "Tap Search")),
                    listOf(call("finish", "success" to true, "summary" to "Done", "rationale" to "shown", "intent" to "Finish")),
                ),
            ),
        )
        pilot = Pilot(brain, device, Ui, Policy, Store, PilotConfig(ownPackageName = "app.tapir.agent", reasoning = "step"), scope, Clock { testScheduler.currentTime })
        device.follow(pilot.state, scope)
        pilot.send("Search in Maps")
        advanceUntilIdle()
        val s = hand.surfaces.single()
        assertEquals(listOf("com.example.maps"), s.launched)
        assertTrue(brain.images.isNotEmpty())
        assertTrue(brain.images.all { it.width == 723 && it.height == 1567 })
        val (x, y) = s.taps.single()
        assertEquals(540f, x, 1f)
        assertEquals(1755f, y, 1f)
    }

    @Test
    fun aFirstTapOnAFreshEmptyScreenIsNotRunAndScreenshotsComeOnceAnAppIsOpen() = runTest {
        val core = core()
        lateinit var pilot: Pilot
        val device = device(core) { (pilot.state.value as? PilotState.Working)?.intent }
        noFrame = { hand.surfaces.none { it.launched.isNotEmpty() } }
        val brain = ScriptBrain(
            BrainProfile(CoordinateConvention.PIXELS),
            ArrayDeque(
                listOf(
                    listOf(call("tap", "x" to 500, "y" to 900, "intent" to "Tap Search")),
                    listOf(call("open_app", "app" to "com.example.maps", "intent" to "Open Maps")),
                    listOf(call("finish", "success" to true, "summary" to "Done", "rationale" to "shown", "intent" to "Finish")),
                ),
            ),
        )
        pilot = Pilot(brain, device, Ui, Policy, Store, PilotConfig(ownPackageName = "app.tapir.agent", reasoning = "step"), scope, Clock { testScheduler.currentTime })
        device.follow(pilot.state, scope)
        pilot.send("Search in Maps")
        advanceUntilIdle()
        val s = hand.surfaces.single()
        assertTrue(s.taps.isEmpty(), "no tap into nothing")
        assertEquals(listOf("com.example.maps"), s.launched)
        assertTrue(brain.requests[1].contains("The agent screen is empty"), brain.requests[1])
        assertTrue(brain.requests[1].contains("open an app with open_app first"))
        assertTrue(brain.images.isNotEmpty(), "screenshots once the app is open")
        assertNull(device.openProblem.value)
        assertIs<PilotState.Finished>(pilot.state.value)
    }

    @Test
    fun anAppOpenOnThePhonesScreenIsReportedSoThePilotCanAsk() = runTest {
        val device = device(core())
        device.tap(1f, 1f)
        val s = hand.surfaces.single()
        s.launchResult = ActionResult.NotDone(ActionProblem.LaunchRefused(visibleOnMain = true))
        assertEquals(DeviceResult.OpenOnPhoneScreen(visibleNow = true), device.openApp("com.example.maps"))
        assertTrue(s.closedOnMain.isEmpty(), "nothing is closed by the device on its own")
        assertEquals(DeviceResult.Done, device.closeOnPhoneScreen("com.example.maps"))
        assertEquals(listOf("com.example.maps"), s.closedOnMain)
        assertEquals(DeviceResult.Done, device.openApp("com.example.maps"))
        assertEquals(listOf("com.example.maps"), s.launched)
    }

    @Test
    fun closingOnThePhonesScreenNeverTouchesTapirAndFailuresAreFailures() = runTest {
        val device = PilotDevice(
            core = core(), frames = frames, apps = { emptyList() }, limits = { limits }, forbidden = { false },
            currentIntent = { "Open" }, scope = scope, main = main, ownPackage = "app.tapir.agent",
        )
        device.tap(1f, 1f)
        val s = hand.surfaces.single()
        assertIs<DeviceResult.Failed>(device.closeOnPhoneScreen("app.tapir.agent"))
        assertTrue(s.closedOnMain.isEmpty())
        s.closeResult = ActionResult.NotDone(ActionProblem.Failed)
        assertIs<DeviceResult.Failed>(device.closeOnPhoneScreen("com.example.maps"))
    }
}
