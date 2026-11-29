package app.tapir.agent.hand.elements

// Android-free model of "what is on the screen" as a compact numbered list for the agent, plus
// the pure logic for building it and for editing a text field's content. No android.* imports:
// the hand fills [RawNode]s from AccessibilityNodeInfo, and everything here is unit-tested on the
// JVM. The shape follows the `direct` module's ScreenModel (numbered elements with role, text,
// description, hint, bounds, flags and package); the app adapts it onto its ScreenReading.
//
// Privacy: toString() of everything that can hold screen text prints shapes only, so an
// accidental log line never contains screen contents.

/** Rectangle in display pixels; right/bottom exclusive. */
data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val isEmpty: Boolean get() = width <= 0 || height <= 0
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2

    fun contains(x: Int, y: Int): Boolean = !isEmpty && x >= left && x < right && y >= top && y < bottom

    /** The overlap, or null if there is none. */
    fun intersect(other: Bounds): Bounds? {
        val r = Bounds(maxOf(left, other.left), maxOf(top, other.top), minOf(right, other.right), minOf(bottom, other.bottom))
        return if (r.isEmpty) null else r
    }

    override fun toString(): String = "[$left,$top,$right,$bottom]"

    /** The part inside a [w] x [h] display, or null if nothing of it is. */
    fun clippedTo(w: Int, h: Int): Bounds? {
        val c = Bounds(left.coerceIn(0, w), top.coerceIn(0, h), right.coerceIn(0, w), bottom.coerceIn(0, h))
        return if (c.isEmpty) null else c
    }
}

enum class ElementRole(val label: String) {
    BUTTON("button"),
    INPUT("input"),
    CHECKBOX("checkbox"),
    SWITCH("switch"),
    IMAGE("image"),
    LIST("list"),
    TEXT("text"),
    OTHER("element"),
}

/**
 * One numbered element. [number] is 1-based and is what the agent refers to; it is only
 * meaningful together with the [ScreenElements] reading it came from.
 */
data class ScreenElement(
    val number: Int,
    val role: ElementRole,
    /** Visible text, else content description, else hint; never a password's text. May be empty. */
    val label: String,
    val bounds: Bounds,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val focused: Boolean = false,
    /** null = not checkable. */
    val checked: Boolean? = null,
    val enabled: Boolean = true,
    // ---- added with screen reading on the virtual display (all optional) ----
    /** The element's own text; always null for a password field. */
    val text: String? = null,
    val description: String? = null,
    val hint: String? = null,
    /** Package of the window the element is in; null if unknown. */
    val packageName: String? = null,
    val longClickable: Boolean = false,
    val selected: Boolean = false,
    /** A password field: [text] is null and [label] never holds its content. */
    val password: Boolean = false,
    /** For an input field: true multi-line, false single-line; null otherwise or unknown ([fieldLines]). */
    val multiLine: Boolean? = null,
    /** For an input field: what its input type says it is for; null otherwise or unknown ([fieldInput]). */
    val input: FieldInput? = null,
) {
    override fun toString(): String =
        "ScreenElement(#$number ${role.label} $bounds label=${label.length} text=${text?.length ?: "-"})"

    /** e.g. `3. input "검색" (540,210) focused` */
    fun render(): String = buildString {
        append(number).append(". ").append(role.label)
        if (label.isNotEmpty()) append(" \"").append(label.replace("\"", "'")).append('"')
        append(" (").append(bounds.centerX).append(',').append(bounds.centerY).append(')')
        if (focused) append(" focused")
        when (checked) {
            true -> append(" checked")
            false -> append(" unchecked")
            null -> {}
        }
        if (scrollable && role != ElementRole.LIST) append(" scrollable")
        if (!enabled) append(" disabled")
    }
}

/**
 * The numbered list for one display at one moment. A reading from the hand carries its
 * [readingId]; element operations name it and are refused once it is stale (a newer reading, or
 * any input on the display since).
 */
