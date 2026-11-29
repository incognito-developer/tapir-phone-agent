package app.tapir.agent.pilot

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.abs
import kotlin.math.roundToLong

/** A finite number (a numeric string counts; "NaN", "Infinity", true and the like do not). */
private fun JsonPrimitive.number(): Double? = doubleOrNull?.takeIf { it.isFinite() }

internal sealed interface Parsed {
    data class Ok(val action: Action) : Parsed

    /** [problem]: an English sentence for the model. */
    data class Invalid(val problem: String) : Parsed
}

/**
 * Turns tool calls into [Action]s. Lenient where nothing can go wrong (absent notes, memo or risk
 * fields default to empty; numbers and booleans may arrive as strings); strict where it matters
 * (an unknown tool, a missing or empty intent, target or text, a position off the screenshot, a
 * value out of range).
 *
 * @param image the size of the current screenshot; null when there is none to aim at.
 */
internal class ActionParser(private val convention: CoordinateConvention, private val image: ScreenSize?) {

    fun parse(call: ToolCall): Parsed = try {
        call.argumentsProblem?.let { invalid("$it. Send the call again with all its fields.") }
        Parsed.Ok(build(call.name, Args(call.arguments)))
    } catch (e: InvalidArgs) {
        Parsed.Invalid("${call.name}: ${e.message}")
    }

