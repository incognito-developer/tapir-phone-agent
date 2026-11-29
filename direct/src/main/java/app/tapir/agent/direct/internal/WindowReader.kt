package app.tapir.agent.direct.internal

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import app.tapir.agent.direct.core.CapturedWindow
import app.tapir.agent.direct.core.RawNode
import app.tapir.agent.direct.core.WindowFacts
import app.tapir.agent.direct.core.WindowKind
import app.tapir.agent.direct.model.IntRect

/**
 * Copies window metadata and node trees out of the accessibility framework. Every
 * AccessibilityWindowInfo / AccessibilityNodeInfo obtained here is released before the function
 * returns; nothing framework-owned escapes. Blocking binder calls: worker thread only, and only
 * from inside an open session (the engine is the only caller and gates every call).
 */
internal object WindowReader {
    private const val MAX_NODES = 1500
    private const val MAX_DEPTH = 60

    /** Window facts only (package via each root). */
    fun facts(service: AccessibilityService): List<WindowFacts> = withWindows(service) { live -> live.map { it.facts } }

    /**
     * Facts of all windows plus copied trees of the windows [select] picks from those facts, in
     * one pass over one window list, so the decision and the content refer to the same windows.
     */
    fun capture(
        service: AccessibilityService,
        select: (List<WindowFacts>) -> Set<Int>?,
    ): Pair<List<WindowFacts>, List<CapturedWindow>?> = withWindows(service) { live ->
        val facts = live.map { it.facts }
        val ids = select(facts) ?: return@withWindows facts to null
        val budget = intArrayOf(MAX_NODES)
        val trees = live.filter { it.facts.id in ids }.mapNotNull { w ->
            w.root?.let { CapturedWindow(w.facts, copy(it, 0, 0, budget)) }
        }
        facts to trees
    }

    /** Runs [block] with the live root of window [windowId]; the root is released afterwards. */
    fun <T> withRoot(service: AccessibilityService, windowId: Int, block: (WindowFacts, AccessibilityNodeInfo) -> T): T? =
        withWindows(service) { live ->
            val w = live.firstOrNull { it.facts.id == windowId } ?: return@withWindows null
            val root = w.root ?: return@withWindows null
            block(w.facts, root)
        }

    /** Runs [block] over each window's live root (top-most first); stops at the first non-null result. */
    fun <T> firstOverRoots(service: AccessibilityService, block: (WindowFacts, AccessibilityNodeInfo) -> T?): T? =
        withWindows(service) { live ->
            for (w in live.sortedByDescending { it.facts.layer }) {
                val root = w.root ?: continue
                block(w.facts, root)?.let { return@withWindows it }
            }
            null
        }

    /**
     * Screen bounds of the visible input-method windows (the keyboard), from window metadata
     * only: no root node, no content, no package.
     */
    fun imeBounds(service: AccessibilityService): List<IntRect> {
        val windows: List<AccessibilityWindowInfo> = try { service.windows } catch (_: Exception) { emptyList() }
        try {
            val r = Rect()
            return windows.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }.map { w ->
                w.getBoundsInScreen(r)
                r.toIntRect()
            }
        } finally {
            windows.forEach { it.release() }
        }
    }

    private class Live(val facts: WindowFacts, val root: AccessibilityNodeInfo?)

    private inline fun <T> withWindows(service: AccessibilityService, block: (List<Live>) -> T): T {
        val windows: List<AccessibilityWindowInfo> = try { service.windows } catch (_: Exception) { emptyList() }
        val live = ArrayList<Live>(windows.size)
        try {
            val r = Rect()
            for (w in windows) {
                val root = try { w.root } catch (_: Exception) { null }
                w.getBoundsInScreen(r)
                live += Live(
                    WindowFacts(
                        id = w.id,
                        kind = kindOf(w.type),
                        layer = w.layer,
                        bounds = r.toIntRect(),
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
            live.forEach { it.root.release() }
            windows.forEach { it.release() }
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

    /** Copies [node]'s subtree. Does not release [node] itself; releases every child it obtains. */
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
                val child = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
                child.use { children += copy(it, i, depth + 1, budget) }
            }
        }
        return RawNode(
            indexInParent = indexInParent,
            className = node.className?.toString(),
            // A password field's text is never copied out of the framework object.
            text = if (password) null else node.text?.toString(),
            contentDescription = node.contentDescription?.toString(),
            hintText = node.hintText?.toString(),
            bounds = r.toIntRect(),
            visible = node.isVisibleToUser,
            enabled = node.isEnabled,
            clickable = node.isClickable,
            longClickable = node.isLongClickable,
            editable = node.isEditable,
            scrollable = node.isScrollable,
            checkable = node.isCheckable,
            checked = node.isChecked,
            focused = node.isFocused,
            selected = node.isSelected,
            password = password,
            showingHint = node.isShowingHintText,
            multiLine = node.isMultiLine,
            inputType = node.inputType,
            children = children,
        )
    }
}
