package app.tapir.agent.ui.chat

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** The safeguard lines under the button-only cards: their exact text, in both languages. */
class ButtonsOnlyNoteTest {
    private fun text(dir: String, name: String): String {
        val xml = File("src/main/res/$dir/strings.xml").readText()
        val found = Regex("<string name=\"$name\">(.*?)</string>").findAll(xml).toList()
        assertEquals(1, found.size, "$dir $name")
        return found.single().groupValues[1]
    }

    @Test
    fun theLinesAreThereInBothLanguages() {
        assertEquals(
            "Safeguard: this step runs only if you approve it with the button. If you answer in the chat instead, it counts as not approved and the step is not done.",
            text("values", "confirm_buttons_only"),
        )
        assertEquals(
            "Safeguard: you can allow an app only with these buttons. If you answer in the chat instead, it counts as not allowed.",
            text("values", "access_buttons_only"),
        )
        assertEquals(
            "안전장치: 이 단계는 버튼으로 승인해야만 실행돼요. 채팅으로 답하면 승인하지 않은 것으로 처리하고, 이 단계는 하지 않아요.",
            text("values-ko", "confirm_buttons_only"),
        )
        assertEquals(
            "안전장치: 앱 사용은 버튼으로만 허용할 수 있어요. 채팅으로 답하면 허용하지 않은 것으로 처리해요.",
            text("values-ko", "access_buttons_only"),
        )
    }

    @Test
    fun theFloatingPanelKeepsTheNoteWithItsPendingButtons() {
        val access = ChatItem.Choices("p1", listOf(Choice("access:ONCE", "This task", primary = true)), note = "only buttons")
        val pending = app.tapir.agent.ui.floating.PanelPending.of(listOf(access))
        assertEquals("only buttons", pending.choices.single().note)
    }
}
