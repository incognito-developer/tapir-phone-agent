package app.tapir.agent.direct.core

import app.tapir.agent.direct.model.IntRect

// Plain copies of what the accessibility framework reports about windows and nodes. The Android
// side converts AccessibilityWindowInfo / AccessibilityNodeInfo into these and releases the
// originals at once, so policy and element-list code is pure, testable and cannot leak nodes.

/** Mirrors AccessibilityWindowInfo.TYPE_*. */
enum class WindowKind {
    APPLICATION,
    INPUT_METHOD,
    SYSTEM,
    ACCESSIBILITY_OVERLAY,
    SPLIT_SCREEN_DIVIDER,
    MAGNIFICATION_OVERLAY,
    UNKNOWN;

    /** Kinds that are never targets and never read: overlays and the divider. */
    val isOverlay: Boolean get() = this == ACCESSIBILITY_OVERLAY || this == MAGNIFICATION_OVERLAY
}

data class WindowFacts(
    val id: Int,
    val kind: WindowKind,
    /** Z-order; higher is on top. */
    val layer: Int,
    val bounds: IntRect,
    val active: Boolean,
    val focused: Boolean,
    /** Package of the window's root node; null if the root is unavailable. */
    val packageName: String?,
    /** Window title. Used only to recognise a debuggable host's test target; never logged. */
    val title: String? = null,
) {
    override fun toString(): String =
        "Window(#$id $kind layer=$layer $bounds active=$active focused=$focused pkg=$packageName)"
}

/** One accessibility node, copied. [indexInParent] is the live child index (for re-finding it). */
class RawNode(
    val indexInParent: Int,
    val className: String?,
    val text: String?,
    val contentDescription: String?,
    val hintText: String?,
    val bounds: IntRect,
    val visible: Boolean = true,
    val enabled: Boolean = true,
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val focused: Boolean = false,
    val selected: Boolean = false,
    val password: Boolean = false,
    /** The node's text is its hint (empty field), see AccessibilityNodeInfo.isShowingHintText. */
    val showingHint: Boolean = false,
    /** AccessibilityNodeInfo.isMultiLine. */
    val multiLine: Boolean = false,
    /** AccessibilityNodeInfo.getInputType (android.text.InputType flags); 0 when not said. */
    val inputType: Int = 0,
    val children: List<RawNode> = emptyList(),
) {
    override fun toString(): String = "RawNode(${className?.substringAfterLast('.')} $bounds children=${children.size})"
}

class CapturedWindow(val facts: WindowFacts, val root: RawNode)

/**
 * Where Tapir's own overlay is, as far as touch targeting and capture care. [panelBounds] is the
 * floating panel window (capsule, chat panel or the stop-only chip); null when not shown.
 * [watcherBounds] is the 1x1 px touch watcher, which stays touchable and must never be a target.
 */
data class OverlayGeometry(
    val panelBounds: IntRect?,
    /** The panel window holds input focus (the user is typing in it). */
    val panelInputFocused: Boolean,
    val watcherBounds: IntRect? = null,
    /**
     * The live log above the capsule: never touchable, never a target, but it must never be in a
     * frame either ([OverlayCapture]); null when not shown or empty.
     */
    val logBounds: IntRect? = null,
) {
    companion object {
        val NONE = OverlayGeometry(null, false)
    }
}

/** Tapir's own overlay windows as far as a display capture cares. */
enum class OverlayPart { BORDER, PANEL, LOG }

/** What a display capture does about Tapir's overlay. Pure (unit-tested). */
object OverlayCapture {
    /** Every part is made transparent before a display capture and restored right after. */
    val HIDDEN: Set<OverlayPart> = setOf(OverlayPart.BORDER, OverlayPart.PANEL, OverlayPart.LOG)

    /**
     * Rectangles painted over a display capture: the user's [keyboard] while they type in the
     * panel, the [covered] windows, and, when hiding the overlay could not be confirmed
     * ([hiddenConfirmed] false), the panel and the live log, so neither can reach the model.
     */
    fun masks(keyboard: List<IntRect>, covered: List<IntRect>, hiddenConfirmed: Boolean, geometry: OverlayGeometry): List<IntRect> =
        keyboard + covered + if (hiddenConfirmed) emptyList() else listOfNotNull(geometry.panelBounds, geometry.logBounds)
}
