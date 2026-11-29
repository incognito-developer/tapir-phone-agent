package app.tapir.agent.core

import app.tapir.agent.direct.core.WindowKind
import app.tapir.agent.direct.WindowSummary
import app.tapir.agent.direct.model.IntRect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Direct control's foreground app, from the window list. */
class ForegroundAppTest {
    private fun w(pkg: String?, kind: WindowKind = WindowKind.APPLICATION, layer: Int = 0, active: Boolean = false, focused: Boolean = false) =
        WindowSummary(layer, kind, layer, IntRect(0, 0, 10, 10), pkg, active, focused, readable = true, deniedCategory = null)

    @Test
    fun theActiveApplicationWindow() {
        val list = listOf(w("com.a", layer = 5, focused = true), w("com.b", layer = 1, active = true), w("com.android.systemui", WindowKind.SYSTEM, 9, active = true))
        assertEquals("com.b", DirectSurface.foregroundOf(list))
    }

    @Test
    fun thenFocusedThenTopmost() {
        assertEquals("com.a", DirectSurface.foregroundOf(listOf(w("com.a", layer = 1, focused = true), w("com.b", layer = 3))))
        assertEquals("com.b", DirectSurface.foregroundOf(listOf(w("com.a", layer = 1), w("com.b", layer = 3))))
    }

    @Test
    fun noneWithoutAnApplicationWindow() {
        assertNull(DirectSurface.foregroundOf(listOf(w("com.android.systemui", WindowKind.SYSTEM, 1, active = true), w(null))))
    }
}
