package app.tapir.agent.pilot

/** The model's judgement of the previous step. */
internal enum class Outcome { SUCCESS, FAILED, UNCLEAR, NONE }

/** Fields every action except [Action.Reply] carries. */
internal data class Meta(
    /** One line in the user's language: the status line and the log's intent. */
    val intent: String,
    val expected: String,
    val previous: Outcome,
    val previousNote: String,
    val risky: Boolean,
    val riskReason: String,
    val memo: List<String>,
)

/** One validated tool call. [label] renders it for the log in the model's own terms. */
internal sealed interface Action {
    val meta: Meta?
    val label: String

    /** Acts on the screen (and so starts the task card). */
    sealed interface Screen : Action {
        override val meta: Meta
    }

    /** Has a place on the screen (needs a screenshot to aim at). */
    sealed interface Aimed : Screen

    /** Changes the screen, so it may only come last in a batch. */
    sealed interface Changing : Screen

    data class Tap(override val meta: Meta, val at: Point, override val label: String) : Aimed
    data class LongPress(override val meta: Meta, val at: Point, override val label: String) : Aimed
    data class Swipe(
        override val meta: Meta,
        val from: Point,
        val to: Point,
        val durationMillis: Long,
        override val label: String,
    ) : Aimed

    /** [replace]: the field's whole content becomes [text] (empty: cleared). */
    data class TypeText(override val meta: Meta, val text: String, override val label: String, val replace: Boolean = false) : Screen

    /** edit_text, select_all, move_cursor, delete_text: same-screen, like typing. */
    data class EditText(override val meta: Meta, val edit: TextEditRequest, override val label: String) : Screen
    data class PressEnter(override val meta: Meta, override val label: String) : Changing
    data class Back(override val meta: Meta, override val label: String) : Changing
    data class Home(override val meta: Meta, override val label: String) : Changing
    data class OpenApp(override val meta: Meta, val app: String, override val label: String) : Changing
    data class Wait(override val meta: Meta, val seconds: Int, override val label: String) : Changing

    /** Must be the only call of a reply. */
    sealed interface Control : Action

    data class AskUser(override val meta: Meta, val question: String, val choices: List<String>, override val label: String) : Control
    data class HandOver(override val meta: Meta, val message: String, override val label: String) : Control
    data class Finish(
        override val meta: Meta,
        val success: Boolean,
        val summary: String,
        val rationale: String,
        override val label: String,
    ) : Control

    data class Reply(val text: String, override val label: String) : Control {
        override val meta: Meta? get() = null
    }
}

/** True when two actions are the same thing at (nearly) the same place. */
internal fun Action.sameAs(other: Action): Boolean = when {
    this is Action.Tap && other is Action.Tap -> at.near(other.at)
    this is Action.LongPress && other is Action.LongPress -> at.near(other.at)
    this is Action.Swipe && other is Action.Swipe -> from.near(other.from) && to.near(other.to)
    this is Action.TypeText && other is Action.TypeText -> text == other.text && replace == other.replace
    this is Action.EditText && other is Action.EditText -> edit == other.edit
    this is Action.OpenApp && other is Action.OpenApp -> app.equals(other.app, ignoreCase = true)
    this is Action.PressEnter && other is Action.PressEnter -> true
    this is Action.Back && other is Action.Back -> true
    this is Action.Home && other is Action.Home -> true
    else -> false
}

private const val SAME_PLACE = 0.02f

private fun Point.near(o: Point) = kotlin.math.abs(x - o.x) <= SAME_PLACE && kotlin.math.abs(y - o.y) <= SAME_PLACE
