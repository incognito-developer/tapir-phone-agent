package app.tapir.agent.direct.model

// The screen as the agent sees it, independent of how it was obtained. No Android types here, so
// the same model can be produced from the virtual display later and handed to the on-device model.
//
// Privacy: every class that can hold screen text overrides toString() to print shapes only, so an
// accidental log line never contains screen contents.

/** Integer rectangle in screen pixels; right/bottom exclusive. */
data class IntRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val isEmpty: Boolean get() = width <= 0 || height <= 0
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2

    fun contains(x: Float, y: Float): Boolean = !isEmpty && x >= left && x < right && y >= top && y < bottom
    fun contains(x: Int, y: Int): Boolean = contains(x.toFloat(), y.toFloat())

    /** The overlap, or null if there is none. */
    fun intersect(other: IntRect): IntRect? {
        val r = IntRect(maxOf(left, other.left), maxOf(top, other.top), minOf(right, other.right), minOf(bottom, other.bottom))
        return if (r.isEmpty) null else r
    }

    override fun toString(): String = "[$left,$top,$right,$bottom]"
}

/** Size of the screen the agent acts on, in pixels, in its current rotation. */
data class ScreenSize(val width: Int, val height: Int)

/** One finger position of a gesture, in screen pixels. */
data class GesturePoint(val x: Float, val y: Float)

/**
 * One finger's path. The finger goes down at [points].first() [startMillis] after the gesture
 * begins, moves through the points at constant speed and lifts [durationMillis] later.
 * A single point is a press held for [durationMillis].
 */
data class GestureStroke(
    val points: List<GesturePoint>,
    val durationMillis: Long,
    val startMillis: Long = 0,
) {
    val endMillis: Long get() = startMillis + durationMillis
}

enum class ElementRole(val label: String) {
    BUTTON("button"),
    TEXT_FIELD("field"),
    CHECKBOX("checkbox"),
    SWITCH("switch"),
    RADIO("radio"),
    SLIDER("slider"),
    DROPDOWN("dropdown"),
    TAB("tab"),
    LIST("list"),
    IMAGE("image"),
    WEB_VIEW("web"),
    TEXT("text"),
    GROUP("group"),
}

/**
 * One meaningful thing on screen. [number] is 1-based and only meaningful together with the
 * [ScreenSnapshot] it came from. [bounds] are the visible part of the element (clipped to its
 * window and the screen); a coordinate tap on the element goes to its center.
 *
 * [text] is the element's visible text (or, for a clickable container without its own label, the
 * joined text of its non-interactive children). It is always null for password fields.
 */
data class ScreenElement(
    val number: Int,
    val role: ElementRole,
    val text: String?,
    val description: String?,
    val hint: String?,
    val bounds: IntRect,
    val packageName: String,
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    /** Null if the element cannot be checked. */
    val checked: Boolean? = null,
    val enabled: Boolean = true,
    val focused: Boolean = false,
    val selected: Boolean = false,
    val password: Boolean = false,
    /**
     * For an input field: true multi-line (Enter adds a line), false single-line (Enter runs its
     * action); null otherwise, or unknown (web content may not say).
     */
    val multiLine: Boolean? = null,
    /** For an input field: what its input type says it is for; null otherwise or unknown. */
    val input: FieldInput? = null,
) {
    override fun toString(): String =
        "ScreenElement(#$number ${role.label} $bounds text=${text?.length ?: "-"} desc=${description?.length ?: "-"})"
}

/** What an input field is for, as its input type says (ElementListBuilder.fieldInput). */
enum class FieldInput {
    /** Text with the URI variation: an address field (a browser's address bar, a URL field). */
    ADDRESS,

    /** Text with an e-mail address variation (also a web page's e-mail field). */
    EMAIL,

    /** Any other known kind: plain text, a password, a number, a phone number, a date. */
    OTHER,
}

/** Identifies a snapshot within the session that produced it. */
data class SnapshotId(val sessionId: Long, val sequence: Long)

/**
 * A flat, numbered list of the meaningful elements on screen, in a deterministic order: windows
 * from top-most to bottom-most, and within a window the accessibility tree in pre-order.
 */
class ScreenSnapshot(
    val id: SnapshotId,
    val screen: ScreenSize,
    /** The app the user would say is "in front"; null if unknown. */
    val foregroundPackage: String?,
    val elements: List<ScreenElement>,
    /** True if the element limit was reached and later elements were left out. */
    val truncated: Boolean,
    val uptimeMillis: Long,
) {
    fun element(number: Int): ScreenElement? = elements.getOrNull(number - 1)?.takeIf { it.number == number }

    /**
     * Compact, deterministic text for a small model, e.g.
     * `1 button "Sign in" [100,1150,980,1250]`. Package is printed per element only when it
     * differs from [foregroundPackage].
     */
    fun toPromptText(): String = buildString {
        append("screen ").append(screen.width).append('x').append(screen.height)
        append(" app=").append(foregroundPackage ?: "?")
        append(" elements=").append(elements.size)
        if (truncated) append(" truncated")
        for (e in elements) {
            append('\n').append(e.number).append(' ').append(e.role.label)
            if (e.password) append(" password")
            e.text?.let { append(' ').append(quote(it)) }
            e.description?.takeIf { it != e.text }?.let { append(" desc=").append(quote(it)) }
            e.hint?.takeIf { it != e.text }?.let { append(" hint=").append(quote(it)) }
            append(' ').append(e.bounds)
            if (e.clickable && e.role != ElementRole.BUTTON) append(" click")
            if (e.longClickable) append(" longclick")
            if (e.editable && e.role != ElementRole.TEXT_FIELD) append(" edit")
            if (e.scrollable) append(" scroll")
            when (e.checked) {
                true -> append(" checked")
                false -> append(" unchecked")
                null -> Unit
            }
            if (e.focused) append(" focused")
            if (e.selected) append(" selected")
            if (!e.enabled) append(" disabled")
            if (e.packageName != foregroundPackage) append(" pkg=").append(e.packageName)
        }
    }

    override fun toString(): String =
        "ScreenSnapshot(${id.sessionId}/${id.sequence} ${screen.width}x${screen.height} elements=${elements.size} truncated=$truncated)"

    private fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
