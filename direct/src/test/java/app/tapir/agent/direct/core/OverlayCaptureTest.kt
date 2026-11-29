package app.tapir.agent.direct.core

import app.tapir.agent.direct.model.IntRect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OverlayCaptureTest {
    private val panel = IntRect(300, 2000, 780, 2200)
    private val log = IntRect(300, 1850, 900, 1994)
    private val keyboard = IntRect(0, 1500, 1080, 2340)
    private val covered = IntRect(1000, 900, 1080, 1100)

    @Test
    fun `every overlay part is hidden for a display capture, the live log included`() {
        assertEquals(OverlayPart.entries.toSet(), OverlayCapture.HIDDEN)
        assertTrue(OverlayPart.LOG in OverlayCapture.HIDDEN)
    }

    @Test
    fun `when hiding is confirmed only keyboard and covered windows are painted over`() {
        val g = OverlayGeometry(panel, panelInputFocused = false, logBounds = log)
        assertEquals(listOf(keyboard, covered), OverlayCapture.masks(listOf(keyboard), listOf(covered), hiddenConfirmed = true, geometry = g))
    }

    @Test
    fun `when hiding is not confirmed the panel and the live log are painted over`() {
        val g = OverlayGeometry(panel, panelInputFocused = false, logBounds = log)
        assertEquals(listOf(keyboard, covered, panel, log), OverlayCapture.masks(listOf(keyboard), listOf(covered), hiddenConfirmed = false, geometry = g))
        // Without a log (gone in CHAT, or empty) only the panel.
        assertEquals(listOf(panel), OverlayCapture.masks(emptyList(), emptyList(), false, OverlayGeometry(panel, false)))
    }
}