    private fun build(name: String, a: Args): Action = when (name) {
        ToolNames.TAP -> target(a).let { (p, l) -> Action.Tap(a.screenMeta(), p, "tap($l)") }
        ToolNames.LONG_PRESS -> target(a).let { (p, l) -> Action.LongPress(a.screenMeta(), p, "long_press($l)") }
        ToolNames.SWIPE -> {
            val meta = a.screenMeta()
            val ms = a.optNumber("duration_ms")?.roundToLong() ?: DEFAULT_SWIPE_MILLIS
            if (ms !in Tools.MIN_SWIPE_MILLIS..Tools.MAX_SWIPE_MILLIS) {
                invalid("duration_ms = $ms is outside ${Tools.MIN_SWIPE_MILLIS}-${Tools.MAX_SWIPE_MILLIS}.")
            }
            if (convention == CoordinateConvention.BOX_1000) {
                val (from, l) = box(a)
                val direction = a.requiredString("direction").lowercase()
                val to = Coordinates.swipeEnd(from, direction)
                    ?: invalid("direction must be one of ${Tools.DIRECTIONS.joinToString()}.")
                Action.Swipe(meta, from, to, ms, "swipe($l $direction, ${ms}ms)")
            } else {
                val (from, l1) = point(a, "x1", "y1")
                val (to, l2) = point(a, "x2", "y2")
                Action.Swipe(meta, from, to, ms, "swipe($l1 -> $l2, ${ms}ms)")
            }
        }
        ToolNames.TYPE_TEXT -> {
            val meta = a.screenMeta()
            val replace = a.optBoolean("replace") ?: false
            val text = a.plainString("text", allowBlank = true)
            if (text.isEmpty() && !replace) invalid("\"text\" is empty (to clear the field, set replace to true).")
            if (text.length > MAX_TEXT) invalid("\"text\" is longer than $MAX_TEXT characters.")
            Action.TypeText(meta, text, if (replace) "type_text(replace, ${quote(text)})" else "type_text(${quote(text)})", replace)
        }
        ToolNames.EDIT_TEXT -> {
            val meta = a.screenMeta()
            // Whitespace is kept as sent: it is part of what is matched and of what is written.
            val find = a.plainString("find", allowBlank = true)
            if (find.isEmpty()) invalid("\"find\" is empty.")
            // Required although it may be empty: a missing replace_with must not delete find.
            val with = a.plainString("replace_with", allowBlank = true)
            if (find.length > MAX_TEXT || with.length > MAX_TEXT) invalid("\"find\" and \"replace_with\" may have at most $MAX_TEXT characters.")
            val occurrence = occurrence(a.optString("occurrence"))
            val which = when (occurrence) {
                Occurrence.Only -> ""
                Occurrence.All -> ", all"
                is Occurrence.Nth -> ", #${occurrence.n}"
            }
            Action.EditText(meta, TextEditRequest.Replace(find, with, occurrence), "edit_text(${quote(find)} -> ${quote(with)}$which)")
        }
        ToolNames.SELECT_ALL -> Action.EditText(a.screenMeta(), TextEditRequest.SelectAll, "select_all")
        ToolNames.MOVE_CURSOR -> {
            val meta = a.screenMeta()
            val raw = a.requiredString("to").lowercase()
            val to = when (raw) {
                "start" -> CursorTarget.START
                "end" -> CursorTarget.END
                "left" -> CursorTarget.LEFT
                "right" -> CursorTarget.RIGHT
                else -> invalid("\"to\" must be one of ${Tools.CURSOR_TARGETS.joinToString()}.")
            }
            val relative = to == CursorTarget.LEFT || to == CursorTarget.RIGHT
            val count = if (relative) count(a, required = false) else 1
            Action.EditText(meta, TextEditRequest.MoveCursor(to, count), if (relative) "move_cursor($raw $count)" else "move_cursor($raw)")
        }
        ToolNames.DELETE_TEXT -> {
            val meta = a.screenMeta()
            val count = count(a, required = true)
            Action.EditText(meta, TextEditRequest.Delete(count), "delete_text($count)")
        }
        ToolNames.PRESS_ENTER -> Action.PressEnter(a.screenMeta(), "press_enter")
        ToolNames.BACK -> Action.Back(a.screenMeta(), "back")
        ToolNames.HOME -> Action.Home(a.screenMeta(), "home")
        ToolNames.OPEN_APP -> {
            val app = a.plainString("app")
            Action.OpenApp(a.screenMeta(), app, "open_app(${quote(app)})")
        }
        ToolNames.WAIT -> {
            val meta = a.screenMeta()
            val s = a.requiredNumber("seconds")
            if (s < Tools.MIN_WAIT_SECONDS || s > Tools.MAX_WAIT_SECONDS) {
                invalid("seconds = ${format(s)} is outside ${Tools.MIN_WAIT_SECONDS}-${Tools.MAX_WAIT_SECONDS}.")
            }
            val whole = s.roundToLong().toInt().coerceIn(Tools.MIN_WAIT_SECONDS, Tools.MAX_WAIT_SECONDS)
            Action.Wait(meta, whole, "wait(${whole}s)")
        }
        ToolNames.ASK_USER -> {
            val meta = a.controlMeta()
            val (question, recovered) = question(a.requiredString("question"))
            val given = a.shownList("choices")
            if (given.size > MAX_CHOICES) invalid("at most $MAX_CHOICES choices.")
            // Choices that leaked into the question count only when the real argument is empty.
            val choices = given.ifEmpty { recovered.orEmpty() }
            Action.AskUser(meta, question, choices, "ask_user(${quote(question)})")
        }
        ToolNames.HAND_OVER -> {
            val meta = a.controlMeta()
            Action.HandOver(meta, a.shownString("message"), "hand_over")
        }
        ToolNames.FINISH -> {
            val meta = a.controlMeta()
            val success = a.requiredBoolean("success")
            Action.Finish(meta, success, a.shownString("summary"), a.shownOpt("rationale"), "finish(${if (success) "success" else "not done"})")
        }
        ToolNames.REPLY -> Action.Reply(a.shownString("text"), "reply")
        else -> invalid("unknown tool.")
    }

    /**
     * ask_user's question, and the choices that leaked into it, if any ([LeakedMarkup]): cut at
     * the first marker, the rest read as the call's other parameters. Markup whose rest cannot be
     * read cleanly makes the call invalid: nothing of it reaches the user.
     */
    private fun question(raw: String): Pair<String, List<String>?> {
        val split = LeakedMarkup.split(raw, "question") ?: return raw to null
        val question = split.before.trim()
        val params = LeakedMarkup.parameters(split.rest, "question") ?: invalid(LEAKED_QUESTION)
        if (question.isEmpty()) invalid(LEAKED_QUESTION)
        val recovered = params["choices"]?.let { LeakedMarkup.choices(it, MAX_CHOICES) ?: invalid(LEAKED_QUESTION) }
        return question to recovered
    }

