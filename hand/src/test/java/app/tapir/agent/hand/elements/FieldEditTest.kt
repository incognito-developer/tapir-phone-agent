package app.tapir.agent.hand.elements

import app.tapir.agent.hand.elements.FieldEdits.Field
import app.tapir.agent.hand.elements.FieldEdits.Plan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FieldEditTest {
    private fun plan(text: String, s: Int, e: Int = s, edit: FieldEdit) = FieldEdits.plan(Field(text, s, e), edit)

    private fun write(p: Plan): Plan.Write = p as? Plan.Write ?: throw AssertionError("expected a write, got $p")

    private fun stop(p: Plan): EditOutcome = (p as? Plan.Stop ?: throw AssertionError("expected a stop, got $p")).outcome

    private fun replace(find: String, with: String, occurrence: Int = FieldEdit.Replace.ONLY) = FieldEdit.Replace(find, with, occurrence)

    // ---- matching and occurrences ----

    @Test fun `a single match is replaced and the cursor goes after it`() {
        val w = write(plan("I live in Seoul now", 0, edit = replace("Seoul", "Busan")))
        assertEquals("I live in Busan now", w.text)
        assertEquals(15, w.selectionStart)
        assertEquals(15, w.selectionEnd)
        assertEquals(EditOutcome(EditResult.DONE, matches = 1), w.outcome)
    }

    @Test fun `an empty replacement deletes the match`() {
        assertEquals("hello world", write(plan("hello big world", 0, edit = replace("big ", ""))).text)
    }

    @Test fun `no match changes nothing`() {
        assertEquals(EditOutcome(EditResult.NOT_FOUND), stop(plan("hello", 0, edit = replace("bye", "x"))))
        assertEquals(EditOutcome(EditResult.NOT_FOUND, fieldEmpty = true), stop(plan("", -1, edit = replace("bye", "x"))))
    }

    @Test fun `several matches without an occurrence change nothing and say how many`() {
        assertEquals(EditOutcome(EditResult.AMBIGUOUS, matches = 3), stop(plan("a cat, a cat, a cat", 0, edit = replace("cat", "dog"))))
    }

    @Test fun `a numbered occurrence replaces only that one`() {
        val w = write(plan("a cat, a cat, a cat", 0, edit = replace("cat", "dog", 2)))
        assertEquals("a cat, a dog, a cat", w.text)
        assertEquals(12, w.selectionStart)
        assertEquals(1, w.outcome.matches)
    }

    @Test fun `an occurrence beyond the matches changes nothing`() {
        assertEquals(EditOutcome(EditResult.NO_SUCH_OCCURRENCE, matches = 2), stop(plan("cat cat", 0, edit = replace("cat", "dog", 3))))
    }

    @Test fun `all replaces every match and counts them`() {
        val w = write(plan("cat cat cat", 0, edit = replace("cat", "dog", FieldEdit.Replace.ALL)))
        assertEquals("dog dog dog", w.text)
        assertEquals(11, w.selectionStart)
        assertEquals(3, w.outcome.matches)
    }

    @Test fun `matches do not overlap`() {
        assertEquals(EditOutcome(EditResult.AMBIGUOUS, matches = 2), stop(plan("aaaa", 0, edit = replace("aa", "b"))))
        assertEquals("bb", write(plan("aaaa", 0, edit = replace("aa", "b", FieldEdit.Replace.ALL))).text)
    }

    @Test fun `matching is exact first, case and all`() {
        assertEquals(EditOutcome(EditResult.NOT_FOUND), stop(plan("Hello", 0, edit = replace("hello", "x"))))
    }

    @Test fun `whitespace runs match line breaks and other spacing only when there is no exact match`() {
        val w = write(plan("Dear Ann,\nsee you   soon", 0, edit = replace("Ann, see you soon", "Bob")))
        assertEquals("Dear Bob", w.text)
        assertTrue(w.outcome.looseMatch)
        // An exact match wins and the loose pass is not tried.
        val exact = write(plan("a b and a\nb", 0, edit = replace("a b", "x")))
        assertEquals("x and a\nb", exact.text)
        assertFalse(exact.outcome.looseMatch)
        // No whitespace in find: no second pass; a missing space is a different text.
        assertEquals(EditOutcome(EditResult.NOT_FOUND), stop(plan("a b", 0, edit = replace("ab", "x"))))
        // Non-breaking space counts as whitespace.
        assertEquals("x", write(plan("10 km", 0, edit = replace("10 km", "x"))).text)
    }

    @Test fun `loose matches follow the occurrence rules too`() {
        assertEquals(EditOutcome(EditResult.AMBIGUOUS, matches = 2), stop(plan("a\nb a\tb", 0, edit = replace("a b", "x"))))
    }

    @Test fun `a match never splits a character`() {
        // "e" + combining acute is one character: a bare "e" does not match inside it.
        assertEquals(EditOutcome(EditResult.NOT_FOUND), stop(plan("café", 0, edit = replace("e", "x"))))
        // The skin-tone modifier belongs to the thumb: the bare thumb does not match.
        assertEquals(EditOutcome(EditResult.NOT_FOUND), stop(plan("ok 👍🏽", 0, edit = replace("👍", "!"))))
        assertEquals("ok !", write(plan("ok 👍🏽", 0, edit = replace("👍🏽", "!"))).text)
    }

    @Test fun `Korean text is replaced like any other`() {
        assertEquals("서울역에서 만나요", write(plan("부산역에서 만나요", 0, edit = replace("부산역", "서울역"))).text)
    }

    // ---- character counting ----

    @Test fun `characters are counted as a user sees them`() {
        assertEquals(5, Graphemes.count("hello"))
        assertEquals(3, Graphemes.count("서울역"))
        assertEquals(1, Graphemes.count("😀")) // one emoji, a surrogate pair
        assertEquals(1, Graphemes.count("👨‍👩‍👧")) // family: ZWJ sequence
        assertEquals(1, Graphemes.count("🇰🇷")) // flag: two regional indicators
        assertEquals(1, Graphemes.count("é")) // e + combining accent
        assertEquals(0, Graphemes.count(""))
    }

    // ---- cursor ----

    @Test fun `start and end`() {
        assertEquals(0 to 0, write(plan("abc", 1, edit = FieldEdit.MoveCursor(CursorTo.START))).let { it.selectionStart to it.selectionEnd })
        assertEquals(3 to 3, write(plan("abc", 1, edit = FieldEdit.MoveCursor(CursorTo.END))).let { it.selectionStart to it.selectionEnd })
        // Absolute moves work even when the field does not report its cursor.
        assertEquals(3, write(plan("abc", -1, edit = FieldEdit.MoveCursor(CursorTo.END))).selectionStart)
        assertNull(write(plan("abc", 1, edit = FieldEdit.MoveCursor(CursorTo.END))).text)
    }

    @Test fun `left and right move by whole characters`() {
        val family = "👨‍👩‍👧"
        val text = "a${family}b"
        val afterFamily = 1 + family.length
        assertEquals(1, write(plan(text, afterFamily, edit = FieldEdit.MoveCursor(CursorTo.LEFT))).selectionStart)
        assertEquals(afterFamily, write(plan(text, 1, edit = FieldEdit.MoveCursor(CursorTo.RIGHT))).selectionStart)
        assertEquals(0, write(plan(text, text.length, edit = FieldEdit.MoveCursor(CursorTo.LEFT, 3))).selectionStart)
    }

    @Test fun `a count past either end stops there and says so`() {
        val left = write(plan("abc", 1, edit = FieldEdit.MoveCursor(CursorTo.LEFT, 5)))
        assertEquals(0, left.selectionStart)
        assertTrue(left.outcome.clipped)
        val right = write(plan("abc", 1, edit = FieldEdit.MoveCursor(CursorTo.RIGHT, 2)))
        assertEquals(3, right.selectionStart)
        assertFalse(right.outcome.clipped)
        assertTrue(write(plan("abc", 3, edit = FieldEdit.MoveCursor(CursorTo.RIGHT))).outcome.clipped)
    }

    @Test fun `with a selection left and right start from its edges`() {
        assertEquals(0, write(plan("abcdef", 4, 2, FieldEdit.MoveCursor(CursorTo.LEFT, 2))).selectionStart)
        assertEquals(5, write(plan("abcdef", 2, 4, FieldEdit.MoveCursor(CursorTo.RIGHT, 1))).selectionStart)
    }

    @Test fun `left, right and delete need a known cursor`() {
        assertEquals(EditOutcome(EditResult.CURSOR_UNKNOWN), stop(plan("abc", -1, edit = FieldEdit.MoveCursor(CursorTo.LEFT))))
        assertEquals(EditOutcome(EditResult.CURSOR_UNKNOWN), stop(plan("abc", 7, edit = FieldEdit.Delete(1))))
    }

    @Test fun `a cursor reported inside a surrogate pair is moved to the character's end`() {
        val w = write(plan("a😀b", 2, edit = FieldEdit.Delete(1)))
        assertEquals("ab", w.text)
        assertEquals(1, w.selectionStart)
    }

    @Test fun `select all`() {
        val w = write(plan("hello", 2, edit = FieldEdit.SelectAll))
        assertNull(w.text)
        assertEquals(0 to 5, w.selectionStart to w.selectionEnd)
        assertEquals(0 to 0, write(plan("", -1, edit = FieldEdit.SelectAll)).let { it.selectionStart to it.selectionEnd })
    }

    // ---- delete ----

    @Test fun `delete removes characters before the cursor`() {
        val w = write(plan("hello", 5, edit = FieldEdit.Delete(2)))
        assertEquals("hel", w.text)
        assertEquals(3, w.selectionStart)
        assertEquals("서역", write(plan("서울역", 2, edit = FieldEdit.Delete(1))).text)
    }

    @Test fun `delete removes a combined emoji whole`() {
        val text = "hi 👨‍👩‍👧"
        assertEquals("hi ", write(plan(text, text.length, edit = FieldEdit.Delete(1))).text)
        assertEquals("hi ", write(plan("hi 🇰🇷", 7, edit = FieldEdit.Delete(1))).text)
    }

    @Test fun `delete removes the selection, whatever the count`() {
        val w = write(plan("hello world", 5, 11, FieldEdit.Delete(1)))
        assertEquals("hello", w.text)
        assertEquals(5, w.selectionStart)
        assertTrue(w.outcome.selection)
        assertFalse(write(plan("hello", 5, edit = FieldEdit.Delete(1))).outcome.selection)
        assertEquals("", write(plan("abc", 3, 0, FieldEdit.Delete(1))).text)
    }

    @Test fun `delete stops at the start`() {
        val w = write(plan("abc", 2, edit = FieldEdit.Delete(9)))
        assertEquals("c", w.text)
        assertTrue(w.outcome.clipped)
        assertEquals(EditOutcome(EditResult.NOTHING_TO_DELETE), stop(plan("abc", 0, edit = FieldEdit.Delete(1))))
        assertEquals(EditOutcome(EditResult.NOTHING_TO_DELETE, fieldEmpty = true), stop(plan("", 0, edit = FieldEdit.Delete(1))))
    }

    @Test fun `an empty field is said to read as empty, a field with text is not`() {
        assertTrue(write(plan("", 0, edit = FieldEdit.SelectAll)).outcome.fieldEmpty)
        assertFalse(write(plan("a", 0, edit = FieldEdit.SelectAll)).outcome.fieldEmpty)
        assertFalse(stop(plan("abc", 0, edit = replace("x", "y"))).fieldEmpty)
    }

    // ---- privacy ----

    @Test fun `nothing that holds text prints it`() {
        val secret = "my private note"
        val field = Field(secret, 0, 0)
        assertFalse(field.toString().contains("private"))
        val w = FieldEdits.plan(field, replace("private", "public"))
        assertFalse(w.toString().contains("public"))
        assertFalse(w.toString().contains("private"))
        assertFalse(replace("private", "public").toString().contains("private"))
        for (o in listOf(stop(FieldEdits.plan(field, replace("absent", "x"))), (w as Plan.Write).outcome)) {
            assertFalse(o.toString().contains("note"))
        }
    }
}
