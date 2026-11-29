package app.tapir.agent.pilot

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The log says which rule left a screen action not run (and the known ways open_app fails), and
 * how the app-access question ended: fixed kinds only, never an app, a package or anyone's text.
 */
class NotRunKindsTest {
    private fun TestScope.run(setup: Harness.() -> Unit, vararg steps: List<ToolCall>): Harness {
        val h = Harness(this)
        h.setup()
        for (s in steps) h.brain.thenActions(*s.toTypedArray())
        h.brain.thenActions(finishCall("Over", false))
        h.pilot.send("do it")
        h.settle()
        return h
    }

    /** The step's outcome lines, without the step numbers. */
    private fun Harness.outcomes() = traces.filter { "->" in it }.map { it.substringAfter(": ") }

    @Test
    fun noSuchAppAndSeveralApps() = runTest {
        val h = run({ device.apps = device.apps + LaunchableApp("com.example.mapsgo", "Maps Go") }, listOf(openApp("Nonexistent")), listOf(openApp("Map")))
        assertEquals(listOf("open_app -> not run (no such app)", "open_app -> not run (several apps match)", "finish -> ends the run"), h.outcomes())
    }

    @Test
    fun anEmptyAppListIsItsOwnKindAndIsReadAgainNextTime() = runTest {
        val h = Harness(this)
        val installed = h.device.apps
        h.device.apps = emptyList()
        h.brain.thenActions(openApp("Maps")).then { _ ->
            h.device.apps = installed
            actions(openApp("Maps"))
        }.thenActions(finishCall())
        h.pilot.send("open maps")
        h.settle()
        assertEquals(listOf("open_app -> not run (no app list)", "open_app -> done", "finish -> ends the run"), h.outcomes())
        assertTrue(TaskRunner.NO_APP_LIST in h.brain.steps[1].text)
        assertEquals(listOf("open com.example.maps"), h.device.actions)
    }

    @Test
    fun aForbiddenApp() = runTest {
        val h = run({
            policy.levels["com.example.chat"] = AppLevel.FORBIDDEN
            ui.handBack = { HandBack.DECLINED }
        }, listOf(openApp("Chat")))
        assertEquals("open_app -> not run (app forbidden)", h.outcomes().first())
    }

    @Test
    fun anAppDeclinedOnceStaysDeclinedInTheTaskAndTheQuestionIsTraced() = runTest {
        val h = run({
            policy.default = AppLevel.ASK_EVERY_TIME
            ui.access = { AppAccess.NO }
        }, listOf(openApp("Maps")), listOf(openApp("Maps")))
        assertEquals(listOf("app access: asked", "app access: no"), h.traces.filter { it.startsWith("app access") })
        assertEquals(listOf("open_app -> not run (app declined in this task)", "open_app -> not run (app declined in this task)"), h.outcomes().take(2))
        assertEquals(1, h.ui.accessAsks.size)
    }

    @Test
    fun everyAnswerToTheAccessQuestionHasItsKind() = runTest {
        for ((answer, label) in listOf(AppAccess.ONCE to "once", AppAccess.CONVERSATION to "conversation", AppAccess.ALWAYS to "always")) {
            val h = run({
                policy.default = AppLevel.ASK_EVERY_TIME
                ui.access = { answer }
            }, listOf(openApp("Maps")))
            assertEquals(listOf("app access: asked", "app access: $label"), h.traces.filter { it.startsWith("app access") }, label)
            assertEquals("open_app -> done", h.outcomes().first())
        }
    }

    @Test
    fun aMessageTypedWhileTheQuestionIsOpenStillAnswersIt() = runTest {
        val h = Harness(this)
        h.policy.default = AppLevel.ASK_EVERY_TIME
        h.ui.access = {
            h.pilot.send("use the browser instead")
            awaitCancellation()
        }
        h.brain.thenActions(openApp("Maps")).thenActions(finishCall("Over", false))
        h.pilot.send("open maps")
        h.settle()
        assertEquals(listOf("app access: asked", "app access: typed instead"), h.traces.filter { it.startsWith("app access") })
        assertEquals("open_app -> not run (app declined in this task)", h.outcomes().first())
        assertTrue("the user wrote instead: use the browser instead" in h.brain.steps[1].text)
    }