    /** "" = it must match once; "all"; or a whole number from 1. */
    private fun occurrence(raw: String): Occurrence {
        val v = raw.trim().lowercase()
        if (v.isEmpty()) return Occurrence.Only
        if (v == "all") return Occurrence.All
        val n = v.toDoubleOrNull()?.takeIf { it.isFinite() && it == Math.floor(it) && it >= 1 && it <= Tools.MAX_EDIT_COUNT }
            ?: invalid("\"occurrence\" must be empty, a whole number from 1, or \"all\".")
        return Occurrence.Nth(n.toInt())
    }

    private fun count(a: Args, required: Boolean): Int {
        val v = if (required) a.requiredNumber("count") else a.optNumber("count") ?: 1.0
        if (v != Math.floor(v) || v < 1 || v > Tools.MAX_EDIT_COUNT) {
            invalid("count = ${format(v)} must be a whole number from 1 to ${Tools.MAX_EDIT_COUNT}.")
        }
        return v.toInt()
    }

    private fun target(a: Args): Pair<Point, String> =
        if (convention == CoordinateConvention.BOX_1000) box(a) else point(a, "x", "y")

    /** The centre of a validated `box` and its log label. */
    private fun box(a: Args): Pair<Point, String> {
        image ?: invalid(NO_IMAGE)
        val v = a.numberList("box")
        if (v.size != 4) invalid("\"box\" must be [ymin, xmin, ymax, xmax] (4 numbers).")
        val (ymin, xmin, ymax, xmax) = v
        val centre = Coordinates.boxCentre(ymin, xmin, ymax, xmax)
            ?: invalid("box ${v.joinToString(", ", "[", "]") { format(it) }} must lie within 0-1000 with ymin <= ymax and xmin <= xmax.")
        return centre to v.joinToString(", ", "[", "]") { format(it) }
    }

    /** A validated point and its log label in the model's own numbers. */
    private fun point(a: Args, xKey: String, yKey: String): Pair<Point, String> {
        val size = image ?: invalid(NO_IMAGE)
        val x = a.requiredNumber(xKey)
        val y = a.requiredNumber(yKey)
        val fx = Coordinates.toFraction(x, convention, size.width) ?: invalid(offImage(xKey, x, size.width))
        val fy = Coordinates.toFraction(y, convention, size.height) ?: invalid(offImage(yKey, y, size.height))
        return Point(fx, fy) to "${format(x)}, ${format(y)}"
    }

    private fun offImage(key: String, value: Double, extent: Int): String {
        val max = if (convention == CoordinateConvention.PIXELS) extent else 1000
        return "$key = ${format(value)} is outside the screenshot (0-$max)."
    }

    private fun Args.screenMeta() = Meta(
        intent = shownString("intent"),
        expected = shownOpt("expected"),
        previous = outcome(),
        previousNote = shownOpt("previous_note"),
        risky = optBoolean("risky") ?: false,
        riskReason = shownOpt("risk_reason"),
        memo = memo(),
    )

    private fun Args.controlMeta() = Meta(
        intent = shownString("intent"),
        expected = "",
        previous = outcome(),
        previousNote = shownOpt("previous_note"),
        risky = false,
        riskReason = "",
        memo = memo(),
    )

    /** Memo facts, each cut at leaked markup; empty ones dropped. */
    private fun Args.memo() = stringList("memo").map { LeakedMarkup.cut(it, "memo") }.filter(String::isNotEmpty)

    private fun Args.outcome(): Outcome {
        val raw = optString("previous_outcome").lowercase()
        return Outcome.entries.firstOrNull { it.name.lowercase() == raw } ?: Outcome.NONE
    }

    /** Typed access to a call's arguments; JSON null counts as absent. */
    private class Args(private val o: JsonObject) {
        private fun prim(key: String): JsonPrimitive? = when (val v = o[key]) {
            null, JsonNull -> null
            is JsonPrimitive -> v
            else -> invalid("\"$key\" has the wrong type.")
        }

