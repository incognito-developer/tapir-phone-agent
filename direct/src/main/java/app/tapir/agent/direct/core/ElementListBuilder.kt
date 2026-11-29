package app.tapir.agent.direct.core

import app.tapir.agent.direct.model.ElementRole
import app.tapir.agent.direct.model.FieldInput
import app.tapir.agent.direct.model.IntRect
import app.tapir.agent.direct.model.ScreenElement

/** Where an element came from, so a node action can find the live node again. */
data class ElementSource(
    val windowId: Int,
    /** Child indices from the window root. */
    val path: List<Int>,
    val className: String?,
    /** Unclipped node bounds at snapshot time; must match when the node is re-found. */
    val nodeBounds: IntRect,
)

class ElementList(
    val elements: List<ScreenElement>,
    /** Parallel to [elements]. */
    val sources: List<ElementSource>,
    val truncated: Boolean,
    val foregroundPackage: String?,
)

/**
 * Turns copied node trees into the flat, numbered element list.
 *
 * Rules (deterministic: same input, same output):
 *  - Windows are visited from the highest layer down (ties: lower window id first); inside a
 *    window, nodes in pre-order following child order. Numbers are 1..N in that order.
 *  - Invisible nodes and their subtrees are skipped.
 *  - A node is listed if it is interactive (clickable, long-clickable, checkable, editable,
 *    scrollable) or has a label (text or content description), its bounds clipped to window and
 *    screen are non-empty, and its center is not covered by a higher window or an extra occluder.
 *  - A clickable/checkable node without its own label takes the labels of its non-interactive
 *    descendants (joined, limited); those descendants are then not listed separately.
 *    Scrollable and editable nodes never absorb children.
 *  - Password fields never carry text; their hint is kept.
 */
object ElementListBuilder {
    data class Limits(val maxElements: Int = 200, val maxLabelChars: Int = 100)

    fun build(
        captured: List<CapturedWindow>,
        allWindows: List<WindowFacts>,
        screen: IntRect,
        extraOccluders: List<IntRect> = emptyList(),
        limits: Limits = Limits(),
    ): ElementList {
        val out = ArrayList<Draft>()
        var truncated = false
        val ordered = captured.sortedWith(compareByDescending<CapturedWindow> { it.facts.layer }.thenBy { it.facts.id })

        for (w in ordered) {
            val pkg = w.facts.packageName ?: continue
            val clip = w.facts.bounds.intersect(screen) ?: continue
            val occluders = allWindows
                .filter { it.layer > w.facts.layer && !it.kind.isOverlay && it.id != w.facts.id }
                .map { it.bounds } + extraOccluders

            fun occluded(r: IntRect) = occluders.any { it.contains(r.centerX, r.centerY) }

            fun visit(node: RawNode, path: List<Int>, absorbInto: Absorber?, parentInWeb: Boolean = false) {
                if (!node.visible) return
                val inWeb = parentInWeb || node.className == WEB_VIEW
                if (out.size >= limits.maxElements) { truncated = true; return }
                val clipped = node.bounds.intersect(clip)
                val shown = clipped != null && !occluded(clipped)
                val text = if (node.password || node.showingHint) null else clean(node.text, limits.maxLabelChars)
                val desc = clean(node.contentDescription, limits.maxLabelChars)
                val hint = clean(node.hintText, limits.maxLabelChars)
                    ?: if (node.showingHint && !node.password) clean(node.text, limits.maxLabelChars) else null
                val pressable = node.clickable || node.longClickable || node.checkable
                val interactive = pressable || node.editable || node.scrollable

                if (interactive) {
                    val draft = if (shown) Draft(node, w.facts.id, pkg, path, clipped!!, text, desc, hint, inWeb).also { out += it } else null
                    val absorber = if (pressable && !node.scrollable && !node.editable && text == null && desc == null) {
                        Absorber(limits.maxLabelChars)
                    } else null
                    node.children.forEach { visit(it, path + it.indexInParent, absorber, inWeb) }
                    if (draft != null && absorber != null) draft.text = absorber.result()
                } else {
                    val label = text ?: desc
                    if (label != null) {
                        if (absorbInto != null) {
                            absorbInto.add(label)
                        } else if (shown) {
                            out += Draft(node, w.facts.id, pkg, path, clipped!!, text, desc, hint, inWeb)
                        }
                    }
                    node.children.forEach { visit(it, path + it.indexInParent, absorbInto, inWeb) }
                }
            }
            visit(w.root, emptyList(), null)
        }

        val elements = out.mapIndexed { i, d -> d.toElement(i + 1) }
        val sources = out.map { ElementSource(it.windowId, it.path, it.node.className, it.node.bounds) }
        return ElementList(elements, sources, truncated, foregroundPackage(captured.map { it.facts }))
    }

    /** The active application window's package, else the top-most application window's. */
    fun foregroundPackage(windows: List<WindowFacts>): String? {
        val apps = windows.filter { it.kind == WindowKind.APPLICATION && it.packageName != null }
        return (apps.firstOrNull { it.active || it.focused } ?: apps.maxByOrNull { it.layer })?.packageName
    }