    @Test
    fun aMessageSentWhileTheModelChoseTheStepDoesNotAnswerTheAccessQuestion() = runTest {
        val h = Harness(this)
        h.policy.default = AppLevel.ASK_EVERY_TIME
        h.ui.access = { AppAccess.ONCE }
        h.brain.then { _ ->
            // The user writes again while the first step is being chosen.
            h.pilot.send("and check the weather too")
            actions(openApp("Maps"))
        }.thenActions(finishCall())
        h.pilot.send("open maps")
        h.settle()
        assertEquals(listOf(AppRef("com.example.maps", "Maps")), h.ui.accessAsks, "the question is put and waits for its answer")
        assertEquals(listOf("app access: asked", "app access: once"), h.traces.filter { it.startsWith("app access") })
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        // The message is the user's, for the next step: not a refusal of the app.
        val next = h.brain.steps[1].text
        assertTrue("and check the weather too" in next)
        assertFalse("wrote instead" in next)
    }

    @Test
    fun aMessageSentWhileTheModelChoseTheStepDoesNotDenyAnApproval() = runTest {
        val h = Harness(this)
        h.ui.approve = { true }
        h.brain.thenActions(openApp("Maps")).then { _ ->
            h.pilot.send("thanks")
            actions(tap(10, 10, "Tap Pay", "risky" to true))
        }.thenActions(finishCall())
        h.pilot.send("pay")
        h.settle()
        assertEquals(1, h.ui.confirms.size)
        assertEquals(listOf("open_app -> done", "tap -> done", "finish -> ends the run"), h.outcomes())
    }

    @Test
    fun theVirtualScreensStartOpensAnAskFirstAppAfterAskingOnce() = runTest {
        // No screen yet, nothing on it (the virtual screen's start), Tapir's chat in front (which
        // does not hold a virtual-screen task), a new task whose first action is open_app.
        val h = Harness(this)
        h.policy.default = AppLevel.ASK_EVERY_TIME
        h.device.foreground = null
        h.device.nextCapture = { if (h.device.foreground == null) Capture.Empty else Capture.Frame(h.device.frame(h.device.captures)) }
        h.ui.access = { AppAccess.ONCE }
        h.brain.thenActions(openApp("Maps")).thenActions(finishCall())
        h.pilot.send("open maps")
        h.settle()
        assertEquals(1, h.ui.accessAsks.size)
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        assertEquals(listOf("language: not known (the request's)", "step 1: open_app", "app access: asked", "app access: once", "step 1: open_app -> done", "step 2: finish", "step 2: finish -> ends the run"), h.traces)
    }

    @Test
    fun theRunnersOwnCheckThatTheUserHasTheScreen() = runTest {
        val h = Harness(this)
        // Before any screen work the user's control does not hold up the model's call.
        h.brain.then { _ ->
            h.device.userInControl.value = true
            actions(openApp("Maps"))
        }
        h.pilot.send("open maps")
        h.settle()
        assertEquals(listOf("open_app -> not run (the user has the screen)"), h.outcomes())
        assertTrue(h.device.actions.isEmpty())
        h.pilot.stop()
        h.settle()
    }

    @Test
    fun signInStepNeedsApprovalAloneAndNotApproved() = runTest {
        val h = run({ ui.approve = { false } },
            listOf(openApp("Maps")),
            listOf(typeText("x", intent = "Type the password")),
            listOf(tap(10, 10, "Tap Pay", "risky" to true), tap(20, 20)),
            listOf(tap(10, 10, "Tap Pay", "risky" to true)),
        )
        assertEquals(
            listOf("open_app -> done", "type_text -> not run (sign-in step)", "tap -> not run (needs approval alone)", "tap -> not run (not approved)"),
            h.outcomes().take(4),
        )
    }

