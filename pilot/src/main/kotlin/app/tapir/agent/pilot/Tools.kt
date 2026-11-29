package app.tapir.agent.pilot

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Tool names, as the model calls them. */
internal object ToolNames {
    const val TAP = "tap"
    const val LONG_PRESS = "long_press"
    const val SWIPE = "swipe"
    const val TYPE_TEXT = "type_text"
    const val EDIT_TEXT = "edit_text"
    const val SELECT_ALL = "select_all"
    const val MOVE_CURSOR = "move_cursor"
    const val DELETE_TEXT = "delete_text"
    const val PRESS_ENTER = "press_enter"
    const val BACK = "back"
    const val HOME = "home"
    const val OPEN_APP = "open_app"
    const val WAIT = "wait"
    const val ASK_USER = "ask_user"
    const val HAND_OVER = "hand_over"
    const val FINISH = "finish"
    const val REPLY = "reply"

    /** Act on the screen; the first one starts the task card. */
    val SCREEN = setOf(TAP, LONG_PRESS, SWIPE, TYPE_TEXT, EDIT_TEXT, SELECT_ALL, MOVE_CURSOR, DELETE_TEXT, PRESS_ENTER, BACK, HOME, OPEN_APP, WAIT)

    /** Change the screen: only last in a batch. */
    val CHANGING = setOf(PRESS_ENTER, BACK, HOME, OPEN_APP, WAIT)

    /** Must be the only call of a reply. */
    val CONTROL = setOf(ASK_USER, HAND_OVER, FINISH, REPLY)

    /**
     * [CHANGING] as the rules and notes name them ("press_enter, open_app, back, home and wait"),
     * without home where it is not offered ([home] false). [lastJoin]: the word before the last one.
     */
    fun changingList(home: Boolean, lastJoin: String = " and "): String {
        val names = listOfNotNull(PRESS_ENTER, OPEN_APP, BACK, HOME.takeIf { home }, WAIT)
        return names.dropLast(1).joinToString(", ") + lastJoin + names.last()
    }
}

/**
 * Tapir's action set as tools. Every object lists all its properties as required and forbids
 * others, so strict modes accept it; values are range-checked in code ([ActionParser]), not in
 * the schema.
 */
internal object Tools {
    const val MIN_WAIT_SECONDS = 1
    const val MAX_WAIT_SECONDS = 10
    const val MIN_SWIPE_MILLIS = 100L
    const val MAX_SWIPE_MILLIS = 3_000L

    /** Upper bound of move_cursor's and delete_text's count. */
    const val MAX_EDIT_COUNT = 500

    val CURSOR_TARGETS = listOf("start", "end", "left", "right")

    /** Finger directions of a [CoordinateConvention.BOX_1000] swipe. */
    val DIRECTIONS = listOf("up", "down", "left", "right")

