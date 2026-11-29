package app.tapir.agent.overlay

import app.tapir.agent.ui.chat.ChatItem

/**
 * The live log above direct control's capsule, like a game's chat log: what happens now, as a
 * few short-lived lines. Fed with the chat's items as they change; says which lines to show at
 * a given time. Pure (unit-tested); one instance per overlay session. Never logs its text.
 *
 * - Lines come from the agent's steps (the task card's step texts, which the capsule shows too;
 *   [Kind.STEP], drawn smaller and dimmer behind [STEP_MARK]), what the agent said and what the
 *   user said, each once, when it first appears.
 * - The items present at the first [update] are history and make no line; so does a large batch
 *   arriving at once ([MAX_BATCH], e.g. another conversation opened).
 * - While something waits for the user ([waitingForUser], the overlay's one definition: also a
 *   question without suggested answers), one [Kind.WAITING] line says what to do (open the chat,
 *   or for a hand-over do it on the screen and tap the done button; [waitingLine]); it stays
 *   until nothing waits any more and follows its text.
 * - While the agent's question waits for an answer, the question (what the agent said last) does
 *   not fade: it stays with the waiting line, brought back if it had gone, and fades out once the
 *   question is answered or withdrawn.
 * - So does a waiting hand-over's reason ([ChatItem.HandOver.reason], [Kind.HAND_OVER]): pinned
 *   from the moment it waits until it ends (done or withdrawn), right above the waiting line.
 * - While the capsule shows buttons only (a stopped task), one [Kind.STATUS] line says what the
 *   capsule's status would: why it stopped. It stays while there is a status to show and follows
 *   its text.
 * - The newest [cap] lines, oldest first (newest at the bottom); the question, the hand-over's
 *   reason, the waiting and the status lines always among them, the reason, waiting and status
 *   lines at the bottom in that order.
 * - Each line keeps to its side ([Line.side]): the user's on the right, the agent's on the left,
 *   the hand-over's reason and the waiting and status lines in the middle.
 * - A line starts to fade [lifetimeMillis] after it appeared and is gone [fadeMillis] later.
 */
