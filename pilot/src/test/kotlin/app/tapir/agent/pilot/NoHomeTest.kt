package app.tapir.agent.pilot

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tapir's virtual screen has no home screen: home is not among the tools there, nothing in the
 * rules or notes names it, and a home call made anyway (a habit, an old task's history) is
 * answered with the device's sentence, not run, and is not a failure by itself. Direct control
 * keeps home exactly as before.
 */
class NoHomeTest {
    private val noHome = "There is no home screen on Tapir's virtual screen; use open_app."

    private fun home(intent: String = "Go home") = call("home", "intent" to intent)

    private fun Harness.virtualScreen() {
        device.noHome = noHome
    }

    private fun BrainRequest.toolNames() = tools.map { it.name }

    @Test
    fun theToolsAndRulesPerMode() {
        for (convention in CoordinateConvention.entries) {
            val withHome = Tools.specs(convention).map { it.name }
            val without = Tools.specs(convention, home = false).map { it.name }
            assertTrue(ToolNames.HOME in withHome, "$convention")
            assertEquals(withHome - ToolNames.HOME, without, "$convention: only home goes, the rest stays in order")
            for (compact in listOf(false, true)) {
                // Direct control: the rules are byte-identical to what they were.
                assertEquals(SystemPrompt.rules(convention, compact), SystemPrompt.rules(convention, compact, home = true))
                val rules = SystemPrompt.rules(convention, compact, home = false)
                assertFalse(Regex("\\bhome\\b").containsMatchIn(rules), "$convention compact=$compact: $rules")
                assertTrue("press_enter, open_app, back" in rules && "wait" in rules)
                assertFalse("{CHANGING" in rules || "{COORDINATES}" in rules, "no placeholder left")
            }
        }
        assertTrue("(press_enter, open_app, back, home, wait)" in SystemPrompt.rules(CoordinateConvention.PIXELS))
        assertTrue("(press_enter, open_app, back, wait)" in SystemPrompt.rules(CoordinateConvention.PIXELS, home = false))
        assertTrue("press_enter, open_app, back, home and wait only last" in SystemPrompt.rules(CoordinateConvention.BOX_1000, compact = true))
        assertTrue("press_enter, open_app, back and wait only last" in SystemPrompt.rules(CoordinateConvention.BOX_1000, compact = true, home = false))
        // No other tool's description tells the model it can go home.
        val descriptions = Tools.specs(CoordinateConvention.PIXELS, home = false).joinToString("\n") { it.description + it.inputSchema }
        assertFalse(Regex("\\bhome\\b").containsMatchIn(descriptions))
        assertFalse(Regex("\\bhome\\b").containsMatchIn(PromptBuilder.EMPTY_SCREEN + TaskRunner.EMPTY_NOT_RUN))
    }

    @Test
    fun theVirtualScreenOffersNoHomeForTheWholeTask() = runTest {
        val h = Harness(this)
        h.virtualScreen()
        h.brain.thenActions(openApp("Maps")).thenActions(tap(500, 900)).thenActions(finishCall())
        h.pilot.send("open maps")
        h.settle()
        val steps = h.brain.steps
        assertEquals(3, steps.size)
        for (s in steps) {
            assertFalse(ToolNames.HOME in s.toolNames())
            assertFalse(Regex("\\bhome\\b").containsMatchIn(s.system))
        }
        // The same tools and rules at every step (prompt caching).
        assertEquals(1, steps.map { it.tools }.toSet().size)
        assertEquals(1, steps.map { it.system }.toSet().size)
    }

    @Test
    fun directControlStillOffersHomeAndRunsIt() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).thenActions(home()).thenActions(finishCall())
        h.pilot.send("open maps, then go home")
        h.settle()
        for (s in h.brain.steps) {
            assertTrue(ToolNames.HOME in s.toolNames())
            assertEquals(SystemPrompt.rules(CoordinateConvention.PIXELS), s.system)
        }
        assertEquals(listOf("open com.example.maps", "home"), h.device.actions)
        assertTrue("step 2: home -> done" in h.traces, h.traces.toString())
    }

    @Test
    fun aHomeCallOnTheVirtualScreenIsAnsweredNotRunAndLeavesTheFailureCountAsItWas() = runTest {
        val h = Harness(this, PilotConfig(Harness.OWN, maxConsecutiveFailures = 2))
        h.virtualScreen()
        h.brain
            .thenActions(openApp("Maps"))
            .thenActions(tap(500, 900), tap(600, 900))
            .thenActions(home())
            .thenActions(tap(400, 900))
            .thenActions(finishCall())
        // The second tap fails (one failure), then home, then a tap that fails again.
        val miss = DeviceResult.Failed("Nothing is at that point on the screen.")
        h.device.results.addAll(listOf(DeviceResult.Done, DeviceResult.Done, miss, miss))
        h.pilot.send("open maps")
        h.settle()

        assertEquals(listOf("open com.example.maps", "tap 500,900", "tap 600,900", "tap 400,900"), h.device.actions, "home never reaches the device")
        assertTrue("step 3: home -> not run (no home screen)" in h.traces, h.traces.toString())
        val after = h.brain.steps[3].text
        assertTrue("# About your last reply\n- Not run: $noHome" in after, after)
        assertTrue("3. Go home | home → not run: $noHome" in after, after)
        // Had home counted, the task would have paused before step 4; had it cleared the count,
        // the failed tap of step 4 would not reach the limit of two.
        assertEquals(4, h.brain.steps.size)
        assertEquals(listOf<PauseReason>(PauseReason.FailureLimit), h.ui.paused)
        h.pilot.stop()
        h.settle()
    }

    @Test
    fun homeOnAnEmptyVirtualScreenGetsTheNoHomeAnswer() = runTest {
        val h = Harness(this)
        h.virtualScreen()
        h.device.nextCapture = { if (h.device.actions.any { it.startsWith("open ") }) Capture.Frame(h.device.frame(h.device.captures)) else Capture.Empty }
        h.brain.thenActions(waitCall()).thenActions(home()).thenActions(openApp("Maps")).thenActions(finishCall())
        h.pilot.send("open maps")
        h.settle()
        assertTrue("step 2: home -> not run (no home screen)" in h.traces, h.traces.toString())
        val after = h.brain.steps[2].text
        assertTrue("# About your last reply\n- Not run: $noHome" in after, after)
        assertFalse("- Not run: ${TaskRunner.EMPTY_NOT_RUN}" in after, after)
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        assertTrue(h.ui.paused.isEmpty())
    }

    @Test
    fun homeAgainRightAfterTheAnswerCountsAsAFailure() = runTest {
        val h = Harness(this, PilotConfig(Harness.OWN, maxConsecutiveFailures = 2))
        h.virtualScreen()
        h.device.nextCapture = { Capture.Empty }
        repeat(10) { h.brain.thenActions(home()) }
        h.pilot.send("go home")
        h.settle()
        // The first is answered; the next two, after that answer, are failures: the limit pauses it.
        assertEquals(listOf<PauseReason>(PauseReason.FailureLimit), h.ui.paused)
        assertEquals(3, h.brain.steps.size)
        assertTrue(h.device.actions.isEmpty())
        h.pilot.stop()
        h.settle()
    }

    @Test
    fun theToolsFollowAModeChangeOnlyAtTheNextRun() = runTest {
        val h = Harness(this)
        h.virtualScreen()
        h.brain.then { _ ->
            // The user switches to direct control while the model chooses: not in this run.
            h.device.noHome = null
            actions(openApp("Maps"))
        }.thenActions(askCall("Which one?"))
        h.ui.answer = { "the first" }
        h.brain.then { _ -> BrainResult.Failed(BrainFailure.NETWORK, null) } // pauses the run
        h.brain.thenActions(finishCall())
        h.pilot.send("open maps")
        h.settle()
        assertTrue(h.pilot.state.value is PilotState.Paused)
        h.pilot.continueTask()
        h.settle()
        val steps = h.brain.steps
        assertEquals(4, steps.size)
        assertTrue(steps.take(3).all { ToolNames.HOME !in it.toolNames() }, "fixed for the run it started in")
        assertTrue(ToolNames.HOME in steps[3].toolNames(), "the continue's run follows the new mode")
    }

    @Test
    fun aRestoredTaskWithHomeInItsHistoryLoadsAndContinuesOnTheVirtualScreen() = runTest {
        // Saved by an earlier run in direct control: its log has a home that ran.
        val before = Harness(this)
        before.brain.thenActions(openApp("Maps")).thenActions(home()).then { awaitCancellation() }
        before.pilot.send("open maps and go home")
        before.settle()
        val saved = before.store.saved!!
        assertTrue(saved.log.any { "home → done" in it }, saved.log.toString())

        // Restarted on the virtual screen, from the file's text.
        val store = FakeStore().apply { this.saved = TaskSnapshot.decode(saved.encode()) }
        val after = Harness(this, store = store)
        after.virtualScreen()
        after.brain.thenActions(home("Go home again")).thenActions(openApp("Maps")).thenActions(finishCall("Back in Maps"))
        after.pilot.restore()
        after.settle()
        assertEquals(PilotState.Paused(PauseReason.Interrupted), after.pilot.state.value)
        after.pilot.continueTask()
        after.settle()

        val (first, second) = after.brain.steps
        assertTrue(saved.log.all { it in first.text }, "the old history is still sent as it was")
        assertFalse(ToolNames.HOME in first.toolNames())
        assertTrue("Not run: $noHome" in second.text, second.text)
        assertTrue("step 3: home -> not run (no home screen)" in after.traces, after.traces.toString())
        assertEquals(listOf("open com.example.maps"), after.device.actions)
        assertEquals(PilotState.Finished("Back in Maps", true), after.pilot.state.value)
    }

    @Test
    fun aTextModelsHomeIsReadBackEvenWhereItIsNotOffered() = runTest {
        val tools = Tools.specs(CoordinateConvention.BOX_1000, home = false)
        val brain = TextProtocolBrain(object : TextGenerator {
            override suspend fun generate(request: TextRequest) = TextResult.Answer("""{"action": "home", "intent": "Go home"}""")
        })
        val r = brain.call(BrainRequest("rules", tools, listOf(Turn(Role.USER, listOf(Part.Text("go")))), null, 100)) as BrainResult.Reply
        assertEquals(listOf("home"), r.toolCalls.map { it.name })
        assertFalse(Regex("\\bhome\\b").containsMatchIn(ToolText.render(tools)))
    }
}
