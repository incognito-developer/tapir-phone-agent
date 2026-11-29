package app.tapir.agent.hand.server

import android.app.UiAutomation
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import app.tapir.agent.hand.IHandService
import app.tapir.agent.hand.elements.Bounds
import app.tapir.agent.hand.elements.CapturedWindow
import app.tapir.agent.hand.elements.EditOutcome
import app.tapir.agent.hand.elements.EditResult
import app.tapir.agent.hand.elements.ElementSource
import app.tapir.agent.hand.elements.FieldEdit
import app.tapir.agent.hand.elements.FieldEdits
import app.tapir.agent.hand.elements.RawNode
import app.tapir.agent.hand.elements.TextEdit
import app.tapir.agent.hand.elements.TextMode
import app.tapir.agent.hand.elements.TextOutcome
import app.tapir.agent.hand.elements.WindowFacts
import app.tapir.agent.hand.elements.WindowKind

/**
 * Copies windows and node trees of ONE of this hand's displays out of the accessibility
 * framework, and runs node actions there. Every entry point takes a [ReadableDisplay] (never the
 * main display, see its factory) and obtains windows only through [WindowSelection.forDisplay];
 * nothing here calls getRootInActiveWindow or getWindows() (both follow the *active* window, which
 * may be on the main display). Window objects of other displays that the platform returns in the
 * same array are recycled unread. Screen text is never logged.
 */
internal object ScreenReader {
    private const val MAX_NODES = 1500
    private const val MAX_DEPTH = 60
    const val MAX_TEXT_CHARS = 5_000

    class Live(val facts: WindowFacts, val root: AccessibilityNodeInfo?)

