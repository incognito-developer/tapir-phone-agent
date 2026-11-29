package app.tapir.agent.hand.elements

import java.text.BreakIterator
import java.util.Locale

// Editing the focused field's text where the field is (the hand for the virtual screen, the
// accessibility service for direct control): the field's text is read and changed there and
// never comes back. What comes back is an [EditOutcome]: a result and counts, no text.
//
// Characters are counted as a user sees them (extended grapheme clusters: a letter with its
// accents, a flag, a family emoji made of several code points, a Hangul syllable are one each),
// so a count never splits a surrogate pair or a combined emoji.
//
// Privacy: toString() of everything here that can hold text prints lengths only.

/** An edit of the focused field's text. Carries only what the agent wrote, never the field's text. */
sealed interface FieldEdit {
    /**
     * Replaces [find] (non-empty) with [replaceWith] (empty: deletes it). [occurrence]: [ONLY]
     * (then [find] must occur exactly once), [ALL], or 1-based. Exact matches first; only when
     * there is none, a second pass treats any run of spaces, tabs and line breaks in [find] as
     * matching any such run in the field.
     */
    class Replace(val find: String, val replaceWith: String, val occurrence: Int = ONLY) : FieldEdit {
        init {
            require(find.isNotEmpty()) { "find is empty" }
            require(occurrence == ONLY || occurrence == ALL || occurrence >= 1) { "bad occurrence $occurrence" }
        }

        override fun equals(other: Any?) =
            other is Replace && other.find == find && other.replaceWith == replaceWith && other.occurrence == occurrence

        override fun hashCode() = (find.hashCode() * 31 + replaceWith.hashCode()) * 31 + occurrence
        override fun toString() = "Replace(find=${find.length} chars, with=${replaceWith.length} chars, occurrence=$occurrence)"

        companion object {
            const val ONLY = 0
            const val ALL = -1
        }
    }

    /** Selects the whole text, so that inserted text replaces it. */
    data object SelectAll : FieldEdit

    /** [count] (>= 1) applies to LEFT and RIGHT only. With text selected, they start from its start or end. */
    data class MoveCursor(val to: CursorTo, val count: Int = 1) : FieldEdit {
        init { require(count >= 1) { "count < 1" } }
    }

    /** Deletes the selection if there is one, else [count] (>= 1) characters before the cursor. */
    data class Delete(val count: Int) : FieldEdit {
        init { require(count >= 1) { "count < 1" } }
    }
}

enum class CursorTo { START, END, LEFT, RIGHT }

enum class EditResult {
    /** Done; the field holds what was intended. */
    DONE,

    /** Done, but the field did not report back whether the cursor or selection is where it was put. */
    DONE_UNVERIFIED,

    /** The field took the change but altered the result (formatting, length limit, filtering). */
    CHANGED_BY_FIELD,

    /** Nothing changed: [FieldEdit.Replace.find] is not in the field. */
    NOT_FOUND,

    /** Nothing changed: [FieldEdit.Replace.find] occurs [EditOutcome.matches] times and no occurrence was given. */
    AMBIGUOUS,

    /** Nothing changed: the asked occurrence is beyond the [EditOutcome.matches] there are. */
    NO_SUCH_OCCURRENCE,

    /** Nothing changed: no selection and the cursor is at the very start. */
    NOTHING_TO_DELETE,

    /** Nothing changed: the field does not report where its cursor is (needed for left, right and delete). */
    CURSOR_UNKNOWN,

    /** Nothing changed: the field does not let its cursor or selection be set. */
    SELECTION_UNSUPPORTED,
}

/**
 * What an edit came to; no text. [matches]: replacements made (DONE...), or how many matches there
 * are (AMBIGUOUS, NO_SUCH_OCCURRENCE). [looseMatch]: found only by the whitespace-tolerant pass.
 * [clipped]: the count went past the start or end of the text and stopped there. [cursorPlaced]:
 * false when the text changed but the field did not take the cursor position afterwards.
 * [fieldEmpty]: the field's text read as empty (nothing in it, its hint showing, or a field that
 * does not expose its text); said so that a "not found" in a field whose screenshot shows text
 * can be explained. [selection]: a delete removed the selected text (not characters before the cursor).
 */