internal class LiveLog(
    private val lifetimeMillis: Long = LIFETIME_MILLIS,
    private val fadeMillis: Long = FADE_MILLIS,
    private val cap: Int = CAP,
) {
    /**
     * [STEP]: one of the agent's steps; [AGENT]: what the agent said; [STATUS]: the stopped
     * capsule's status; [HAND_OVER]: why the screen is handed over (up to three lines of text).
     */
    enum class Kind { STEP, AGENT, USER, WAITING, STATUS, HAND_OVER }

    /** [pinned]: the question that waits for an answer, or the reason of a waiting hand-over; it does not fade meanwhile. */
    data class Line(val key: String, val kind: Kind, val text: String, val shownAt: Long, val pinned: Boolean = false) {
        val sticky: Boolean get() = kind == Kind.WAITING || kind == Kind.STATUS || pinned

        /** What is drawn: a step behind [STEP_MARK], everything else as it is. */
        val shownText: String get() = if (kind == Kind.STEP) "$STEP_MARK $text" else text

        /** Where it sits, as in a chat: the user's words on the right, the agent's on the left, Tapir's own notes in the middle. */
        val side: Side get() = when (kind) {
            Kind.USER -> Side.END
            Kind.AGENT, Kind.STEP -> Side.START
            Kind.WAITING, Kind.STATUS, Kind.HAND_OVER -> Side.CENTER
        }

        /** How many lines of text it may take. */
        val maxLines: Int get() = if (kind == Kind.HAND_OVER) 3 else 2
    }

    enum class Side { START, CENTER, END }

    private val seen = HashSet<String>()
    private val lines = ArrayList<Line>()
    private var started = false
    private var waitingCount = 0
    private var statusCount = 0

    /**
     * Takes the chat's [items] as they are at [now]; returns the lines to show then. [status]:
     * the stopped capsule's status, or null while the capsule says it itself. [waiting]: something
     * waits for the user ([waitingForUser]). [question]: the agent's question waits for an answer
     * ([asksQuestion]); what the agent said last is that question.
     */
    fun update(
        items: List<ChatItem>,
        waitingText: String,
        now: Long,
        status: String? = null,
        waiting: Boolean = waitingForUser(items),
        question: Boolean = false,
    ): List<Line> {
        val fresh = entries(items).filter { it.key !in seen }
        fresh.forEach { seen += it.key }
        if (started && fresh.size <= MAX_BATCH) {
            fresh.forEach { lines += Line(it.key, it.kind, it.text, now) }
        }
        started = true
        pin(pinned(items, question), now)
        val current = lines.indexOfFirst { it.kind == Kind.WAITING }
        when {
            waiting && current < 0 -> lines += Line("wait:${waitingCount++}", Kind.WAITING, waitingText, now)
            waiting && lines[current].text != waitingText -> lines[current] = lines[current].copy(text = waitingText)
            !waiting && current >= 0 -> lines.removeAt(current)
        }
        val shownStatus = lines.indexOfFirst { it.kind == Kind.STATUS }
        when {
            status != null && shownStatus < 0 -> lines += Line("status:${statusCount++}", Kind.STATUS, status, now)
            status != null && lines[shownStatus].text != status -> lines[shownStatus] = lines[shownStatus].copy(text = status)
            status == null && shownStatus >= 0 -> lines.removeAt(shownStatus)
        }
        prune(now)
        return visible(now)
    }

    /** The lines to show at [now], oldest first, the hand-over's reason, the waiting and the status lines last. */
    fun visible(now: Long): List<Line> {
        val alive = lines.filter { it.sticky || now < goneAt(it) }
        val kept = if (alive.size <= cap) alive else {
            val sticky = alive.filter { it.sticky }
            val keep = (alive.filterNot { it.sticky }.takeLast((cap - sticky.size).coerceAtLeast(0)) + sticky).toSet()
            alive.filter { it in keep }
        }
        return kept.sortedBy { order(it.kind) }
    }

    private fun order(kind: Kind): Int = when (kind) {
        Kind.HAND_OVER -> 0
        Kind.WAITING -> 1
        Kind.STATUS -> 2
        Kind.STEP, Kind.AGENT, Kind.USER -> -1
    }

    private class Pin(val key: String, val kind: Kind, val text: String)

    /**
     * The line to keep in view: the question that waits ([question]: what the agent said last), else
     * the reason of the newest hand-over that waits; null: none.
     */
    private fun pinned(items: List<ChatItem>, question: Boolean): Pin? {
        if (question) {
            val said = items.lastOrNull { it is ChatItem.Agent && text(it.text) != null } as ChatItem.Agent?
            return said?.let { Pin("a:${it.id}", Kind.AGENT, text(it.text)!!) }
        }
        val handOver = items.lastOrNull { it is ChatItem.HandOver && it.waiting } as ChatItem.HandOver? ?: return null
        return handOver.reason?.let(::text)?.let { Pin("h:${handOver.id}", Kind.HAND_OVER, it) }
    }

    /**
     * Keeps [pin]'s line in view (brought back if it had gone); null: nothing to keep, and a line
     * kept so far fades out now.
     */
    private fun pin(pin: Pin?, now: Long) {
        val i = lines.indexOfFirst { it.pinned }
        if (i >= 0 && lines[i].key != pin?.key) {
            // Answered, done or withdrawn: it goes the way every line goes, starting now.
            lines[i] = lines[i].copy(pinned = false, shownAt = now - lifetimeMillis)
        }
        if (pin == null) return
        val shown = lines.indexOfFirst { it.key == pin.key }
        if (shown >= 0) {
            if (!lines[shown].pinned) lines[shown] = lines[shown].copy(pinned = true)
        } else {
            seen += pin.key
            lines += Line(pin.key, pin.kind, pin.text, now, pinned = true)
        }
    }

    /** True once [line] is fading out at [now]. */
    fun fading(line: Line, now: Long): Boolean = !line.sticky && now >= line.shownAt + lifetimeMillis

    /** When the shown lines next change by time alone (a fade starts, a line goes); null: never. */
    fun nextChange(now: Long): Long? = visible(now).filterNot { it.sticky }
        .map { if (now < it.shownAt + lifetimeMillis) it.shownAt + lifetimeMillis else goneAt(it) }
        .minOrNull()

    private fun goneAt(line: Line) = line.shownAt + lifetimeMillis + fadeMillis

    private fun prune(now: Long) {
        // (Sticky lines go only when what they say ends.)
        lines.removeAll { !it.sticky && now >= goneAt(it) }
        // Older lines can never come back into view once [cap] newer ones exist.
        val others = lines.filterNot { it.sticky }
        if (others.size > cap) lines.removeAll(others.take(others.size - cap).toSet())
    }

    private class Entry(val key: String, val kind: Kind, val text: String)

    private fun entries(items: List<ChatItem>): List<Entry> = buildList {
        for (item in items) {
            when (item) {
                is ChatItem.User -> text(item.text)?.let { add(Entry("u:${item.id}", Kind.USER, it)) }
                is ChatItem.Agent -> text(item.text)?.let { add(Entry("a:${item.id}", Kind.AGENT, it)) }
                is ChatItem.Task -> item.steps.forEachIndexed { i, step ->
                    text(step.text)?.let { add(Entry("s:${item.id}:$i", Kind.STEP, it)) }
                }
                else -> Unit
            }
        }
    }

    private fun text(s: String): String? = s.trim().takeIf { it.isNotEmpty() }

    companion object {
        const val LIFETIME_MILLIS = 6_000L
        const val FADE_MILLIS = 600L
        /** Three, not four: with two lines each, four subtitles would cover too much of the screen. */
        const val CAP = 3
        /** More new entries than this at once are history being loaded, not news. */
        const val MAX_BATCH = 6
        /** In front of every step line: a step is something done, not something said. */
        const val STEP_MARK = "\u25B8"
    }
}
