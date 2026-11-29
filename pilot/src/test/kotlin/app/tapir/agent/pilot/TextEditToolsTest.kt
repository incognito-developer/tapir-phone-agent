package app.tapir.agent.pilot

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** type_text's replace and the text-editing tools: parsing, and how the runner treats them. */
class TextEditToolsTest {
    private val parser = ActionParser(CoordinateConvention.PIXELS, ScreenSize(1080, 2400))

    private fun ok(c: ToolCall) = assertIs<Parsed.Ok>(parser.parse(c)).action
    private fun problem(c: ToolCall) = assertIs<Parsed.Invalid>(parser.parse(c)).problem
    private fun edit(c: ToolCall) = assertIs<Action.EditText>(ok(c)).edit

    private fun editText(find: String, with: String, occurrence: Any? = "", intent: String = "Fix the word") =
        call("edit_text", "find" to find, "replace_with" to with, "occurrence" to occurrence, "intent" to intent)

    // ---- parsing -------------------------------------------------------------------------------

    @Test
    fun typeTextReplaceSetsTheWholeFieldAndMayClearIt() {
        val plain = assertIs<Action.TypeText>(ok(call("type_text", "text" to "hi", "intent" to "t")))
        assertFalse(plain.replace)
        val set = assertIs<Action.TypeText>(ok(call("type_text", "text" to "new", "replace" to true, "intent" to "t")))
        assertTrue(set.replace)
        assertEquals("type_text(replace, \"new\")", set.label)
        val clear = assertIs<Action.TypeText>(ok(call("type_text", "text" to "", "replace" to "true", "intent" to "t")))
        assertEquals("", clear.text)
        assertTrue(clear.replace)
        assertTrue("to clear the field, set replace to true" in problem(call("type_text", "text" to "", "replace" to false, "intent" to "t")))
        assertTrue("\"replace\" must be true or false" in problem(call("type_text", "text" to "a", "replace" to "yes", "intent" to "t")))
    }

    @Test
    fun editTextKeepsWhitespaceAndReadsTheOccurrence() {
        assertEquals(TextEditRequest.Replace(" two  words\n", "", Occurrence.Only), edit(editText(" two  words\n", "")))
        assertEquals(Occurrence.Nth(2), (edit(editText("a", "b", "2")) as TextEditRequest.Replace).occurrence)
        assertEquals(Occurrence.Nth(3), (edit(editText("a", "b", 3)) as TextEditRequest.Replace).occurrence)
        assertEquals(Occurrence.All, (edit(editText("a", "b", " ALL ")) as TextEditRequest.Replace).occurrence)
        assertEquals(Occurrence.Only, (edit(editText("a", "b", null)) as TextEditRequest.Replace).occurrence)
        for (bad in listOf("0", "-1", "1.5", "first", "501")) {
            assertTrue("\"occurrence\" must be empty" in problem(editText("a", "b", bad)), bad)
        }
        assertTrue("\"find\" is empty" in problem(editText("", "b")))
        assertTrue("\"replace_with\" is missing" in problem(call("edit_text", "find" to "a", "intent" to "t")), "a missing replace_with never deletes")
        assertTrue("at most 500 characters" in problem(editText("a".repeat(501), "b")))
        assertEquals("edit_text(\"Seoul\" -> \"Busan\", #2)", ok(editText("Seoul", "Busan", 2)).label)
    }

    @Test
    fun cursorToolsAndDeleteReadTheirCounts() {
        assertEquals(TextEditRequest.SelectAll, edit(call("select_all", "intent" to "t")))
        assertEquals(TextEditRequest.MoveCursor(CursorTarget.START, 1), edit(call("move_cursor", "to" to "start", "count" to 40, "intent" to "t")))
        assertEquals(TextEditRequest.MoveCursor(CursorTarget.LEFT, 1), edit(call("move_cursor", "to" to "Left", "intent" to "t")))
        assertEquals(TextEditRequest.MoveCursor(CursorTarget.RIGHT, 7), edit(call("move_cursor", "to" to "right", "count" to "7", "intent" to "t")))
        assertEquals("move_cursor(right 7)", ok(call("move_cursor", "to" to "right", "count" to 7, "intent" to "t")).label)
        assertTrue("\"to\" must be one of start, end, left, right" in problem(call("move_cursor", "to" to "up", "intent" to "t")))
        assertTrue("must be a whole number from 1 to 500" in problem(call("move_cursor", "to" to "left", "count" to 0, "intent" to "t")))
        assertTrue("must be a whole number from 1 to 500" in problem(call("move_cursor", "to" to "left", "count" to 2.5, "intent" to "t")))
        assertEquals(TextEditRequest.Delete(3), edit(call("delete_text", "count" to 3, "intent" to "t")))
        assertTrue("\"count\" is missing" in problem(call("delete_text", "intent" to "t")))
        assertTrue("must be a whole number from 1 to 500" in problem(call("delete_text", "count" to 501, "intent" to "t")))
    }