data class EditOutcome(
    val result: EditResult,
    val matches: Int = 0,
    val looseMatch: Boolean = false,
    val clipped: Boolean = false,
    val cursorPlaced: Boolean = true,
    val fieldEmpty: Boolean = false,
    val selection: Boolean = false,
) {
    val changed: Boolean get() = result == EditResult.DONE || result == EditResult.DONE_UNVERIFIED || result == EditResult.CHANGED_BY_FIELD
}

/** Plans a [FieldEdit] on a field's text and selection (pure; the caller writes the plan). */
object FieldEdits {
    /**
     * The field as the screen reports it. [text]: "" when the field shows its hint. A selection
     * end of -1 or out of range means the cursor is not known. Holds the field's text: never log it.
     */
    class Field(val text: String, val selectionStart: Int, val selectionEnd: Int) {
        override fun toString() = "Field(${text.length} chars)"
    }

    sealed interface Plan {
        /**
         * Set [text] (null: the text stays) and then the selection [selectionStart]..[selectionEnd]
         * (equal: a cursor). [outcome] is what to report once the field took it.
         */
        class Write(val text: String?, val selectionStart: Int, val selectionEnd: Int, val outcome: EditOutcome) : Plan {
            override fun toString() = "Write(text=${text?.length ?: "unchanged"}, selection=$selectionStart-$selectionEnd, $outcome)"
        }

        /** Change nothing; report [outcome]. */
        data class Stop(val outcome: EditOutcome) : Plan
    }

    fun plan(field: Field, edit: FieldEdit): Plan {
        val p = planOn(field, edit)
        if (field.text.isNotEmpty()) return p
        return when (p) {
            is Plan.Stop -> Plan.Stop(p.outcome.copy(fieldEmpty = true))
            is Plan.Write -> Plan.Write(p.text, p.selectionStart, p.selectionEnd, p.outcome.copy(fieldEmpty = true))
        }
    }

    private fun planOn(field: Field, edit: FieldEdit): Plan {
        val text = field.text
        val marks = Graphemes.boundaries(text)
        val selection = selectionOf(field, marks)
        return when (edit) {
            FieldEdit.SelectAll -> write(null, 0, text.length)
            is FieldEdit.MoveCursor -> when (edit.to) {
                CursorTo.START -> write(null, 0, 0)
                CursorTo.END -> write(null, text.length, text.length)
                CursorTo.LEFT, CursorTo.RIGHT -> {
                    val (s, e) = selection ?: return stop(EditResult.CURSOR_UNKNOWN)
                    val left = edit.to == CursorTo.LEFT
                    val from = marks.binarySearch(if (left) s else e)
                    val wanted = if (left) from - edit.count else from + edit.count
                    val to = wanted.coerceIn(0, marks.size - 1)
                    write(null, marks[to], marks[to], clipped = to != wanted)
                }
            }
            is FieldEdit.Delete -> {
                val (s, e) = selection ?: return stop(EditResult.CURSOR_UNKNOWN)
                when {
                    s != e -> Plan.Write(text.removeRange(s, e), s, s, EditOutcome(EditResult.DONE, selection = true))
                    s == 0 -> stop(EditResult.NOTHING_TO_DELETE)
                    else -> {
                        val at = marks.binarySearch(s)
                        val wanted = at - edit.count
                        val from = marks[wanted.coerceAtLeast(0)]
                        write(text.removeRange(from, s), from, from, clipped = wanted < 0)
                    }
                }
            }
            is FieldEdit.Replace -> replace(text, marks, edit)
        }
    }

    private fun replace(text: String, marks: IntArray, edit: FieldEdit.Replace): Plan {
        var loose = false
        var found = Matching.exact(text, edit.find, marks)
        if (found.isEmpty() && edit.find.any(Matching::isSpace)) {
            found = Matching.loose(text, edit.find, marks)
            loose = found.isNotEmpty()
        }
        val n = found.size
        val chosen = when {
            n == 0 -> return stop(EditResult.NOT_FOUND)
            edit.occurrence == FieldEdit.Replace.ALL -> found
            edit.occurrence == FieldEdit.Replace.ONLY -> if (n == 1) found else return stop(EditResult.AMBIGUOUS, n)
            edit.occurrence > n -> return stop(EditResult.NO_SUCH_OCCURRENCE, n)
            else -> listOf(found[edit.occurrence - 1])
        }
        val out = StringBuilder(text.length + chosen.size * edit.replaceWith.length)
        var last = 0
        for (m in chosen) {
            out.append(text, last, m.first).append(edit.replaceWith)
            last = m.last + 1
        }
        val cursor = out.length
        out.append(text, last, text.length)
        return Plan.Write(out.toString(), cursor, cursor, EditOutcome(EditResult.DONE, matches = chosen.size, looseMatch = loose))
    }

