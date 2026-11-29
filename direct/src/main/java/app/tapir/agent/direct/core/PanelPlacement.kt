package app.tapir.agent.direct.core

import app.tapir.agent.direct.model.IntRect
import app.tapir.agent.direct.model.ScreenSize

/**
 * Where the panel window goes, and the live log above it. Pure (unit-tested).
 *
 * The panel window is anchored bottom-center inside the frame the system bars leave
 * (fitInsetsTypes = systemBars), so its y is the distance from the frame's bottom edge
 * (= the screen's bottom minus [Insets.bottom]) up to the panel's bottom edge.
 */
object PanelPlacement {

    /** The system bars' insets of the panel window (what its frame leaves out), px. */
    data class Insets(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        companion object {
            val NONE = Insets(0, 0, 0, 0)
        }
    }

    /** Which keyboard source decided the lift. */
    enum class Source { WINDOW, INSETS, NONE }

    data class Placement(
        /** The panel window's y (gravity BOTTOM), px above the frame's bottom edge. */
        val y: Int,
        val source: Source,
    )

    /** A keyboard window taller than this share of the screen is not believed. */
    const val MAX_IME_SHARE = 0.6

    /**
     * The top edge of the keyboard on screen, from the bounds of the visible input-method windows
     * (accessibility window list), or null when there is none or none is plausible: empty, taller
     * than [MAX_IME_SHARE] of the screen (some keyboards report a full-screen window), not
     * reaching into the lower half, or outside the screen. With several, the highest top counts.
     */
    fun imeTop(imeWindows: List<IntRect>, screen: ScreenSize): Int? =
        imeWindows.filter { plausible(it, screen) }.minOfOrNull { it.top.coerceAtLeast(0) }

    private fun plausible(r: IntRect, screen: ScreenSize): Boolean {
        val h = r.bottom - r.top
        if (r.right <= r.left || h <= 0 || screen.height <= 0) return false
        if (h > screen.height * MAX_IME_SHARE) return false
        if (r.bottom <= screen.height / 2) return false
        return r.top < screen.height
    }

    /**
     * The panel's y. Without a keyboard: [margin] + the user's [dragY]. With one, at least
     * [margin] above it, by whichever source says more: [imeTop] (screen y of the keyboard's top
     * edge, from the window list) or [insetLift] (the IME inset above the frame's bottom, from
     * the window insets; 0 = none). Always on screen: never below the frame's bottom, never
     * above the frame's top ([Insets.top]).
     */
    fun place(
        screenHeight: Int,
        insets: Insets,
        imeTop: Int?,
        insetLift: Int,
        panelHeight: Int,
        margin: Int,
        dragY: Int,
    ): Placement {
        val frameBottom = screenHeight - insets.bottom
        val byWindow = imeTop?.let { (frameBottom - it).takeIf { lift -> lift > 0 } }?.let { it + margin }
        val byInsets = insetLift.takeIf { it > 0 }?.let { it + margin }
        val (needed, source) = when {
            byWindow != null && (byInsets == null || byWindow >= byInsets) -> byWindow to Source.WINDOW
            byInsets != null -> byInsets to Source.INSETS
            else -> 0 to Source.NONE
        }
        val free = margin + dragY
        val wanted = if (source == Source.NONE) free else maxOf(free, needed)
        val maxY = (screenHeight - insets.top - insets.bottom - panelHeight).coerceAtLeast(0)
        return Placement(wanted.coerceIn(0, maxY), source)
    }

    /**
     * The live log window's y (gravity BOTTOM | CENTER_HORIZONTAL, laid out in screen
     * coordinates, so it is centred on the screen like subtitles): from the screen's bottom up
     * to the panel's top edge plus [gap], so the log sits directly above the panel and follows
     * it up and down.
     */
    fun logY(insets: Insets, panelHeight: Int, panelY: Int, gap: Int): Int =
        insets.bottom + panelY + panelHeight + gap
}
