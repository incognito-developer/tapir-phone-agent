package app.tapir.agent.pilot

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Tool-call markup that leaked into a string argument ([LeakedMarkup], [ActionParser]). */
class LeakedMarkupTest {
    private val parser = ActionParser(CoordinateConvention.PIXELS, ScreenSize(1080, 2400))

    private fun ask(question: String, choices: List<String> = emptyList()) =
        call("ask_user", "question" to question, "choices" to choices, "intent" to "Ask the user")

    private fun ok(c: ToolCall) = assertIs<Parsed.Ok>(parser.parse(c)).action
    private fun invalid(c: ToolCall) = assertIs<Parsed.Invalid>(parser.parse(c)).problem

    private val sampleStart = "브라우저에서 지메일 웹사이트를 이용하는 방법이 있어요. </question><parameter name =\"choices\">"

    // ---- ask_user: repaired --------------------------------------------------------------------

    @Test
    fun theSampleFromThePhoneIsRepaired() {
        val a = assertIs<Action.AskUser>(ok(ask(sampleStart + "[\"웹사이트로 할게요\", \"그만할게요\"]")))
        assertEquals("브라우저에서 지메일 웹사이트를 이용하는 방법이 있어요.", a.question)
        assertEquals(listOf("웹사이트로 할게요", "그만할게요"), a.choices)
    }

    @Test
    fun aJsonArrayRemainderWithItsClosingTags() {
        val a = assertIs<Action.AskUser>(ok(ask(sampleStart + "[\"Website\", \"Stop\"]</parameter>\n<parameter name=\"intent\">Ask</parameter>\n</invoke>")))
        assertEquals(listOf("Website", "Stop"), a.choices)
    }

    @Test
    fun aLinePerChoiceRemainder() {
        val a = assertIs<Action.AskUser>(ok(ask("Which way? </question>\n<parameter name='choices'>\n- Website\n- Another app\n- Stop\n</parameter>")))
        assertEquals("Which way?", a.question)
        assertEquals(listOf("Website", "Another app", "Stop"), a.choices)
    }

    @Test
    fun aTagPerChoiceRemainder() {
        val a = assertIs<Action.AskUser>(ok(ask("Which way?<parameter name=\"choices\"><choice>Website</choice><choice>Stop</choice></parameter>")))
        assertEquals(listOf("Website", "Stop"), a.choices)
    }

    @Test
    fun theRealChoicesWinOverLeakedOnes() {
        val a = assertIs<Action.AskUser>(ok(ask(sampleStart + "[\"A\", \"B\"]", choices = listOf("Yes", "No"))))
        assertEquals(listOf("Yes", "No"), a.choices)
    }

    @Test
    fun aLeakWithNoChoicesLeavesJustTheQuestion() {
        val a = assertIs<Action.AskUser>(ok(ask("Shall I go on?</question></invoke>")))
        assertEquals("Shall I go on?", a.question)
        assertEquals(emptyList(), a.choices)
    }

    // ---- ask_user: invalid ---------------------------------------------------------------------

    @Test
    fun anUnreadableRemainderIsAnInvalidCall() {
        for (q in listOf(
            "Which way? </question> and some prose <parameter name=\"choices\">[\"A\"]</parameter>",
            sampleStart + "{\"a\": 1}",
            sampleStart + "[\"A\", 2]",
            sampleStart + "[\"1\", \"2\", \"3\", \"4\", \"5\", \"6\", \"7\"]",
            sampleStart,
            "</question><parameter name=\"choices\">[\"A\"]</parameter>",
        )) {
            val p = invalid(ask(q))
            assertTrue(ActionParser.LEAKED_QUESTION in p, q)
            assertTrue("question and choices must be separate arguments" in p)
        }
    }

