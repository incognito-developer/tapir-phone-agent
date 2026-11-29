package app.tapir.agent.llm.core

/** A pair of tags around a model's inline reasoning, e.g. "<think>" … "</think>". */
data class ThoughtMarkers(val open: String, val close: String) {
    init {
        require(open.isNotEmpty() && close.isNotEmpty()) { "markers" }
    }

    companion object {
        /** Tags used by common model families when their reasoning arrives as plain text. */
        val COMMON = listOf(
            ThoughtMarkers("<think>", "</think>"),
            ThoughtMarkers("<thinking>", "</thinking>"),
            // Gemma 4's channel, seen as text when an engine does not split channels itself.
            ThoughtMarkers("<|channel>thought", "<channel|>"),
        )
    }
}

/**
 * Splits streamed text into thought and answer when a model writes its reasoning inline between
 * tags. Chunks may cut a tag anywhere; a possible tag prefix at the end of a chunk is held back
 * until the next chunk decides it. There is no nesting: inside a thought only the matching close
 * tag counts, and the first one ends the thought.
 *
 * [leadingOnly] (the default): a thought is recognised only at the very start of the response
 * (after whitespace), which is where reasoning models put it; tags later in the answer are answer
 * text. Otherwise every open tag starts a thought.
 *
 * [startInside]: the prompt itself already opened a thought (templates whose generation prompt
 * ends with the open tag, e.g. DeepSeek-R1 or QwQ), so the output starts inside the first
 * marker's thought and only its close tag ends it.
 */
class ThoughtSplitter(
    private val markers: List<ThoughtMarkers> = ThoughtMarkers.COMMON,
    private val leadingOnly: Boolean = true,
    startInside: Boolean = false,
) {
    init {
        require(markers.isNotEmpty()) { "markers" }
    }

    sealed interface Piece {
        val text: String
        data class Thought(override val text: String) : Piece { override fun toString() = "Thought(${text.length})" }
        data class Answer(override val text: String) : Piece { override fun toString() = "Answer(${text.length})" }
    }

    private val pending = StringBuilder()
    private var inside: ThoughtMarkers? = if (startInside) markers.first() else null
    private var sawContent = false
    private var thoughtsClosed = 0

    /** True while inside an open thought. */
    val inThought: Boolean get() = inside != null

    /** Number of thoughts closed by their tag so far. */
    val closedThoughts: Int get() = thoughtsClosed

    /** Whether any open tag was seen at all (the model reasons inline). */
    var sawThought: Boolean = startInside
        private set

    fun feed(chunk: String): List<Piece> {
        pending.append(chunk)
        return drain(final = false)
    }

    /** Flushes held-back text. An unterminated thought stays a thought ([inThought] stays true). */
    fun finish(): List<Piece> = drain(final = true)

    private fun drain(final: Boolean): List<Piece> {
        val out = ArrayList<Piece>()
        while (pending.isNotEmpty()) {
            val current = inside
            if (current != null) {
                val idx = pending.indexOf(current.close)
                if (idx >= 0) {
                    emit(out, Piece.Thought(pending.substring(0, idx)))
                    pending.delete(0, idx + current.close.length)
                    inside = null
                    thoughtsClosed++
                    continue
                }
                val keep = if (final) 0 else partialSuffix(pending, listOf(current.close))
                emit(out, Piece.Thought(pending.substring(0, pending.length - keep)))
                pending.delete(0, pending.length - keep)
                break
            }
            if (!lookingForOpen()) {
                emit(out, Piece.Answer(pending.toString()))
                pending.setLength(0)
                break
            }
            if (leadingOnly && !sawContent) {
                // Hold leading whitespace until we know whether a thought follows.
                val firstNonWs = pending.indexOfFirst { !it.isWhitespace() }
                if (firstNonWs < 0) {
                    if (final) { emit(out, Piece.Answer(pending.toString())); pending.setLength(0) }
                    break
                }
                val rest = pending.substring(firstNonWs)
                val m = markers.firstOrNull { rest.startsWith(it.open) }
                if (m != null) {
                    pending.delete(0, firstNonWs + m.open.length)
                    inside = m
                    sawThought = true
                    continue
                }
                if (!final && markers.any { it.open.startsWith(rest) }) break // could still become a tag
                sawContent = true
                continue
            }
            // Anywhere mode (or after a closed leading thought in anywhere mode).
            var best = -1
            var bestMarker: ThoughtMarkers? = null
            for (m in markers) {
                val i = pending.indexOf(m.open)
                if (i >= 0 && (best < 0 || i < best)) { best = i; bestMarker = m }
            }
            if (bestMarker != null) {
                emit(out, Piece.Answer(pending.substring(0, best)))
                pending.delete(0, best + bestMarker.open.length)
                inside = bestMarker
                sawThought = true
                sawContent = true
                continue
            }
            val keep = if (final) 0 else partialSuffix(pending, markers.map { it.open })
            emit(out, Piece.Answer(pending.substring(0, pending.length - keep)))
            pending.delete(0, pending.length - keep)
            sawContent = true
            break
        }
        return merge(out)
    }

    private fun lookingForOpen(): Boolean = if (leadingOnly) !sawContent else true

    private fun emit(out: MutableList<Piece>, p: Piece) {
        if (p.text.isNotEmpty()) out += p
        if (p is Piece.Answer && p.text.isNotEmpty() && leadingOnly) sawContent = true
    }

    private fun merge(pieces: List<Piece>): List<Piece> {
        if (pieces.size < 2) return pieces
        val out = ArrayList<Piece>()
        for (p in pieces) {
            val last = out.lastOrNull()
            if (last is Piece.Thought && p is Piece.Thought) out[out.lastIndex] = Piece.Thought(last.text + p.text)
            else if (last is Piece.Answer && p is Piece.Answer) out[out.lastIndex] = Piece.Answer(last.text + p.text)
            else out += p
        }
        return out
    }

    /** Length of the longest suffix of [s] that is a proper prefix of one of [tags]. */
    private fun partialSuffix(s: CharSequence, tags: List<String>): Int {
        var best = 0
        for (t in tags) {
            val max = minOf(t.length - 1, s.length)
            for (len in max downTo 1) {
                if (len <= best) break
                if (s.regionMatches(s.length - len, t, 0, len)) { best = len; break }
            }
        }
        return best
    }

    private fun CharSequence.regionMatches(start: Int, other: String, otherStart: Int, len: Int): Boolean {
        for (i in 0 until len) if (this[start + i] != other[otherStart + i]) return false
        return true
    }
}