data class ScreenElements(
    val displayId: Int,
    val width: Int,
    val height: Int,
    val elements: List<ScreenElement>,
    /** True if more elements were found than [ScreenElementCollector.collect]'s limit. */
    val truncated: Boolean = false,
    /** 0 for lists not produced by the hand's screen reading. */
    val readingId: Long = 0,
    /** The app the user would call "in front" on this display; null if unknown. */
    val foregroundPackage: String? = null,
) {
    operator fun get(number: Int): ScreenElement? = elements.getOrNull(number - 1)?.takeIf { it.number == number }

    override fun toString(): String =
        "ScreenElements(display=$displayId reading=$readingId ${width}x$height elements=${elements.size} truncated=$truncated)"

    fun render(): String = buildString {
        append("screen ").append(width).append('x').append(height).append(", ")
        append(elements.size).append(if (elements.size == 1) " element" else " elements")
        if (truncated) append(" (more not shown)")
        for (e in elements) append('\n').append(e.render())
    }
}

/**
 * What the hand reads from one accessibility node, Android-free. [children] and [indexInParent]
 * are filled for trees (ElementTreeBuilder); the flat [ScreenElementCollector] ignores them.
 */
data class RawNode(
    val className: String?,
    val text: String?,
    val contentDescription: String?,
    val hint: String? = null,
    val bounds: Bounds,
    val visible: Boolean = true,
    val isPassword: Boolean = false,
    /** The field shows its hint, so [text] is the hint, not content. */
    val showingHint: Boolean = false,
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val focused: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val enabled: Boolean = true,
    val selected: Boolean = false,
    /** AccessibilityNodeInfo.isMultiLine. */
    val multiLine: Boolean = false,
    /** AccessibilityNodeInfo.getInputType (android.text.InputType flags); 0 when not said. */
    val inputType: Int = 0,
    /** Live child index in the parent, for finding the node again. */
    val indexInParent: Int = 0,
    val children: List<RawNode> = emptyList(),
) {
    override fun toString(): String = "RawNode(${className?.substringAfterLast('.')} $bounds children=${children.size})"
}

/**
 * What kind of input field an editable node is, for what Enter does there: true = multi-line
 * (Enter adds a line), false = single-line (Enter runs the field's action), null = not a field,
 * or unknown: inside web content a "false" may only mean the page did not say. Pure.
 */
fun fieldLines(editable: Boolean, multiLine: Boolean, inWebContent: Boolean): Boolean? = when {
    !editable -> null
    multiLine -> true
    inWebContent -> null
    else -> false
}

/** What an input field is for, as its input type says ([fieldInput]). */
enum class FieldInput {
    /** Text with the URI variation: an address field (a browser's address bar, a URL field). */
    ADDRESS,

    /** Text with an e-mail address variation (also a web page's e-mail field). */
    EMAIL,

    /** Any other known kind: plain text, a password, a number, a phone number, a date. */
    OTHER,
}

/**
 * What an editable node's input type ([RawNode.inputType], android.text.InputType flags) says it
 * is for; null when not a field, or unknown: no input type, or a web page's text field (its
 * variation says only that it is on a web page). Pure.
 */
fun fieldInput(editable: Boolean, inputType: Int): FieldInput? {
    if (!editable || inputType == 0) return null
    if (inputType and InputTypeBits.CLASS_MASK != InputTypeBits.CLASS_TEXT) return FieldInput.OTHER
    return when (inputType and InputTypeBits.VARIATION_MASK) {
        InputTypeBits.VARIATION_URI -> FieldInput.ADDRESS
        InputTypeBits.VARIATION_EMAIL_ADDRESS, InputTypeBits.VARIATION_WEB_EMAIL_ADDRESS -> FieldInput.EMAIL
        InputTypeBits.VARIATION_WEB_EDIT_TEXT -> null
        else -> FieldInput.OTHER
    }
}

/** The android.text.InputType values [fieldInput] reads (copied, so the code stays Android-free). */
internal object InputTypeBits {
    const val CLASS_MASK = 0x0f
    const val CLASS_TEXT = 0x01
    const val VARIATION_MASK = 0xff0
    const val VARIATION_URI = 0x10
    const val VARIATION_EMAIL_ADDRESS = 0x20
    const val VARIATION_WEB_EDIT_TEXT = 0xa0
    const val VARIATION_WEB_EMAIL_ADDRESS = 0xd0
}

