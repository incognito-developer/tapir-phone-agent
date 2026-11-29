package app.tapir.agent.direct.internal

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import app.tapir.agent.direct.FieldChange
import app.tapir.agent.direct.FieldChangeOutcome
import app.tapir.agent.direct.FieldContent
import app.tapir.agent.direct.TextMode
import app.tapir.agent.direct.TextOutcome
import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.core.ElementSource
import app.tapir.agent.direct.core.FieldChangeRun
import app.tapir.agent.direct.core.Refusal
import app.tapir.agent.direct.core.WindowFacts

/** Node actions on live nodes. Worker thread, inside a gated session operation only. */
internal object NodeOps {
    const val MAX_TEXT_CHARS = 5_000

    /**
     * Finds the live node an element came from and runs [block] on it; null result of
     * [block] propagates. Refused(ElementChanged) if the node is gone or no longer matches.
     * Every node obtained here is released.
     */
    fun <T> onElement(
        service: AccessibilityService,
        source: ElementSource,
        block: (WindowFacts, AccessibilityNodeInfo) -> DirectResult<T>?,
    ): DirectResult<T>? {
        var found = false
        var result: DirectResult<T>? = null
        WindowReader.withRoot(service, source.windowId) { facts, root ->
            var node: AccessibilityNodeInfo = root
            val owned = ArrayList<AccessibilityNodeInfo>()
            try {
                for (i in source.path) {
                    val child = (if (i < node.childCount) node.getChild(i) else null) ?: return@withRoot
                    owned += child
                    node = child
                }
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.toIntRect() != source.nodeBounds || node.className?.toString() != source.className) return@withRoot
                found = true
                result = block(facts, node)
            } finally {
                owned.forEach { it.release() }
            }
        }
        return if (found) result else DirectResult.Refused(Refusal.ElementChanged)
    }

    fun supports(node: AccessibilityNodeInfo, action: AccessibilityAction): Boolean =
        node.actionList.any { it.id == action.id }

    fun perform(node: AccessibilityNodeInfo, action: AccessibilityAction, args: Bundle? = null): Boolean =
        try { node.performAction(action.id, args) } catch (_: RuntimeException) { false }

    /**
     * Sets text through ACTION_SET_TEXT (any Unicode, including Korean; no key events, no IME
     * composition). INSERT replaces the current selection (or appends) and is refused for a
     * non-empty password field, whose content is masked. Fields that do not implement set-text
     * (custom-drawn editors, some games, terminal views, some WebView editors) are refused with
     * FieldRejectedText - there is deliberately no clipboard fallback (the clipboard is shared and
     * keyboards keep a history of it).
     */
    fun setText(node: AccessibilityNodeInfo, text: String, mode: TextMode): DirectResult<TextOutcome> {
        if (!node.isEditable) return DirectResult.Refused(Refusal.NotEditable)
        if (!supports(node, AccessibilityAction.ACTION_SET_TEXT)) return DirectResult.Refused(Refusal.FieldRejectedText)
        val password = node.isPassword
        val empty = node.isShowingHintText || node.text.isNullOrEmpty()
        var cursor = -1
        val target: String = when (mode) {
            TextMode.REPLACE -> text
            TextMode.INSERT -> {
                if (password) {
                    if (!empty) return DirectResult.Refused(Refusal.PasswordInsertUnsupported)
                    text
                } else {
                    val current = if (empty) "" else node.text.toString()
                    val s = node.textSelectionStart
                    val e = node.textSelectionEnd
                    val (a, b) = if (s in 0..current.length && e in 0..current.length) minOf(s, e) to maxOf(s, e)
                    else current.length to current.length
                    cursor = a + text.length
                    current.substring(0, a) + text + current.substring(b)
                }
            }
        }
        val before = if (password || empty) null else node.text?.toString()
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, target) }
        if (!perform(node, AccessibilityAction.ACTION_SET_TEXT, args)) return DirectResult.Refused(Refusal.FieldRejectedText)
        if (cursor >= 0 && supports(node, AccessibilityAction.ACTION_SET_SELECTION)) {
            perform(node, AccessibilityAction.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
            })
        }
        if (password) return DirectResult.Ok(TextOutcome.APPLIED_UNVERIFIED)
        node.refresh()
        val now = if (node.isShowingHintText) "" else node.text?.toString() ?: ""
        return when {
            now == target -> DirectResult.Ok(TextOutcome.APPLIED)
            target != (before ?: "") && now == (before ?: "") -> DirectResult.Refused(Refusal.FieldRejectedText)
            else -> DirectResult.Ok(TextOutcome.APPLIED_CHANGED_BY_FIELD)
        }
    }

    /** Edits [node]'s text in place (see [FieldChangeRun]); the field's text goes only to [plan]. */
    fun editText(node: AccessibilityNodeInfo, plan: (FieldContent) -> FieldChange?, beforeWrite: () -> Refusal?): DirectResult<FieldChangeOutcome> =
        FieldChangeRun.run(NodeField(node), plan, beforeWrite)

    private class NodeField(private val node: AccessibilityNodeInfo) : FieldChangeRun.Field {
        override val editable get() = node.isEditable
        override val password get() = node.isPassword
        override val supportsSetText get() = supports(node, AccessibilityAction.ACTION_SET_TEXT)
        override val supportsSetSelection get() = supports(node, AccessibilityAction.ACTION_SET_SELECTION)

        override fun content() =
            FieldContent(if (node.isShowingHintText) "" else node.text?.toString().orEmpty(), node.textSelectionStart, node.textSelectionEnd)

        override fun setText(text: String) = perform(node, AccessibilityAction.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        })

        override fun setSelection(start: Int, end: Int) = perform(node, AccessibilityAction.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
        })

        override fun refresh() {
            node.refresh()
        }
    }
}
