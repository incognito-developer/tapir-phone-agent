package app.tapir.agent.hand.server

import app.tapir.agent.hand.elements.ElementSource
import app.tapir.agent.hand.elements.ScreenElement

/**
 * A display the screen reader may look at. The only way to get one is [of], which refuses the
 * main display and any display this hand did not create, so reading display 0 cannot be
 * expressed: every accessibility lookup takes a ReadableDisplay, and [WindowSelection] only ever
 * asks for that display's windows. Pure; unit-tested.
 */
internal class ReadableDisplay private constructor(val id: Int) {
    override fun toString(): String = "ReadableDisplay($id)"

    companion object {
        const val MAIN_DISPLAY = 0

        /** Throws IllegalArgumentException for display 0, negative ids and ids not in [owned]. */
        fun of(displayId: Int, owned: Set<Int>): ReadableDisplay {
            require(displayId != MAIN_DISPLAY && displayId > 0) { "display $displayId is never read" }
            require(displayId in owned) { "display $displayId is not one of this hand's displays" }
            return ReadableDisplay(displayId)
        }
    }
}

internal object WindowSelection {
    /**
     * The windows of [target] only. [lookup] is asked for exactly one key, `target.id`, and every
     * returned window must also report that display ([displayOf]); anything else is dropped.
     */
    fun <W> forDisplay(target: ReadableDisplay, lookup: (Int) -> List<W>?, displayOf: (W) -> Int): List<W> =
        lookup(target.id).orEmpty().filter { displayOf(it) == target.id }
}

/**
 * Element readings per display and when they go stale. A reading is usable only while it is the
 * latest one of its display and nothing was done on that display since: any injected input
 * (agent or user), launch, resize, element action or text entry calls [recordAction]. Reading
 * ids are unique across displays, so a reading cannot be used on another display. Pure.
 */
internal class ReadingLedger {
    private class Entry(val readingId: Long, val elements: List<ScreenElement>, val sources: List<ElementSource>)

    sealed interface Lookup {
        class Found(val element: ScreenElement, val source: ElementSource) : Lookup
        /** Not the latest reading of this display, or something happened since. */
        data object Stale : Lookup
        data class NoSuchElement(val number: Int) : Lookup
    }

    /** A reading being built: its id and the display's action count when it started. */
    class Token(val displayId: Int, val readingId: Long, internal val actionSeq: Long)

    private val lock = Any()
    private var nextId = 1L
    private val latest = HashMap<Int, Entry>()
    private val actions = HashMap<Int, Long>()

    /** Starts a reading of [displayId]; the id is unique across displays. */
    fun begin(displayId: Int): Token = synchronized(lock) { Token(displayId, nextId++, actions[displayId] ?: 0L) }

    /**
     * Makes the reading current, unless something was done on the display while it was being
     * built (then it is born stale and the previous reading is gone too). Returns true if current.
     */
    fun record(token: Token, elements: List<ScreenElement>, sources: List<ElementSource>): Boolean {
        require(elements.size == sources.size)
        synchronized(lock) {
            if ((actions[token.displayId] ?: 0L) != token.actionSeq) return false
            latest[token.displayId] = Entry(token.readingId, elements, sources)
            return true
        }
    }

    fun recordAction(displayId: Int) {
        synchronized(lock) {
            actions[displayId] = (actions[displayId] ?: 0L) + 1
            latest.remove(displayId)
        }
    }

    fun forget(displayId: Int) = recordAction(displayId)

    fun lookup(displayId: Int, readingId: Long, number: Int): Lookup = synchronized(lock) {
        val e = latest[displayId]
        if (e == null || e.readingId != readingId) return Lookup.Stale
        val i = number - 1
        val el = e.elements.getOrNull(i)?.takeIf { it.number == number } ?: return Lookup.NoSuchElement(number)
        Lookup.Found(el, e.sources[i])
    }
}