/** A web view (or Chrome's page, which reports the same class): its fields may not report their kind. */
fun isWebContent(className: String?) = className == "android.webkit.WebView"

/** Direction of [app.tapir.agent.hand.screen.VirtualScreen.scrollElement]: towards which content (DOWN = later content). */
enum class ScrollDirection { UP, DOWN, LEFT, RIGHT }

/** How text is entered into a field. */
enum class TextMode {
    /** At the cursor, replacing a selection; appended if the cursor is unknown. */
    INSERT,
    /** The field's whole content becomes the text. */
    REPLACE,
}

/** What happened to entered text. */
enum class TextOutcome {
    /** The field now holds exactly the intended content. */
    APPLIED,
    /** A password field: applied, but its masked content cannot be checked. */
    APPLIED_UNVERIFIED,
    /** The field took the text but changed it (formatting, length limit, filtering). */
    CHANGED_BY_FIELD,
}

/** How an element operation was carried out. */
enum class ElementActionPath {
    /** An accessibility node action on the element. */
    NODE_ACTION,
    /** A touch gesture on the element's bounds, on the virtual display only. */
    COORDINATES,
}

object ScreenElementCollector {
    const val DEFAULT_MAX_LABEL = 80
    const val DEFAULT_MAX_ELEMENTS = 200
    const val PASSWORD_LABEL = "(password)"

    /**
     * Keeps visible nodes that are on the display and either interactive or labelled, clips them
     * to the display, drops exact duplicates (same role, label and bounds: a clickable container
     * and its only child), sorts them in reading order (top, then left) and numbers them 1..n.
     * Passwords never contribute text.
     */
    fun collect(
        displayId: Int,
        width: Int,
        height: Int,
        nodes: List<RawNode>,
        maxLabel: Int = DEFAULT_MAX_LABEL,
        maxElements: Int = DEFAULT_MAX_ELEMENTS,
    ): ScreenElements {
        data class Candidate(val role: ElementRole, val label: String, val bounds: Bounds, val node: RawNode)

        val seen = HashSet<Triple<ElementRole, String, Bounds>>()
        val candidates = ArrayList<Candidate>()
        for (n in nodes) {
            if (!n.visible) continue
            val b = n.bounds.clippedTo(width, height) ?: continue
            val label = labelOf(n, maxLabel)
            val interactive = n.clickable || n.longClickable || n.editable || n.scrollable || n.checkable
            if (!interactive && label.isEmpty()) continue
            val role = roleOf(n, label)
            if (!seen.add(Triple(role, label, b))) continue
            candidates += Candidate(role, label, b, n)
        }
        val ordered = candidates.withIndex()
            .sortedWith(compareBy({ it.value.bounds.top }, { it.value.bounds.left }, { it.index }))
            .map { it.value }
        val kept = ordered.take(maxElements.coerceAtLeast(0))
        val elements = kept.mapIndexed { i, c ->
            ScreenElement(
                number = i + 1,
                role = c.role,
                label = c.label,
                bounds = c.bounds,
                clickable = c.node.clickable || c.node.longClickable,
                editable = c.node.editable,
                scrollable = c.node.scrollable,
                focused = c.node.focused,
                checked = if (c.node.checkable) c.node.checked else null,
                enabled = c.node.enabled,
            )
        }
        return ScreenElements(displayId, width, height, elements, truncated = ordered.size > kept.size)
    }

    /** Text, else content description, else hint; whitespace collapsed, cut to [max] chars. */
    fun labelOf(n: RawNode, max: Int = DEFAULT_MAX_LABEL): String {
        val raw = when {
            n.isPassword -> return PASSWORD_LABEL
            n.showingHint -> n.contentDescription.orEmpty().ifBlank { n.hint ?: n.text.orEmpty() }
            else -> n.text.orEmpty().ifBlank { n.contentDescription.orEmpty().ifBlank { n.hint.orEmpty() } }
        }
        return shorten(raw.trim().replace(Regex("\\s+"), " "), max)
    }

