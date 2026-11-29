package app.tapir.agent.direct.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ImeEnterTest {
    @Test
    fun enterNeedsAFocusedFieldThatTakesIt() {
        var ran = false
        assertEquals(DirectResult.Refused(Refusal.NoFocusedField), ImeEnter.outcome(focused = false, supported = true) { ran = true; true })
        assertEquals(DirectResult.Refused(Refusal.ActionUnsupported), ImeEnter.outcome(focused = true, supported = false) { ran = true; true })
        assertTrue(!ran, "nothing is performed without a field that offers Enter")
        assertTrue(ImeEnter.outcome(focused = true, supported = true) { false } is DirectResult.Failed)
        assertEquals(DirectResult.Ok(Unit), ImeEnter.outcome(focused = true, supported = true) { ran = true; true })
        assertTrue(ran)
    }
}
