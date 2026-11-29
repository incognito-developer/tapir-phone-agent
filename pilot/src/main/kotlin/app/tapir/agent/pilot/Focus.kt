package app.tapir.agent.pilot

/** The part of the screenshot shown with a confirmation: a box around where the action lands. */
internal object Focus {
    private const val HALF_WIDTH = 0.25f
    private const val HALF_HEIGHT = 0.12f
    private const val MARGIN = 0.05f

    fun of(action: Action): Region? = when (action) {
        is Action.Tap -> around(action.at)
        is Action.LongPress -> around(action.at)
        is Action.Swipe -> Region(
            left = (minOf(action.from.x, action.to.x) - MARGIN).coerceAtLeast(0f),
            top = (minOf(action.from.y, action.to.y) - MARGIN).coerceAtLeast(0f),
            right = (maxOf(action.from.x, action.to.x) + MARGIN).coerceAtMost(1f),
            bottom = (maxOf(action.from.y, action.to.y) + MARGIN).coerceAtMost(1f),
            targetX = action.from.x,
            targetY = action.from.y,
        )
        else -> null
    }

    /** A fixed-size box around [p], shifted to stay on the screen. */
    private fun around(p: Point): Region {
        val left = (p.x - HALF_WIDTH).coerceIn(0f, 1f - 2 * HALF_WIDTH)
        val top = (p.y - HALF_HEIGHT).coerceIn(0f, 1f - 2 * HALF_HEIGHT)
        return Region(left, top, left + 2 * HALF_WIDTH, top + 2 * HALF_HEIGHT, p.x, p.y)
    }
}
