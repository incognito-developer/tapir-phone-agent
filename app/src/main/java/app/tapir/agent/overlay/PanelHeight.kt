package app.tapir.agent.overlay

import app.tapir.agent.direct.PanelRoom
import kotlin.math.roundToInt

/**
 * How tall direct control's open panel may be, in every state: at most [PORTRAIT_SHARE] of the
 * screen's height in portrait, [LANDSCAPE_SHARE] in landscape (or as much as the answer view
 * needs, if that is more), and never more than the room between the top bar and the panel's
 * bottom edge, which sits [PanelRoom.margin] above the keyboard while one is up (so the panel
 * never covers it) or above the bottom bar. Within it the message area shrinks and scrolls. Pure
 * (unit-tested); all in px.
 */
internal object PanelHeight {
    const val PORTRAIT_SHARE = 0.45f
    const val LANDSCAPE_SHARE = 0.30f

    /** [answerHeight]: what the panel shows besides its messages (the pending answer, the status row, the input). */
    fun limit(room: PanelRoom, landscape: Boolean, answerHeight: Int): Int {
        val share = (room.screenHeight * if (landscape) LANDSCAPE_SHARE else PORTRAIT_SHARE).roundToInt()
        val wanted = if (landscape) maxOf(share, answerHeight) else share
        val bottom = minOf(room.keyboardTop ?: Int.MAX_VALUE, room.screenHeight - room.bottomInset)
        val free = (bottom - room.margin - room.topInset).coerceAtLeast(0)
        return minOf(wanted, free)
    }
}