    /** Collapses whitespace, drops control characters, truncates with an ellipsis; null if blank. */
    fun clean(s: CharSequence?, max: Int): String? {
        if (s == null) return null
        val sb = StringBuilder()
        var space = false
        for (ch in s) {
            if (ch.isWhitespace()) { space = true; continue }
            if (Character.isISOControl(ch)) continue
            if (space && sb.isNotEmpty()) sb.append(' ')
            space = false
            sb.append(ch)
        }
        if (sb.isEmpty()) return null
        return if (sb.length <= max) sb.toString() else truncate(sb, max)
    }

    private fun truncate(sb: CharSequence, max: Int): String {
        var end = (max - 1).coerceAtLeast(0)
        // Do not split a surrogate pair.
        if (end > 0 && Character.isHighSurrogate(sb[end - 1])) end--
        return sb.substring(0, end) + "…"
    }

    fun roleOf(node: RawNode): ElementRole {
        val cls = node.className?.substringAfterLast('.')?.lowercase() ?: ""
        return when {
            node.editable || cls.contains("edittext") -> ElementRole.TEXT_FIELD
            cls.contains("switch") || cls.contains("togglebutton") -> ElementRole.SWITCH
            cls.contains("radiobutton") -> ElementRole.RADIO
            cls.contains("checkbox") || cls.contains("checkedtextview") -> ElementRole.CHECKBOX
            cls.contains("seekbar") || cls.contains("slider") || cls.contains("ratingbar") -> ElementRole.SLIDER
            cls.contains("spinner") -> ElementRole.DROPDOWN
            cls.contains("webview") -> ElementRole.WEB_VIEW
            cls.contains("button") -> ElementRole.BUTTON
            cls == "tabview" || cls.endsWith("tab") -> ElementRole.TAB
            node.scrollable -> ElementRole.LIST
            node.checkable -> ElementRole.CHECKBOX
            node.clickable || node.longClickable -> ElementRole.BUTTON
            cls.contains("image") -> ElementRole.IMAGE
            node.text != null || node.contentDescription != null -> ElementRole.TEXT
            else -> ElementRole.GROUP
        }
    }

    private class Absorber(private val max: Int) {
        private val parts = ArrayList<String>()
        private var length = 0
        fun add(s: String) {
            if (length >= max) return
            parts += s
            length += s.length + 1
        }
        fun result(): String? = if (parts.isEmpty()) null else clean(parts.joinToString(" "), max)
    }

    private class Draft(
        val node: RawNode,
        val windowId: Int,
        val pkg: String,
        val path: List<Int>,
        val clipped: IntRect,
        var text: String?,
        val desc: String?,
        val hint: String?,
        val inWeb: Boolean = false,
    ) {
        fun toElement(number: Int) = ScreenElement(
            number = number,
            role = roleOf(node),
            text = if (node.password) null else text,
            description = desc,
            hint = hint,
            bounds = clipped,
            packageName = pkg,
            clickable = node.clickable,
            longClickable = node.longClickable,
            editable = node.editable,
            scrollable = node.scrollable,
            checked = if (node.checkable) node.checked else null,
            enabled = node.enabled,
            focused = node.focused,
            selected = node.selected,
            password = node.password,
            multiLine = fieldLines(node.editable, node.multiLine, inWeb),
            input = fieldInput(node.editable, node.inputType),
        )
    }

    /** A web view (also Chrome's page): its fields may not report whether they are multi-line. */
    private const val WEB_VIEW = "android.webkit.WebView"

    /**
     * true multi-line, false single-line, null not a field or unknown: inside web content a
     * "false" may only mean the page did not say. Pure.
     */
    fun fieldLines(editable: Boolean, multiLine: Boolean, inWebContent: Boolean): Boolean? = when {
        !editable -> null
        multiLine -> true
        inWebContent -> null
        else -> false
    }

    /**
     * What an editable node's input type (android.text.InputType flags) says it is for; null when
     * not a field, or unknown: no input type, or a web page's text field (its variation says only
     * that it is on a web page). Pure.
     */
    fun fieldInput(editable: Boolean, inputType: Int): FieldInput? {
        if (!editable || inputType == 0) return null
        if (inputType and CLASS_MASK != CLASS_TEXT) return FieldInput.OTHER
        return when (inputType and VARIATION_MASK) {
            VARIATION_URI -> FieldInput.ADDRESS
            VARIATION_EMAIL_ADDRESS, VARIATION_WEB_EMAIL_ADDRESS -> FieldInput.EMAIL
            VARIATION_WEB_EDIT_TEXT -> null
            else -> FieldInput.OTHER
        }
    }

    // android.text.InputType values (copied, so this stays Android-free).
    private const val CLASS_MASK = 0x0f
    private const val CLASS_TEXT = 0x01
    private const val VARIATION_MASK = 0xff0
    private const val VARIATION_URI = 0x10
    private const val VARIATION_EMAIL_ADDRESS = 0x20
    private const val VARIATION_WEB_EDIT_TEXT = 0xa0
    private const val VARIATION_WEB_EMAIL_ADDRESS = 0xd0
}