    /**
     * True if the accessibility window list has at least one window of [target] (light probe for
     * the settle wait: no node trees are fetched; other displays' windows are released unread).
     */
    fun hasWindows(ui: UiAutomation, target: ReadableDisplay): Boolean {
        val all = ui.windowsOnAllDisplays
        try {
            return WindowSelection.forDisplay(target, { id -> all.get(id) }, { it.displayId }).isNotEmpty()
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                for (i in 0 until all.size()) {
                    @Suppress("DEPRECATION")
                    all.valueAt(i)?.forEach { it.recycle() }
                }
            }
        }
    }

    /** Runs [block] over the live windows of [target]; every framework object is released after. */
    fun <T> withWindows(ui: UiAutomation, target: ReadableDisplay, block: (List<Live>) -> T): T {
        val all = ui.windowsOnAllDisplays
        val mine = WindowSelection.forDisplay(target, { id -> all.get(id) }, { it.displayId })
        val live = ArrayList<Live>(mine.size)
        try {
            val r = Rect()
            for (w in mine) {
                val root = try { w.root } catch (_: RuntimeException) { null }
                w.getBoundsInScreen(r)
                live += Live(
                    WindowFacts(
                        id = w.id,
                        kind = kindOf(w.type),
                        layer = w.layer,
                        bounds = Bounds(r.left, r.top, r.right, r.bottom),
                        active = w.isActive,
                        focused = w.isFocused,
                        packageName = root?.packageName?.toString(),
                        title = w.title?.toString(),
                    ),
                    root,
                )
            }
            return block(live)
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                // Before 33 these are pooled; recycle ours and (unread) the other displays' ones.
                @Suppress("DEPRECATION")
                live.forEach { it.root?.recycle() }
                for (i in 0 until all.size()) {
                    @Suppress("DEPRECATION")
                    all.valueAt(i)?.forEach { it.recycle() }
                }
            }
        }
    }

    /** Facts plus copied trees of the windows [select] picks, in one pass over one window list. */
    fun capture(
        ui: UiAutomation,
        target: ReadableDisplay,
        select: (List<WindowFacts>) -> Set<Int>?,
    ): Pair<List<WindowFacts>, List<CapturedWindow>?> = withWindows(ui, target) { live ->
        val facts = live.map { it.facts }
        val ids = select(facts) ?: return@withWindows facts to null
        val budget = intArrayOf(MAX_NODES)
        facts to live.filter { it.facts.id in ids }.mapNotNull { w -> w.root?.let { CapturedWindow(w.facts, copy(it, 0, 0, budget)) } }
    }

    /**
     * Finds the live node of [source] on [target] and runs [block] on it; null if the node is gone
     * or no longer matches (class name and unclipped bounds), which callers report as
     * ERROR_ELEMENT_CHANGED. [gate] sees all window facts first and may refuse (throw).
     */
    fun <T> onElement(
        ui: UiAutomation,
        target: ReadableDisplay,
        source: ElementSource,
        gate: (List<WindowFacts>) -> Unit,
        block: (WindowFacts, AccessibilityNodeInfo) -> T,
    ): T? = withWindows(ui, target) { live ->
        gate(live.map { it.facts })
        val w = live.firstOrNull { it.facts.id == source.windowId } ?: return@withWindows null
        var node: AccessibilityNodeInfo = w.root ?: return@withWindows null
        for (i in source.path) {
            node = (if (i < node.childCount) node.getChild(i) else null) ?: return@withWindows null
        }
        val r = Rect()
        node.getBoundsInScreen(r)
        if (Bounds(r.left, r.top, r.right, r.bottom) != source.nodeBounds || node.className?.toString() != source.className) {
            return@withWindows null
        }
        block(w.facts, node)
    }

    /** The input-focused node in [target]'s windows (top-most window first), or null. */
    fun <T> onFocusedField(
        ui: UiAutomation,
        target: ReadableDisplay,
        gate: (List<WindowFacts>) -> Set<Int>,
        block: (WindowFacts, AccessibilityNodeInfo) -> T,
    ): T? = withWindows(ui, target) { live ->
        val allowed = gate(live.map { it.facts })
        for (w in live.sortedByDescending { it.facts.layer }) {
            if (w.facts.id !in allowed) continue
            val root = w.root ?: continue
            val focus = try { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (_: RuntimeException) { null } ?: continue
            return@withWindows block(w.facts, focus)
        }
        null
    }

    fun supports(node: AccessibilityNodeInfo, action: AccessibilityAction): Boolean = node.actionList.any { it.id == action.id }

    fun perform(node: AccessibilityNodeInfo, action: AccessibilityAction, args: Bundle? = null): Boolean =
        try { node.performAction(action.id, args) } catch (_: RuntimeException) { false }

    /**
     * ACTION_SET_TEXT (any Unicode, Korean and emoji included; no key events, no IME
     * composition). INSERT puts the text at the cursor (replacing a selection, appending if the
     * cursor is unknown) and is refused for a non-empty password field, whose content is masked.
     * No clipboard fallback (the clipboard is shared and keyboards keep its history).
     */
    fun setText(node: AccessibilityNodeInfo, text: String, mode: TextMode, maxLength: Int = node.maxTextLength): TextOutcome {
        if (!node.isEditable) throw HandFailure.of(IHandService.ERROR_FIELD_REJECTED_TEXT, "the element is not an editable field")
        if (!supports(node, AccessibilityAction.ACTION_SET_TEXT)) {
            throw HandFailure.of(IHandService.ERROR_FIELD_REJECTED_TEXT, "the field does not support set-text")
        }
        val password = node.isPassword
        val showingHint = node.isShowingHintText
        val empty = showingHint || node.text.isNullOrEmpty()
        var cursor = -1
        val target: String = when (mode) {
            TextMode.REPLACE -> text
            TextMode.INSERT -> if (password) {
                if (!empty) throw HandFailure.of(IHandService.ERROR_FIELD_REJECTED_TEXT,
                    "cannot insert into a non-empty password field (its content is masked); use replace")
                text
            } else {
                val edit = TextEdit.insert(node.text?.toString(), node.textSelectionStart, node.textSelectionEnd, text, showingHint, maxLength)
                cursor = edit.cursor
                edit.text
            }
        }
        val before = if (password || empty) "" else node.text?.toString().orEmpty()
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, target) }
        if (!perform(node, AccessibilityAction.ACTION_SET_TEXT, args)) {
            throw HandFailure.of(IHandService.ERROR_FIELD_REJECTED_TEXT, "the field refused set-text (${target.length} chars)")
        }
        if (cursor >= 0 && supports(node, AccessibilityAction.ACTION_SET_SELECTION)) {
            perform(node, AccessibilityAction.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
            })
        }
        if (password) return TextOutcome.APPLIED_UNVERIFIED
        node.refresh()
        val now = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        return when {
            now == target -> TextOutcome.APPLIED
            target != before && now == before -> throw HandFailure.of(IHandService.ERROR_FIELD_REJECTED_TEXT,
                "the field kept its previous content")
            else -> TextOutcome.CHANGED_BY_FIELD
        }
    }

    /**
     * Edits the field's text in place ([FieldEdits] plans it; ACTION_SET_TEXT and
     * ACTION_SET_SELECTION carry it out). Refused for a password field (masked content) and for a
     * field without set-text when the text changes. A cursor-only change in a field without
     * set-selection changes nothing ([EditResult.SELECTION_UNSUPPORTED]). Never returns the text.
     */
    fun editText(node: AccessibilityNodeInfo, edit: FieldEdit): EditOutcome {
        if (!node.isEditable) throw HandFailure.of(IHandService.ERROR_FIELD_REJECTED_TEXT, "the element is not an editable field")
        if (node.isPassword) throw HandFailure.of(IHandService.ERROR_FIELD_REJECTED_TEXT, "a password field is not edited (its content is masked)")
        val before = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val plan = when (val p = FieldEdits.plan(FieldEdits.Field(before, node.textSelectionStart, node.textSelectionEnd), edit)) {
            is FieldEdits.Plan.Stop -> return p.outcome
            is FieldEdits.Plan.Write -> p
        }
        val selectionSupported = supports(node, AccessibilityAction.ACTION_SET_SELECTION)
        fun select(): Boolean = selectionSupported && perform(node, AccessibilityAction.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, plan.selectionStart)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, plan.selectionEnd)
        })
        val target = plan.text
        if (target == null) {
            if (!selectionSupported) return EditOutcome(EditResult.SELECTION_UNSUPPORTED)
            if (!select()) throw HandFailure.of(IHandService.ERROR_FIELD_REJECTED_TEXT, "the field refused the selection")
            node.refresh()
            val s = minOf(node.textSelectionStart, node.textSelectionEnd)
            val e = maxOf(node.textSelectionStart, node.textSelectionEnd)
            val placed = s == plan.selectionStart && e == plan.selectionEnd
            return plan.outcome.copy(result = if (placed) EditResult.DONE else EditResult.DONE_UNVERIFIED)
        }
        if (!supports(node, AccessibilityAction.ACTION_SET_TEXT)) {
            throw HandFailure.of(IHandService.ERROR_FIELD_REJECTED_TEXT, "the field does not support set-text")
        }
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, target) }
        if (!perform(node, AccessibilityAction.ACTION_SET_TEXT, args)) {
            throw HandFailure.of(IHandService.ERROR_FIELD_REJECTED_TEXT, "the field refused set-text (${target.length} chars)")
        }
        val placed = select()
        node.refresh()
        val now = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        return when {
            now == target -> plan.outcome.copy(cursorPlaced = placed)
            target != before && now == before -> throw HandFailure.of(IHandService.ERROR_FIELD_REJECTED_TEXT,
                "the field kept its previous content")
            else -> plan.outcome.copy(result = EditResult.CHANGED_BY_FIELD, cursorPlaced = placed)
        }
    }

    private fun kindOf(type: Int) = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> WindowKind.APPLICATION
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> WindowKind.INPUT_METHOD
        AccessibilityWindowInfo.TYPE_SYSTEM -> WindowKind.SYSTEM
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> WindowKind.ACCESSIBILITY_OVERLAY
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> WindowKind.SPLIT_SCREEN_DIVIDER
        AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY -> WindowKind.MAGNIFICATION_OVERLAY
        else -> WindowKind.UNKNOWN
    }

    /** Copies [node]'s subtree. A password field's text is never copied out of the framework object. */
    @Suppress("DEPRECATION") // isChecked: tri-state getChecked() is API 36 only
    private fun copy(node: AccessibilityNodeInfo, indexInParent: Int, depth: Int, budget: IntArray): RawNode {
        budget[0]--
        val r = Rect()
        node.getBoundsInScreen(r)
        val password = node.isPassword
        val children = ArrayList<RawNode>()
        if (depth < MAX_DEPTH) {
            for (i in 0 until node.childCount) {
                if (budget[0] <= 0) break
                val child = try { node.getChild(i) } catch (_: RuntimeException) { null } ?: continue
                children += copy(child, i, depth + 1, budget)
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) child.recycle()
            }
        }
        return RawNode(
            className = node.className?.toString(),
            text = if (password) null else node.text?.toString(),
            contentDescription = node.contentDescription?.toString(),
            hint = node.hintText?.toString(),
            bounds = Bounds(r.left, r.top, r.right, r.bottom),
            visible = node.isVisibleToUser,
            isPassword = password,
            showingHint = node.isShowingHintText,
            clickable = node.isClickable,
            longClickable = node.isLongClickable,
            editable = node.isEditable,
            scrollable = node.isScrollable,
            focused = node.isFocused,
            checkable = node.isCheckable,
            checked = node.isChecked,
            enabled = node.isEnabled,
            selected = node.isSelected,
            multiLine = node.isMultiLine,
            indexInParent = indexInParent,
            children = children,
        )
    }
}