    @Test
    fun anEditPrintsNoText() {
        val r = TextEditRequest.Replace("my secret note", "public words", Occurrence.All)
        assertFalse("secret" in r.toString())
        assertFalse("public" in r.toString())
    }

    @Test
    fun theToolsSayHowToEditAndNeverToUseTheKeyboard() {
        val specs = Tools.specs(CoordinateConvention.PIXELS).associateBy { it.name }
        for (name in listOf("type_text", "edit_text", "select_all", "move_cursor", "delete_text")) assertTrue(name in specs, name)
        assertTrue("never tap the on-screen keyboard" in specs.getValue("type_text").description)
        assertTrue("Never tap the on-screen keyboard's keys" in SystemPrompt.rules(CoordinateConvention.PIXELS))
        assertTrue("Never tap the on-screen keyboard's keys" in SystemPrompt.rules(CoordinateConvention.BOX_1000, compact = true))
    }

    // ---- the runner ----------------------------------------------------------------------------

    @Test
    fun editsRunWithTypingInOneBatchAndAreNotHeldForTheirWording() = runTest {
        val h = Harness(this)
        h.policy.levels["com.example.maps"] = AppLevel.EXTRA_CONFIRM
        h.brain.thenActions(openApp("Maps"))
            .thenActions(
                editText("old street", "", intent = "Delete the old street name"),
                call("move_cursor", "to" to "end", "count" to 1, "intent" to "Go to the end"),
                call("type_text", "text" to "Main St", "replace" to false, "intent" to "Type the new street"),
            )
            .thenActions(call("delete_text", "count" to 2, "intent" to "Remove the last two letters"))
            .thenActions(call("type_text", "text" to "", "replace" to true, "intent" to "Clear the field"))
            .thenActions(finishCall())
        h.pilot.send("fix the address")
        h.settle()
        assertTrue(h.ui.confirms.isEmpty(), "no wording check and no extra-confirm level for edits: ${h.ui.confirms}")
        assertEquals(
            listOf(
                "open com.example.maps",
                "edit Replace(find=10 chars, with=0 chars, Only)",
                "edit MoveCursor(to=END, count=1)",
                "type Main St",
                "edit Delete(count=2)",
                "replace ",
            ),
            h.device.actions,
        )
    }

    @Test
    fun anEditTheModelFlagsIsStillAsked() = runTest {
        val h = Harness(this)
        h.ui.approve = { false }
        h.brain.thenActions(openApp("Maps"))
            .thenActions(call("select_all", "intent" to "Select the message", "risky" to true, "risk_reason" to "r"))
            .thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(setOf(ConfirmCause.MODEL_FLAGGED), h.ui.confirms.single().causes)
        assertEquals(listOf("open com.example.maps"), h.device.actions)
    }

    @Test
    fun editingForASecretIsRefusedLikeTyping() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps"))
            .thenActions(editText("1234", "5678", intent = "Change the PIN"))
            .thenActions(finishCall())
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf("open com.example.maps"), h.device.actions)
        assertTrue("your next step is hand_over" in h.brain.steps.last().text)
    }

    @Test
    fun aFailedEditStopsTheBatchAndItsResultReachesTheModel() = runTest {
        val h = Harness(this)
        h.brain.thenActions(openApp("Maps"))
            .thenActions(editText("cat", "dog"), call("type_text", "text" to "!", "replace" to false, "intent" to "t"))
            .thenActions(finishCall())
        h.device.results += listOf(DeviceResult.Done, DeviceResult.Failed("Nothing changed: find occurs 3 times in the field."))
        h.pilot.send("go")
        h.settle()
        assertEquals(listOf("open com.example.maps", "edit Replace(find=3 chars, with=3 chars, Only)"), h.device.actions)
        assertTrue("failed: Nothing changed: find occurs 3 times in the field." in h.brain.steps.last().text)
    }
}