    /** [home] false: the screen has no home screen ([Device.noHomeScreen]), so home is not offered. */
    fun specs(convention: CoordinateConvention, home: Boolean = true): List<ToolSpec> {
        val duration = "duration_ms" to integer(
            "Duration of the drag in milliseconds, $MIN_SWIPE_MILLIS-$MAX_SWIPE_MILLIS; about 300 for a normal scroll.",
        )
        val aimed = if (convention == CoordinateConvention.BOX_1000) {
            val box = "box" to numbers(
                "The target element as [ymin, xmin, ymax, xmax] on a 0-1000 scale of the current screenshot; Tapir touches its centre.",
            )
            listOf(
                screen(ToolNames.TAP, "Tap an element on the screen.", box),
                screen(ToolNames.LONG_PRESS, "Touch and hold an element for about a second, for example to open a context menu.", box),
                screen(
                    ToolNames.SWIPE,
                    "Drag from the centre of a box in one direction across ${(Coordinates.BOX_SWIPE_DISTANCE * 100).toInt()}% of the screen, " +
                        "for example to scroll (up shows content further down).",
                    "box" to numbers("Where the drag starts, as [ymin, xmin, ymax, xmax] on a 0-1000 scale of the current screenshot."),
                    "direction" to enumOf("The direction the finger moves.", *DIRECTIONS.toTypedArray()),
                    duration,
                ),
            )
        } else {
            val pixels = convention == CoordinateConvention.PIXELS
            val xAxis = if (pixels) {
                "in pixels of the current screenshot (0 = left edge)"
            } else {
                "on a 0-1000 scale of the current screenshot (0 = left edge, 1000 = right edge)"
            }
            val yAxis = if (pixels) {
                "in pixels of the current screenshot (0 = top edge)"
            } else {
                "on a 0-1000 scale of the current screenshot (0 = top edge, 1000 = bottom edge)"
            }
            fun x(name: String = "x") = name to number("Horizontal position $xAxis.")
            fun y(name: String = "y") = name to number("Vertical position $yAxis.")
            listOf(
                screen(ToolNames.TAP, "Tap one point on the screen. Aim at the centre of the element.", x(), y()),
                screen(
                    ToolNames.LONG_PRESS,
                    "Touch and hold one point for about a second, for example to open a context menu.",
                    x(), y(),
                ),
                screen(
                    ToolNames.SWIPE,
                    "Drag from one point to another, for example to scroll (drag upwards to see content further down) or to move a slider.",
                    x("x1"), y("y1"), x("x2"), y("y2"),
                    duration,
                ),
            )
        }
        return aimed + listOfNotNull(
            screen(
                ToolNames.TYPE_TEXT,
                "Type text into the focused input field (tap the field first). Without replace, the text goes in at the cursor " +
                    "and replaces any selected text. With replace, the field's whole content becomes the text; empty text with " +
                    "replace clears the field. A line break in the text is always just a line break in the text: it never " +
                    "submits, searches or sends (that is press_enter). To change text already in a field, use replace or edit_text; " +
                    "never tap the on-screen keyboard's keys (backspace, arrows, letters) to edit. Never for passwords, PINs, " +
                    "one-time codes or card numbers.",
                "text" to string("The text to type; may be empty only with replace."),
                "replace" to boolean("True: the field's whole content becomes text. False: insert at the cursor."),
            ),
            screen(
                ToolNames.EDIT_TEXT,
                "Change one piece of the focused field's text without retyping the rest: find is replaced with replace_with " +
                    "(empty replace_with deletes it). find must be the field's text exactly as the screenshot shows it, long " +
                    "enough to match only one place; if it matches several, nothing changes and the result says how many, so " +
                    "send it again with occurrence. The cursor ends after the change. You are never shown the field's text.",
                "find" to string("The text to change, exactly as in the field."),
                "replace_with" to string("The new text; empty to delete find."),
                "occurrence" to string("Empty when find occurs once; otherwise which match counting from 1 (\"2\"), or \"all\"."),
            ),
            screen(
                ToolNames.SELECT_ALL,
                "Select all text in the focused field; a following type_text replaces it and delete_text deletes it. Prefer " +
                    "type_text with replace, which does both in one step.",
            ),
            screen(
                ToolNames.MOVE_CURSOR,
                "Move the cursor in the focused field: to the start or end of the text, or left or right by count characters " +
                    "(with text selected, from the selection's start or end). For when type_text with replace and edit_text are " +
                    "refused, or to edit right where you just tapped. Use count instead of repeating the call.",
                "to" to enumOf("Where the cursor goes.", *CURSOR_TARGETS.toTypedArray()),
                "count" to integer("Characters to move for left and right, 1-$MAX_EDIT_COUNT; 1 for start and end."),
            ),
            screen(
                ToolNames.DELETE_TEXT,
                "Delete count characters before the cursor in the focused field, or the selected text if there is a selection " +
                    "(then count does not matter). For when edit_text is refused, or right where you just tapped; prefer edit_text " +
                    "when you can name the text.",
                "count" to integer("How many characters, 1-$MAX_EDIT_COUNT; an emoji or a letter with its accent is one."),
            ),
            screen(
                ToolNames.PRESS_ENTER,
                "Press Enter on the focused input field: submits a search or a form, sends a message, or goes to the address typed " +
                    "- whatever the keyboard's action key (Search, Go, Send, Done) would do. The field decides: a single-line field " +
                    "runs its action (search, go, send, next); a multi-line field gets a new line (tap the send button instead); a " +
                    "web page does whatever it does on Enter. Use it after type_text; never put a line break into type_text to submit.",
            ),
            screen(ToolNames.BACK, "Press the system Back button."),
            if (home) screen(ToolNames.HOME, "Go to the home screen.") else null,
            screen(
                ToolNames.OPEN_APP,
                "Open an installed app.",
                "app" to string("The app's name as shown under its icon, or its package name."),
            ),
            screen(
                ToolNames.WAIT,
                "Wait, then look at the screen again. Use it while the screen is loading or animating, or to look at the screen without acting.",
                "seconds" to integer("How long to wait, $MIN_WAIT_SECONDS-$MAX_WAIT_SECONDS."),
            ),
            control(
                ToolNames.ASK_USER,
                "Ask the user a question and wait for the answer: when the request is unclear, when a choice belongs to the user, " +
                    "or when the screen asks for something the request does not cover. Must be the only call in its reply.",
                "question" to string("The question, in the user's language."),
                "choices" to strings("Short suggested answers in the user's language; empty for a free answer."),
            ),
            control(
                ToolNames.HAND_OVER,
                "Give the screen to the user and wait until they hand it back: for logins, passwords, PINs, one-time codes, " +
                    "payment details, a black (protected) screen, or anything else only the user should do. Must be the only call in its reply.",
                "message" to string("What the user should do, in the user's language."),
            ),
            control(
                ToolNames.FINISH,
                "End the task, whether it is done or cannot be done. Must be the only call in its reply.",
                "success" to boolean("True only if the screen shows that the request was fulfilled."),
                "summary" to string("For the user, in their language: what was done and the result, or why it could not be done."),
                "rationale" to string("What on the screen shows the result."),
            ),
            tool(
                ToolNames.REPLY,
                "Answer the user in the chat without using the screen: for greetings, questions you can answer, or remarks. " +
                    "During a task it does not end the task. Must be the only call in its reply.",
                listOf("text" to string("The reply, in the user's language.")),
            ),
        )
    }

