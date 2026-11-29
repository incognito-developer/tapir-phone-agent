package app.tapir.agent.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What the windows that show the virtual screen say about it: "no app" only once the hand's task
 * list (the check that makes the agent's look call the screen empty) has said so for a while; the
 * picture at once when an app is there, and whenever it is not known.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NoAppShownTest {
    private val hand = FakeHand()
    private val config = CoreConfig(
        handAttachTimeoutMillis = 5_000,
        reconnectDelayMillis = 1_000,
        contentCheckMillis = 1_000,
        contentCheckTimeoutMillis = 2_000,
        emptySettleMillis = 1_500,
        contentWatchLingerMillis = 5_000,
    )
    private var coreScope: CoroutineScope? = null
    private val logged = mutableListOf<String>()
    private val log = object : CoreLog {
        override fun info(message: String) {
            if (message.startsWith("screen: ")) logged += message
        }

        override fun warn(message: String, error: Throwable?) = Unit
    }

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        coreScope = scope
        try {
            body()
        } finally {
            scope.cancel()
        }
    }

    private fun TestScope.core(mode: AgentMode = AgentMode.VIRTUAL_SCREEN): TapirCore {
        val c = TapirCore(
            coreScope!!, FakeAdb(hand), hand, FakePairing(), FakeEnv(), FakeSessions(), log, config,
            direct = FakeDirect(), modes = ModeSetting(MemoryModeStore(mode.name)),
        )
        runCurrent()
        c.setUiVisible(true)
        advanceUntilIdle()
        return c
    }

    /** A window that shows the screen: what it shows, in order of change. */
    private class Window(val job: Job, val seen: MutableList<Boolean>)

    private fun TestScope.window(core: TapirCore): Window {
        val seen = mutableListOf<Boolean>()
        val job = coreScope!!.launch { core.noAppShown.collect { seen += it } }
        runCurrent()
        return Window(job, seen)
    }

    /** A new virtual screen with no app on it; [setup] runs before anything has read it. */
    private suspend fun TestScope.openedEmpty(core: TapirCore, setup: FakeSurface.() -> Unit = {}): FakeSurface {
        assertIs<OpenScreenResult.Opened>(core.openScreen())
        val s = hand.surfaces.last().apply { foreground = null }.apply(setup)
        runCurrent()
        return s
    }

    @Test
    fun anEmptyScreenIsSaidOnlyAfterTheSettle() = runTest {
        val core = core()
        val w = window(core)
        openedEmpty(core)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf(false), w.seen, "not before the settle")
        advanceTimeBy(600)
        runCurrent()
        assertEquals(listOf(false, true), w.seen)
        assertTrue(core.noAppShown.value)
        assertEquals(listOf("screen: empty"), logged)
        w.job.cancel()
    }

    @Test
    fun anAppGoesAtOnceAndALaunchDoesNotWaitForTheNextRead() = runTest {
        val core = core()
        val w = window(core)
        val s = openedEmpty(core)
        advanceTimeBy(2_000)
        runCurrent()
        assertTrue(core.noAppShown.value)
        val reads = s.foregroundReads
        assertTrue(core.launchApp("com.example.maps", "Maps", null).isDone)
        s.foreground = "com.example.maps"
        runCurrent()
        assertFalse(core.noAppShown.value, "gone the moment the launch worked")
        assertEquals(reads, s.foregroundReads, "without waiting for a read")
        assertEquals(listOf(false, true, false), w.seen)
        assertEquals(listOf("screen: empty", "screen: app shown"), logged)
        w.job.cancel()
    }

    @Test
    fun anAppTheReadFindsEndsThePlaceholderAtTheNextRead() = runTest {
        val core = core()
        val w = window(core)
        val s = openedEmpty(core)
        advanceTimeBy(2_000)
        runCurrent()
        assertTrue(core.noAppShown.value)
        s.foreground = "com.example.maps" // e.g. opened by the app that was there
        advanceTimeBy(1_000)
        runCurrent()
        assertFalse(core.noAppShown.value)
        w.job.cancel()
    }

    @Test
    fun noPlaceholderBetweenTwoApps() = runTest {
        val core = core()
        val w = window(core)
        val s = openedEmpty(core)
        s.foreground = "com.example.maps"
        runCurrent()
        advanceTimeBy(3_000)
        // One app closes, the next one is there a moment later: one read sees nothing in between.
        s.foreground = null
        runCurrent() // the read due now finds no task
        advanceTimeBy(500)
        s.foreground = "com.example.chat" // the next read, 500 ms on, finds it
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(false), w.seen, "never shown")
        assertTrue(logged.isEmpty())
        w.job.cancel()
    }

    @Test
    fun theAgentsOwnLooksCountAndThePollDoesNotRepeatThem() = runTest {
        val core = core()
        val w = window(core)
        val s = openedEmpty(core)
        runCurrent()
        val start = s.foregroundReads
        // The agent looks every 500 ms: the window's own read is not needed meanwhile.
        repeat(8) {
            core.foregroundApp()
            advanceTimeBy(500)
            runCurrent()
        }
        assertEquals(start + 8, s.foregroundReads, "only the agent's looks read the task list")
        assertTrue(core.noAppShown.value, "and they decide it")
        w.job.cancel()
    }

    @Test
    fun unknownShowsThePicture() = runTest {
        val core = core()
        val w = window(core)
        val s = openedEmpty(core)
        advanceTimeBy(2_000)
        runCurrent()
        assertTrue(core.noAppShown.value)
        // The read fails: not known, the picture.
        s.foregroundAnswer = { ActionResult.NotDone(ActionProblem.Failed) }
        advanceTimeBy(1_000)
        runCurrent()
        assertFalse(core.noAppShown.value)
        // The hand answers again, empty: the settle starts over.
        s.foregroundAnswer = null
        advanceTimeBy(1_000)
        runCurrent()
        assertFalse(core.noAppShown.value)
        advanceTimeBy(1_500)
        runCurrent()
        assertTrue(core.noAppShown.value)
        // The hand does not answer at all: the next read starts within a second; after its time
        // limit (2 s), the picture.
        s.foregroundAnswer = { awaitCancellation() }
        advanceTimeBy(1_500)
        runCurrent()
        assertTrue(core.noAppShown.value, "a read still waiting changes nothing")
        advanceTimeBy(1_500)
        runCurrent()
        assertFalse(core.noAppShown.value)
        w.job.cancel()
    }

    @Test
    fun aNewScreenStartsUnknownAndNoScreenIsNoPlaceholder() = runTest {
        val core = core()
        val w = window(core)
        val s = openedEmpty(core) { foregroundAnswer = { awaitCancellation() } } // the new display does not answer yet
        advanceTimeBy(1_900)
        runCurrent()
        assertFalse(core.noAppShown.value, "just created, not known yet")
        s.foregroundAnswer = null
        advanceTimeBy(3_000)
        runCurrent()
        assertTrue(core.noAppShown.value)
        core.stopScreen()
        runCurrent()
        assertFalse(core.noAppShown.value, "no screen, no placeholder")
        val reads = s.foregroundReads
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(reads, s.foregroundReads, "nothing is read without a virtual screen")
        w.job.cancel()
    }

    @Test
    fun nothingIsReadWithoutAWindowAndAHandOverBetweenWindowsKeepsIt() = runTest {
        val core = core()
        val s = openedEmpty(core)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(0, s.foregroundReads, "no window shows the screen: nothing is read for it")
        val pip = window(core)
        advanceTimeBy(2_000)
        runCurrent()
        assertTrue(core.noAppShown.value)
        // The PiP window goes and the full screen comes a moment later: still said, no restart.
        pip.job.cancel()
        advanceTimeBy(300)
        val full = window(core)
        assertEquals(listOf(true), full.seen)
        assertEquals(listOf("screen: empty"), logged)
        full.job.cancel()
        runCurrent()
        // All windows gone: reads stop after the linger.
        advanceTimeBy(6_000)
        runCurrent()
        val reads = s.foregroundReads
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(reads, s.foregroundReads)
        // The next window starts from the picture.
        val again = window(core)
        assertEquals(false, again.seen.first())
        again.job.cancel()
    }

    @Test
    fun directControlIsNotAffected() = runTest {
        val core = core(AgentMode.DIRECT_CONTROL)
        val w = window(core)
        assertIs<OpenScreenResult.Opened>(core.openScreen())
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(false), w.seen)
        assertTrue(logged.isEmpty())
        w.job.cancel()
        core.stopScreen()
    }
}