    @Test
    fun tapirsScreenInFront() = runTest {
        val h = Harness(this)
        h.ui.approve = { h.device.openTapir(); true }
        h.device.onReturn = {} // stays in front
        h.brain.thenActions(openApp("Maps")).thenActions(tap(10, 10, "Tap Pay", "risky" to true))
        h.pilot.send("pay")
        h.settle()
        assertEquals("tap -> not run (Tapir's screen in front)", h.outcomes()[1])
        h.pilot.stop()
        h.settle()
    }

    @Test
    fun whatTheDeviceRefused() = runTest {
        val h = run({
            device.results.addAll(listOf(DeviceResult.Done, DeviceResult.UserInControl, DeviceResult.SecretField("a password field"), DeviceResult.ScreenGone))
        }, listOf(openApp("Maps")), listOf(tap(10, 10)), listOf(typeText("hello")), listOf(tap(10, 10)))
        assertEquals(
            listOf("open_app -> done", "tap -> not run (device: user in control)", "type_text -> not run (secret field)", "tap -> not run (screen gone)"),
            h.outcomes(),
        )
        assertEquals(listOf<PauseReason>(PauseReason.ScreenGone), h.ui.paused)
    }

    @Test
    fun theKnownWaysOpenAppFailsOnThePhonesScreen() = runTest {
        val declined = run({
            ui.approve = { false }
            device.results.addLast(DeviceResult.OpenOnPhoneScreen(false))
        }, listOf(openApp("Chat")), listOf(openApp("Chat")))
        assertEquals(
            listOf("open_app -> failed (closing on the phone's screen declined)", "open_app -> failed (closing on the phone's screen declined before)"),
            declined.outcomes().take(2),
        )
        val failed = run({
            device.results.addLast(DeviceResult.OpenOnPhoneScreen(false))
            device.closeResults.addLast(DeviceResult.Failed("no"))
        }, listOf(openApp("Chat")))
        assertEquals("open_app -> failed (closing on the phone's screen failed)", failed.outcomes().first())
        // Any other failure: no kind to say.
        val other = run({ device.results.addAll(listOf(DeviceResult.Done, DeviceResult.Failed("Nothing is at that point on the screen."))) }, listOf(openApp("Maps")), listOf(tap(10, 10)))
        assertEquals("tap -> failed", other.outcomes()[1])
    }

    @Test
    fun theLabelsAreFixedWords() {
        assertEquals("not run (no such app)", outcomeLabel(executed = false, notRun = true, failed = true, ends = false, kind = OutcomeKind.NO_SUCH_APP))
        assertEquals("not run", outcomeLabel(executed = false, notRun = true, failed = false, ends = false, kind = null))
        assertEquals("failed (closing on the phone's screen failed)", outcomeLabel(executed = false, notRun = false, failed = true, ends = false, kind = OutcomeKind.CLOSE_FAILED))
        assertEquals("done", outcomeLabel(executed = true, notRun = false, failed = false, ends = false, kind = null))
        assertEquals("ends the run", outcomeLabel(executed = false, notRun = false, failed = false, ends = true, kind = null))
        assertEquals("no screen action", outcomeLabel(executed = false, notRun = false, failed = false, ends = false, kind = null))
        assertEquals(listOf("once", "conversation", "always", "no", "typed instead"), (AppAccess.entries.map { accessLabel(it) } + accessLabel(null)))
        // One label per kind, plain words.
        assertEquals(OutcomeKind.entries.size, OutcomeKind.entries.map { it.label }.toSet().size)
        assertTrue(OutcomeKind.entries.all { k -> k.label.all { it.isLetter() || it == ' ' || it == '\'' || it == ':' || it == '-' } })
    }
}