    fun roleOf(n: RawNode, label: String): ElementRole {
        val cls = n.className.orEmpty().substringAfterLast('.')
        return when {
            n.editable || cls.endsWith("EditText") -> ElementRole.INPUT
            n.checkable && (cls.contains("Switch") || cls.contains("Toggle")) -> ElementRole.SWITCH
            n.checkable -> ElementRole.CHECKBOX
            cls.endsWith("Button") && !cls.startsWith("Image") -> ElementRole.BUTTON
            cls == "ImageButton" -> ElementRole.BUTTON
            cls.contains("Image") -> if (n.clickable) ElementRole.BUTTON else ElementRole.IMAGE
            n.scrollable -> ElementRole.LIST
            n.clickable || n.longClickable -> ElementRole.BUTTON
            label.isNotEmpty() -> ElementRole.TEXT
            else -> ElementRole.OTHER
        }
    }

    /** Cuts to at most [max] chars (with a trailing "…"), never inside a surrogate pair. */
    fun shorten(s: String, max: Int): String {
        if (max <= 0) return ""
        if (s.length <= max) return s
        var end = max - 1
        if (end > 0 && Character.isHighSurrogate(s[end - 1])) end--
        return s.substring(0, end) + "…"
    }
}

/**
 * Text editing for a field whose content is replaced as a whole (accessibility ACTION_SET_TEXT),
 * which is how text the key-event path cannot type (Hangul, emoji) gets in.
 */
object TextEdit {
    /** New field content and where the cursor goes; [exceedsMaxLength] means the field would refuse it. */
    data class Result(val text: String, val cursor: Int, val exceedsMaxLength: Boolean)

    /** What set-text does with a field ([plan]). */
    sealed interface Plan {
        /** Not written: the field is marked as a password (empty or not). Passwords are the user's. */
        data object PasswordField : Plan

        /** Write [text]; [cursor] is where the cursor goes afterwards (-1: left to the field). */
        data class Write(val text: String, val cursor: Int) : Plan
    }

    /**
     * The set-text decision for one field: a password field is never written, in either mode
     * and also while it is empty; otherwise INSERT is [insert] and REPLACE takes [text] whole.
     */
    fun plan(
        mode: TextMode,
        password: Boolean,
        current: String?,
        selectionStart: Int,
        selectionEnd: Int,
        text: String,
        showingHint: Boolean = false,
        maxLength: Int = -1,
    ): Plan = when {
        password -> Plan.PasswordField
        mode == TextMode.REPLACE -> Plan.Write(text, -1)
        else -> insert(current, selectionStart, selectionEnd, text, showingHint, maxLength).let { Plan.Write(it.text, it.cursor) }
    }

    /**
     * Inserts [insert] at the field's selection, replacing selected text. A selection of -1 or
     * out of range means "no cursor known": append at the end. When [showingHint] is set the
     * field's reported text is its hint and is treated as empty. Selection ends inside a
     * surrogate pair are moved to the code point boundary. [maxLength] < 0 means no limit.
     */
    fun insert(
        current: String?,
        selectionStart: Int,
        selectionEnd: Int,
        insert: String,
        showingHint: Boolean = false,
        maxLength: Int = -1,
    ): Result {
        val cur = if (showingHint) "" else current.orEmpty()
        var s: Int
        var e: Int
        if (selectionStart < 0 || selectionEnd < 0 || selectionStart > cur.length || selectionEnd > cur.length) {
            s = cur.length
            e = cur.length
        } else {
            s = minOf(selectionStart, selectionEnd)
            e = maxOf(selectionStart, selectionEnd)
        }
        fun insidePair(i: Int) = i in 1 until cur.length && Character.isHighSurrogate(cur[i - 1]) && Character.isLowSurrogate(cur[i])
        if (s == e) {
            if (insidePair(s)) { s++; e++ }
        } else {
            if (insidePair(s)) s--
            if (insidePair(e)) e++
        }
        val text = cur.substring(0, s) + insert + cur.substring(e)
        return Result(text, s + insert.length, exceedsMaxLength = maxLength >= 0 && text.length > maxLength)
    }
}
