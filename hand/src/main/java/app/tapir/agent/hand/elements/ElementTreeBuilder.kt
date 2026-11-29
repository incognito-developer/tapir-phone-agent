package app.tapir.agent.hand.elements

/** One window's copied node tree. */
class CapturedWindow(val facts: WindowFacts, val root: RawNode) {
    override fun toString(): String = "CapturedWindow($facts)"
}

/** Where an element came from, so a node action can find the live node again. */
data class ElementSource(
    val windowId: Int,
    /** Child indices from the window root. */
    val path: List<Int>,
    val className: String?,
    /** Unclipped node bounds at reading time; must match when the node is re-found. */
    val nodeBounds: Bounds,
)

/**
 * Turns copied node trees of one display into the numbered element list. The rules are the
 * direct module's (deterministic: same input, same output):
 *  - Windows from the highest layer down (ties: lower id first); inside a window, pre-order in
 *    child order. Numbers are 1..N in that order.
 *  - Invisible nodes and their subtrees are skipped.
 *  - A node is listed if it is interactive (clickable, long-clickable, checkable, editable,
 *    scrollable) or has a label, its bounds clipped to window and display are non-empty, and its
 *    center is not covered by a higher window.
 *  - A clickable/checkable node without its own label takes the labels of its non-interactive
 *    descendants (joined, limited), which are then not listed separately. Scrollable and editable
 *    nodes never absorb children.
 *  - Password fields never carry text (their hint is kept); [ScreenElement.label] of a password
 *    field is its description or hint only.
 * Roles map onto the hand's [ElementRole] (radio -> checkbox, tab/dropdown -> button, slider and
 * web view -> element).
 */
object ElementTreeBuilder {
    data class Limits(val maxElements: Int = 200, val maxLabelChars: Int = 100)

    class Built(val elements: ScreenElements, val sources: List<ElementSource>) {
        override fun toString(): String = "Built($elements)"
    }

    fun build(
        displayId: Int,
        width: Int,
        height: Int,
        windows: List<CapturedWindow>,
        readingId: Long = 0,
        limits: Limits = Limits(),
    ): Built {
        val screen = Bounds(0, 0, width, height)
        val out = ArrayList<Draft>()
        var truncated = false
        val ordered = windows.sortedWith(compareByDescending<CapturedWindow> { it.facts.layer }.thenBy { it.facts.id })
        for (w in ordered) {
            val pkg = w.facts.packageName ?: continue
            val clip = w.facts.bounds.intersect(screen) ?: continue
            val occluders = windows.map { it.facts }
                .filter { it.layer > w.facts.layer && !it.kind.isOverlay && it.id != w.facts.id }
                .map { it.bounds }

            fun occluded(r: Bounds) = occluders.any { it.contains(r.centerX, r.centerY) }

            fun visit(node: RawNode, path: List<Int>, absorbInto: Absorber?, parentInWeb: Boolean = false) {
                if (!node.visible) return
                val inWeb = parentInWeb || isWebContent(node.className)
                if (out.size >= limits.maxElements) { truncated = true; return }
                val clipped = node.bounds.intersect(clip)
                val shown = clipped != null && !occluded(clipped)
                val text = if (node.isPassword || node.showingHint) null else clean(node.text, limits.maxLabelChars)
                val desc = clean(node.contentDescription, limits.maxLabelChars)
                val hint = clean(node.hint, limits.maxLabelChars)
                    ?: if (node.showingHint && !node.isPassword) clean(node.text, limits.maxLabelChars) else null
                val pressable = node.clickable || node.longClickable || node.checkable
                val interactive = pressable || node.editable || node.scrollable
                if (interactive) {
                    val draft = if (shown) Draft(node, w.facts.id, pkg, path, clipped, text, desc, hint, inWeb).also { out += it } else null
                    val absorber = if (pressable && !node.scrollable && !node.editable && text == null && desc == null) {
                        Absorber(limits.maxLabelChars)
                    } else null
                    node.children.forEach { visit(it, path + it.indexInParent, absorber, inWeb) }
                    if (draft != null && absorber != null) draft.text = absorber.result()
                } else {
                    val label = text ?: desc
                    if (label != null) {
                        if (absorbInto != null) absorbInto.add(label)
                        else if (shown) out += Draft(node, w.facts.id, pkg, path, clipped, text, desc, hint, inWeb)
                    }
                    node.children.forEach { visit(it, path + it.indexInParent, absorbInto, inWeb) }
                }
            }
            visit(w.root, emptyList(), null)
        }
        val elements = out.mapIndexed { i, d -> d.toElement(i + 1) }
        val sources = out.map { ElementSource(it.windowId, it.path, it.node.className, it.node.bounds) }
        return Built(
            ScreenElements(
                displayId = displayId,
                width = width,
                height = height,
                elements = elements,
                truncated = truncated,
                readingId = readingId,
                foregroundPackage = foregroundPackage(windows.map { it.facts }),
            ),
            sources,
        )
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
        return if (sb.length <= max) sb.toString() else ScreenElementCollector.shorten(sb.toString(), max)
    }

    fun roleOf(node: RawNode): ElementRole {
        val cls = node.className?.substringAfterLast('.')?.lowercase() ?: ""
        return when {
            node.editable || cls.contains("edittext") -> ElementRole.INPUT
            cls.contains("switch") || cls.contains("togglebutton") -> ElementRole.SWITCH
            cls.contains("radiobutton") || cls.contains("checkbox") || cls.contains("checkedtextview") -> ElementRole.CHECKBOX
            cls.contains("seekbar") || cls.contains("slider") || cls.contains("ratingbar") -> ElementRole.OTHER
            cls.contains("spinner") -> ElementRole.BUTTON
            cls.contains("webview") -> ElementRole.OTHER
            cls.contains("button") -> ElementRole.BUTTON
            cls == "tabview" || cls.endsWith("tab") -> ElementRole.BUTTON
            node.scrollable -> ElementRole.LIST
            node.checkable -> ElementRole.CHECKBOX
            node.clickable || node.longClickable -> ElementRole.BUTTON
            cls.contains("image") -> ElementRole.IMAGE
            node.text != null || node.contentDescription != null -> ElementRole.TEXT
            else -> ElementRole.OTHER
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
        val clipped: Bounds,
        var text: String?,
        val desc: String?,
        val hint: String?,
        val inWeb: Boolean = false,
    ) {
        fun toElement(number: Int): ScreenElement {
            val t = if (node.isPassword) null else text
            return ScreenElement(
                number = number,
                role = roleOf(node),
                label = t ?: desc ?: hint ?: "",
                bounds = clipped,
                clickable = node.clickable,
                editable = node.editable,
                scrollable = node.scrollable,
                focused = node.focused,
                checked = if (node.checkable) node.checked else null,
                enabled = node.enabled,
                text = t,
                description = desc,
                hint = hint,
                packageName = pkg,
                longClickable = node.longClickable,
                selected = node.selected,
                password = node.isPassword,
                multiLine = fieldLines(node.editable, node.multiLine, inWeb),
                input = fieldInput(node.editable, node.inputType),
            )
        }
    }
}