    private fun screen(name: String, description: String, vararg own: Pair<String, JsonObject>) =
        tool(name, description, own.toList() + COMMON_SCREEN)

    private fun control(name: String, description: String, vararg own: Pair<String, JsonObject>) =
        tool(name, description, own.toList() + COMMON_CONTROL)

    private fun tool(name: String, description: String, properties: List<Pair<String, JsonObject>>) = ToolSpec(
        name = name,
        description = description,
        inputSchema = buildJsonObject {
            put("type", "object")
            put("properties", JsonObject(properties.toMap()))
            put("required", JsonArray(properties.map { JsonPrimitive(it.first) }))
            put("additionalProperties", false)
        },
    )

    private val INTENT = "intent" to string(
        "What this action is for, as one short sentence in the user's language. Shown to the user as the status line.",
    )
    private val PREVIOUS = listOf(
        "previous_outcome" to enumOf(
            "Your judgement, from the screenshots, of whether your previous step worked; none if there was no previous step.",
            "success", "failed", "unclear", "none",
        ),
        "previous_note" to string("A few words on what the previous step led to; may be empty."),
    )
    private val MEMO = "memo" to strings(
        "Facts from the screen to remember for later steps (names, numbers, prices, addresses); empty if none.",
    )

    private val COMMON_SCREEN: List<Pair<String, JsonObject>> = listOf(
        INTENT,
        "expected" to string("What the screen should show after this action."),
    ) + PREVIOUS + listOf(
        "risky" to boolean(
            "True if this action pays, orders, sends, posts, deletes, installs, grants a permission, places a call " +
                "or changes an account. Tapir then asks the user before doing it.",
        ),
        "risk_reason" to string("Why the action is risky, in the user's language; empty if it is not."),
        MEMO,
    )

    private val COMMON_CONTROL: List<Pair<String, JsonObject>> = listOf(INTENT) + PREVIOUS + MEMO

    private fun typed(type: String, description: String) = buildJsonObject {
        put("type", type)
        put("description", description)
    }

    private fun string(description: String) = typed("string", description)
    private fun number(description: String) = typed("number", description)
    private fun integer(description: String) = typed("integer", description)
    private fun boolean(description: String) = typed("boolean", description)

    private fun numbers(description: String) = buildJsonObject {
        put("type", "array")
        put("description", description)
        put("items", buildJsonObject { put("type", "number") })
    }

    private fun strings(description: String) = buildJsonObject {
        put("type", "array")
        put("description", description)
        put("items", buildJsonObject { put("type", "string") })
    }

    private fun enumOf(description: String, vararg values: String) = buildJsonObject {
        put("type", "string")
        put("description", description)
        put("enum", JsonArray(values.map(::JsonPrimitive)))
    }
}
