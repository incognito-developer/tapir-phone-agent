package app.tapir.agent.direct.core

import app.tapir.agent.direct.core.PanelPlacement.Insets
import app.tapir.agent.direct.core.PanelPlacement.Source
import app.tapir.agent.direct.model.IntRect
import app.tapir.agent.direct.model.ScreenSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PanelPlacementTest {
    private val screen = ScreenSize(1080, 2340)
    private val bars = Insets(0, 80, 0, 60) // status bar 80, navigation bar 60: frame bottom at 2280

    private fun place(imeTop: Int? = null, insetLift: Int = 0, panel: Int = 200, margin: Int = 40, dragY: Int = 0) =
        PanelPlacement.place(screen.height, bars, imeTop, insetLift, panel, margin, dragY)

    @Test
    fun `without a keyboard the drag offset applies`() {
        assertEquals(PanelPlacement.Placement(40, Source.NONE), place())
        assertEquals(PanelPlacement.Placement(340, Source.NONE), place(dragY = 300))
        assertEquals(PanelPlacement.Placement(0, Source.NONE), place(dragY = -40))
    }

    @Test
    fun `a keyboard window lifts the panel above its top edge`() {
        // Keyboard top at 1500: 780 px above the frame's bottom, plus the margin.
        val p = place(imeTop = 1500)
        assertEquals(PanelPlacement.Placement(820, Source.WINDOW), p)
        // The panel's bottom edge on screen is the margin above the keyboard.
        assertEquals(1500 - 40, 2340 - 60 - p.y)
    }

    @Test
    fun `insets are the second source and the larger lift wins`() {
        assertEquals(PanelPlacement.Placement(740, Source.INSETS), place(insetLift = 700))
        assertEquals(PanelPlacement.Placement(820, Source.WINDOW), place(imeTop = 1500, insetLift = 700))
        assertEquals(PanelPlacement.Placement(940, Source.INSETS), place(imeTop = 1500, insetLift = 900))
    }

    @Test
    fun `with a keyboard the panel is at least above it, higher if dragged higher`() {
        assertEquals(PanelPlacement.Placement(820, Source.WINDOW), place(imeTop = 1500, dragY = 100))
        assertEquals(PanelPlacement.Placement(1240, Source.WINDOW), place(imeTop = 1500, dragY = 1200))
    }

    @Test
    fun `a keyboard below the frame bottom does not lift`() {
        assertEquals(PanelPlacement.Placement(40, Source.NONE), place(imeTop = 2300))
    }

    @Test
    fun `the panel never goes above the top inset`() {
        // Frame height 2200; a 900 px panel fits up to y = 1300.
        assertEquals(PanelPlacement.Placement(1300, Source.WINDOW), place(imeTop = 900, panel = 900))
        assertEquals(1300, place(dragY = 5000, panel = 900).y)
    }

    @Test
    fun `a panel taller than the frame sits at the bottom`() {
        assertEquals(0, place(imeTop = 1500, panel = 2500).y)
    }

    @Test
    fun `imeTop takes the highest plausible keyboard window`() {
        assertEquals(1500, PanelPlacement.imeTop(listOf(IntRect(0, 1500, 1080, 2340)), screen))
        assertEquals(1400, PanelPlacement.imeTop(listOf(IntRect(0, 1500, 1080, 2340), IntRect(0, 1400, 1080, 1500)), screen))
        assertNull(PanelPlacement.imeTop(emptyList(), screen))
    }

    @Test
    fun `implausible keyboard bounds are ignored`() {
        // Most of the screen.
        assertNull(PanelPlacement.imeTop(listOf(IntRect(0, 0, 1080, 2340)), screen))
        assertNull(PanelPlacement.imeTop(listOf(IntRect(0, 600, 1080, 2340)), screen))
        // Empty, upper half only, off screen.
        assertNull(PanelPlacement.imeTop(listOf(IntRect(0, 1500, 1080, 1500)), screen))
        assertNull(PanelPlacement.imeTop(listOf(IntRect(0, 200, 1080, 900)), screen))
        assertNull(PanelPlacement.imeTop(listOf(IntRect(0, 2400, 1080, 2900)), screen))
        // One bad, one good: the good one counts.
        assertEquals(1500, PanelPlacement.imeTop(listOf(IntRect(0, 0, 1080, 2340), IntRect(0, 1500, 1080, 2340)), screen))
    }

    @Test
    fun `the log sits directly above the panel`() {
        // Navigation bar 60, panel y 40, 120 tall, gap 6.
        assertEquals(60 + 40 + 120 + 6, PanelPlacement.logY(bars, 120, 40, 6))
        // Lifted above a keyboard.
        assertEquals(60 + 820 + 120 + 6, PanelPlacement.logY(bars, 120, 820, 6))
        assertEquals(40 + 120 + 6, PanelPlacement.logY(Insets.NONE, 120, 40, 6))
    }
}