    @Test
    fun aBadLeakIsCountedAsAFailureAndNeverShown() = runTest {
        val h = Harness(this)
        repeat(6) { h.brain.thenActions(ask("Which way? </question> prose <parameter name=\"choices\">x")) }
        h.pilot.send("go")
        h.settle()
        assertTrue(h.ui.questions.isEmpty())
        assertTrue(h.ui.said.none { "</question>" in it })
        assertEquals(PilotState.Paused(PauseReason.FailureLimit), h.pilot.state.value)
        assertTrue(ActionParser.LEAKED_QUESTION in h.brain.steps[1].text)
    }

    // ---- what the user reads: cut ------------------------------------------------------------

    @Test
    fun textTheUserReadsIsCutAtAMarker() {
        assertEquals("Done.", assertIs<Action.Reply>(ok(call("reply", "text" to "Done.</text><parameter name=\"x\">y"))).text)
        val f = assertIs<Action.Finish>(ok(call("finish", "success" to true, "summary" to "Sent it. <invoke name=\"finish\">", "intent" to "Finish")))
        assertEquals("Sent it.", f.summary)
        val h = assertIs<Action.HandOver>(ok(call("hand_over", "message" to "Please log in.</message>", "intent" to "Hand over")))
        assertEquals("Please log in.", h.message)
        val t = assertIs<Action.Tap>(ok(tap(10, 10, "Tap Search</intent><parameter name=\"expected\">results")))
        assertEquals("Tap Search", t.meta.intent)
        val c = assertIs<Action.AskUser>(ok(ask("Which?", choices = listOf("A</choices>", "B"))))
        assertEquals(listOf("A", "B"), c.choices)
    }

    @Test
    fun nothingLeftAfterTheCutIsAnInvalidCall() {
        assertTrue("\"text\" contains tool-call markup" in invalid(call("reply", "text" to "</text><parameter name=\"x\">")))
        assertTrue("\"intent\" contains tool-call markup" in invalid(tap(10, 10, "<parameter name=\"intent\">Tap")))
        assertTrue("\"choices\" contains" in invalid(ask("Which?", choices = listOf("</choices>"))))
    }

    @Test
    fun ordinaryAngleBracketsAreLeftAlone() {
        for (s in listOf(
            "Use <b>bold</b> or <div class=\"x\">, and a < b > c.",
            "In HTML, <param name=\"x\"> and <parameters> are different from </p>.",
            "Is 3 < 5? <question> is fine as long as it is not closed.",
        )) {
            assertNull(LeakedMarkup.firstMarker(s, "text"), s)
            assertEquals(s, assertIs<Action.Reply>(ok(call("reply", "text" to s))).text)
        }
        assertEquals("Type <b>hi</b>", assertIs<Action.TypeText>(ok(call("type_text", "text" to "Type <b>hi</b>", "intent" to "Type"))).text)
    }

    @Test
    fun markersWithSpacesQuotesAndNamespacesAreFound() {
        for (s in listOf("a</ question >", "a<parameter name = 'x'>", "a< /parameter>", "a<x:invoke name=\"y\">", "a</function_calls>", "a<parameter")) {
            assertEquals(1, LeakedMarkup.firstMarker(s, "question"), s)
        }
    }

    // ---- what acts on the phone: never repaired --------------------------------------------------

    @Test
    fun typedTextWithAMarkerIsAnInvalidCallNotARepairedOne() {
        assertTrue("\"text\" contains tool-call markup" in invalid(call("type_text", "text" to "hello</text><parameter name=\"intent\">Type", "intent" to "Type")))
        assertTrue("\"text\" contains" in invalid(call("type_text", "text" to "<parameter name=\"replace\">true", "intent" to "Type")))
        assertTrue("\"find\" contains" in invalid(call("edit_text", "find" to "cat</find>", "replace_with" to "dog", "intent" to "Edit")))
        assertTrue("\"replace_with\" contains" in invalid(call("edit_text", "find" to "cat", "replace_with" to "dog</parameter>", "intent" to "Edit")))
        assertTrue("\"app\" contains" in invalid(openApp("Maps</app>")))
    }

    @Test
    fun aTypedLeakNeverReachesTheField() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps")).thenActions(call("type_text", "text" to "hi</text>", "intent" to "Type")).thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf("open com.example.maps"), h.device.actions)
    }
}