        fun requiredString(key: String, allowBlank: Boolean = false): String {
            val s = (prim(key) ?: invalid("\"$key\" is missing.")).content
            if (!allowBlank && s.isBlank()) invalid("\"$key\" is empty.")
            return if (allowBlank) s else s.trim()
        }

        fun optString(key: String): String = prim(key)?.content?.trim().orEmpty()

        /**
         * Text the user may read (a reply, a summary, a question, an intent): cut at leaked
         * tool-call markup ([LeakedMarkup]); nothing left makes the call invalid.
         */
        fun shownString(key: String): String =
            LeakedMarkup.cut(requiredString(key), key).ifEmpty { invalid(leaked(key)) }

        /** [shownString] for an optional field: "" when absent or nothing is left. */
        fun shownOpt(key: String): String = LeakedMarkup.cut(optString(key), key)

        /** [shownString] for each entry of a list; an entry that is markup only makes the call invalid. */
        fun shownList(key: String): List<String> = stringList(key).map(String::trim).filter(String::isNotEmpty)
            .map { LeakedMarkup.cut(it, key).ifEmpty { invalid(leaked(key)) } }

        /** Text that acts (typed, matched, an app's name): leaked markup is never repaired, the call is invalid. */
        fun plainString(key: String, allowBlank: Boolean = false): String =
            requiredString(key, allowBlank).also { if (LeakedMarkup.has(it, key)) invalid(leaked(key)) }

        fun requiredNumber(key: String): Double {
            val p = prim(key) ?: invalid("\"$key\" is missing.")
            return p.number() ?: invalid("\"$key\" must be a number.")
        }

        fun optNumber(key: String): Double? {
            val p = prim(key) ?: return null
            return p.number() ?: invalid("\"$key\" must be a number.")
        }

        fun requiredBoolean(key: String): Boolean {
            val p = prim(key) ?: invalid("\"$key\" is missing.")
            return p.booleanOrNull ?: invalid("\"$key\" must be true or false.")
        }

        fun optBoolean(key: String): Boolean? {
            val p = prim(key) ?: return null
            return p.booleanOrNull ?: invalid("\"$key\" must be true or false.")
        }

        fun numberList(key: String): List<Double> = when (val v = o[key]) {
            null, JsonNull -> invalid("\"$key\" is missing.")
            is JsonArray -> v.map { (it as? JsonPrimitive)?.number() ?: invalid("\"$key\" must be a list of numbers.") }
            else -> invalid("\"$key\" must be a list of numbers.")
        }

        fun stringList(key: String): List<String> = when (val v = o[key]) {
            null, JsonNull -> emptyList()
            is JsonArray -> v.map { (it as? JsonPrimitive)?.content ?: invalid("\"$key\" must be a list of strings.") }
            else -> invalid("\"$key\" must be a list of strings.")
        }
    }

    private class InvalidArgs(message: String) : Exception(message)

    companion object {
        const val MAX_TEXT = 500
        const val MAX_CHOICES = 6
        const val DEFAULT_SWIPE_MILLIS = 300L
        private const val NO_IMAGE = "there is no current screenshot to aim at (the screen has not been seen yet or is black)."

        private fun invalid(message: String): Nothing = throw InvalidArgs(message)

        /** A field with tool-call markup in it, for the model. */
        fun leaked(key: String) = "\"$key\" contains tool-call markup (such as </$key> or <parameter name=\"...\">). " +
            "Every argument is its own field with plain text only: no markup inside an argument. Send the call again."

        const val LEAKED_QUESTION = "\"question\" contains tool-call markup (such as </question> or <parameter name=\"choices\">) " +
            "that could not be read. question and choices must be separate arguments (choices is a list of strings), " +
            "and no argument may contain markup. Send the call again."

        fun format(v: Double): String {
            val r = (v * 10).roundToLong() / 10.0
            return if (abs(r - r.roundToLong()) < 1e-9) r.roundToLong().toString() else r.toString()
        }

        fun quote(s: String): String {
            val oneLine = s.replace('\n', ' ')
            return "\"" + (if (oneLine.length > 40) oneLine.take(40) + "…" else oneLine) + "\""
        }
    }
}
