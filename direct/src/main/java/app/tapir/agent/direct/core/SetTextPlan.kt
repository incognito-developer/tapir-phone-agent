package app.tapir.agent.direct.core

import app.tapir.agent.direct.TextMode

/**
 * What ACTION_SET_TEXT writes into a field, decided before anything is written. Pure (unit-tested).
 *
 * A field marked as a password is never written, in either mode and also while it is empty:
 * passwords are the user's (PasswordInsertUnsupported).
 */
internal object SetTextPlan {
    /** The field's new content; [cursor]: where the cursor goes afterwards (-1: left to the field). */
    data class Write(val text: String, val cursor: Int)

    /**
     * [empty]: the field shows its hint or has no text ([current] is then not its content).
     * INSERT replaces the selection [selectionStart]..[selectionEnd], or appends when the
     * selection is unknown or out of range; REPLACE makes [text] the whole content.
     */
    fun plan(
        mode: TextMode,
        password: Boolean,
        empty: Boolean,
        current: String?,
        selectionStart: Int,
        selectionEnd: Int,
        text: String,
    ): DirectResult<Write> {
        if (password) return DirectResult.Refused(Refusal.PasswordInsertUnsupported)
        return when (mode) {
            TextMode.REPLACE -> DirectResult.Ok(Write(text, -1))
            TextMode.INSERT -> {
                val cur = if (empty) "" else current.orEmpty()
                val s = selectionStart
                val e = selectionEnd
                val (a, b) = if (s in 0..cur.length && e in 0..cur.length) minOf(s, e) to maxOf(s, e) else cur.length to cur.length
                DirectResult.Ok(Write(cur.substring(0, a) + text + cur.substring(b), a + text.length))
            }
        }
    }
}
