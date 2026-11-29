package app.tapir.agent.pilot

/**
 * The model aims in fractions of a screenshot, and they become pixels of the screen as it is when
 * the touch runs. Both must be the same shape: a screen that turned (or was resized: split screen,
 * a fold, a virtual screen that turned with its app) between the look and the touch would put the
 * touch somewhere else. Pure (unit-tested).
 */
internal object ScreenShape {
    /**
     * The screen's size for a look: [before] and [after] are read just before and just after the
     * capture, [shot] is what was captured. Null (not known for sure, so nothing aimed runs on it)
     * when the size changed during the capture, or when the picture is turned against the size
     * (landscape for a portrait screen or the other way round: taken in the middle of a turn).
     */
    fun atLook(before: ScreenSize?, after: ScreenSize?, shot: Screenshot): ScreenSize? {
        if (before == null || before != after) return null
        return before.takeUnless { orientation(it.width, it.height) * orientation(shot.width, shot.height) < 0 }
    }

    /** An aimed action chosen on a look at [atLook] may run on a screen of size [now]. */
    fun same(atLook: ScreenSize?, now: ScreenSize): Boolean = atLook == now

    /** 1 landscape, -1 portrait, 0 square. */
    private fun orientation(w: Int, h: Int): Int = (w - h).coerceIn(-1, 1)
}
