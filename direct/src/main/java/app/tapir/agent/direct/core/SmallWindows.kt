package app.tapir.agent.direct.core

import app.tapir.agent.direct.model.IntRect
import app.tapir.agent.direct.model.ScreenSize

/**
 * Small passive windows of denied packages: a wallet's handle on the home screen, an app's
 * floating button. With the host's option on ([app.tapir.agent.direct.DirectConfig.coverSmallDeniedWindows])
 * such a window does not refuse the whole screen; it is covered instead: never read, never a touch
 * target, painted over in every frame. Off (the module's default), it refuses like any other
 * denied window. Pure.
 *
 * A window qualifies only when all of these hold:
 *  - its kind is [WindowKind.SYSTEM]: a window an app or the system adds on top of others
 *    (an overlay, a navigation-bar panel, ...). Not [WindowKind.APPLICATION] (the app itself is
 *    open: an activity, its dialogs, picture-in-picture), not [WindowKind.INPUT_METHOD] (typing
 *    goes there), not [WindowKind.UNKNOWN] (fails closed). Overlays and the split-screen divider
 *    are ignored by the screen check anyway;
 *  - it is neither active nor focused (nobody is using it);
 *  - its bounds cover at most [MAX_AREA_PERCENT] % of the display;
 *  - its package is known and not Tapir's own, and its category is not
 *    [DenyCategory.SYSTEM_UI] (System UI chrome keeps its own rule) or [DenyCategory.TAPIR_OWN].
 * The moment one of these stops holding, the window refuses the screen again.
 */
object SmallWindows {
    const val MAX_AREA_PERCENT = 5

    fun qualifies(w: WindowFacts, category: DenyCategory, screen: ScreenSize?): Boolean {
        if (screen == null || screen.width <= 0 || screen.height <= 0) return false
        if (w.kind != WindowKind.SYSTEM || w.active || w.focused) return false
        if (category == DenyCategory.TAPIR_OWN || category == DenyCategory.SYSTEM_UI) return false
        val pkg = w.packageName ?: return false
        if (pkg == DenyList.TAPIR_PREFIX || pkg.startsWith(DenyList.TAPIR_PREFIX + ".")) return false
        return area(w.bounds) * 100 <= screen.width.toLong() * screen.height * MAX_AREA_PERCENT
    }

    private fun area(r: IntRect): Long = r.width.coerceAtLeast(0).toLong() * r.height.coerceAtLeast(0)
}

/**
 * The screen check's answer: [refusal] null means allowed; then [covered] are the denied small
 * windows ([SmallWindows]) that must be painted over and never read or touched.
 */
data class ScreenCheck(val refusal: Refusal?, val covered: List<WindowFacts> = emptyList())

/** Masks on a frame. Pure. */
object FrameMask {
    /**
     * [rects] in screen pixels ([screen]) as pixel rectangles of a [frameWidth] x [frameHeight]
     * frame: scaled, rounded outward (so the whole area is covered) and clipped to the frame.
     * Rectangles that end up empty are dropped.
     */
    fun pixelRects(rects: List<IntRect>, screen: ScreenSize, frameWidth: Int, frameHeight: Int): List<IntRect> {
        if (screen.width <= 0 || screen.height <= 0 || frameWidth <= 0 || frameHeight <= 0) return emptyList()
        val sx = frameWidth.toDouble() / screen.width
        val sy = frameHeight.toDouble() / screen.height
        return rects.mapNotNull { r ->
            IntRect(
                kotlin.math.floor(r.left * sx).toInt().coerceIn(0, frameWidth),
                kotlin.math.floor(r.top * sy).toInt().coerceIn(0, frameHeight),
                kotlin.math.ceil(r.right * sx).toInt().coerceIn(0, frameWidth),
                kotlin.math.ceil(r.bottom * sy).toInt().coerceIn(0, frameHeight),
            ).takeIf { !it.isEmpty }
        }
    }
}