    /** The selection ordered and on character boundaries; null when the field does not report a valid one. */
    private fun selectionOf(field: Field, marks: IntArray): Pair<Int, Int>? {
        val len = field.text.length
        val a = field.selectionStart
        val b = field.selectionEnd
        if (a !in 0..len || b !in 0..len) return null
        val s = minOf(a, b)
        val e = maxOf(a, b)
        // Inside a character: a cursor goes to its end; a selection grows to whole characters.
        return if (s == e) Graphemes.ceil(marks, s).let { it to it } else Graphemes.floor(marks, s) to Graphemes.ceil(marks, e)
    }

    private fun write(text: String?, s: Int, e: Int, clipped: Boolean = false) =
        Plan.Write(text, s, e, EditOutcome(EditResult.DONE, clipped = clipped))

    private fun stop(result: EditResult, matches: Int = 0) = Plan.Stop(EditOutcome(result, matches = matches))
}

/** User-perceived characters (extended grapheme clusters, java.text / ICU). */
object Graphemes {
    /** Every character boundary of [text], ascending, from 0 to text.length inclusive. */
    fun boundaries(text: String): IntArray {
        if (text.isEmpty()) return intArrayOf(0)
        val it = BreakIterator.getCharacterInstance(Locale.ROOT)
        it.setText(text)
        val out = ArrayList<Int>()
        var b = it.first()
        while (b != BreakIterator.DONE) {
            out += b
            b = it.next()
        }
        // Never split a surrogate pair, whatever the break rules of the platform.
        return out.filter { i -> i == 0 || i == text.length || !(Character.isHighSurrogate(text[i - 1]) && Character.isLowSurrogate(text[i])) }
            .toIntArray()
    }

    /** How many characters [text] has. */
    fun count(text: String): Int = boundaries(text).size - 1

    fun floor(marks: IntArray, i: Int): Int {
        val k = marks.binarySearch(i)
        return if (k >= 0) marks[k] else marks[(-k - 2).coerceAtLeast(0)]
    }

    fun ceil(marks: IntArray, i: Int): Int {
        val k = marks.binarySearch(i)
        return if (k >= 0) marks[k] else marks[(-k - 1).coerceAtMost(marks.size - 1)]
    }
}

/** Non-overlapping matches, left to right, that start and end on character boundaries. */
internal object Matching {
    fun isSpace(c: Char): Boolean = Character.isWhitespace(c) || Character.isSpaceChar(c)

    fun exact(text: String, find: String, marks: IntArray): List<IntRange> =
        scan(text, marks) { i -> if (text.startsWith(find, i)) i + find.length else -1 }

    /** Any run of whitespace in [find] matches any run of whitespace (spaces, tabs, line breaks) in [text]. */
    fun loose(text: String, find: String, marks: IntArray): List<IntRange> = scan(text, marks) { i -> looseAt(text, i, find) }

    private fun looseAt(text: String, start: Int, find: String): Int {
        var t = start
        var f = 0
        while (f < find.length) {
            if (isSpace(find[f])) {
                if (t >= text.length || !isSpace(text[t])) return -1
                while (f < find.length && isSpace(find[f])) f++
                while (t < text.length && isSpace(text[t])) t++
            } else {
                if (t >= text.length || text[t] != find[f]) return -1
                t++
                f++
            }
        }
        return t
    }

    private inline fun scan(text: String, marks: IntArray, endAt: (Int) -> Int): List<IntRange> {
        val out = ArrayList<IntRange>()
        var k = 0
        while (k < marks.size - 1) {
            val i = marks[k]
            val end = endAt(i)
            val at = if (end > i) marks.binarySearch(end) else -1
            if (at >= 0) {
                out += i until end
                k = at
            } else {
                k++
            }
        }
        return out
    }
}
