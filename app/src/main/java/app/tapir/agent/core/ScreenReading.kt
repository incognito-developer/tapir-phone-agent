package app.tapir.agent.core

import app.tapir.agent.direct.model.ElementRole
import app.tapir.agent.direct.model.ScreenElement
import app.tapir.agent.direct.model.ScreenSnapshot
import app.tapir.agent.hand.elements.ScreenElements

// The screen as the agent reads it, the same for both ways of working. The shape is the direct
// module's ScreenModel (numbered elements with role, text, description, hint, bounds, flags and
// package); the hand's ScreenElements is adapted onto it. Pure Kotlin, so it is unit-tested.
//
// Privacy: toString() of everything that can hold screen text prints shapes only.

enum class ItemRole(val label: String) {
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

/** Screen pixels; right/bottom exclusive. */
data class ItemBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2
    fun contains(x: Float, y: Float): Boolean = width > 0 && height > 0 && x >= left && x < right && y >= top && y < bottom
    override fun toString() = "[$left,$top,$right,$bottom]"
}

/** What an input field is for, as its input type says (read the same way on both surfaces). */
enum class FieldInput {
    /** An address field: a browser's address bar, a URL field (the URI input variation). */
    ADDRESS,

    /** An e-mail address field. */
    EMAIL,

    /** Any other known kind. */
    OTHER,
}

/** One thing on screen. [number] is 1-based and valid only with the [ScreenReading] it came from. */
data class ScreenItem(
    val number: Int,
    val role: ItemRole,
    val text: String?,
    val description: String?,
    val hint: String?,
    val bounds: ItemBounds,
    val packageName: String?,
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val checked: Boolean? = null,
    val enabled: Boolean = true,
    val focused: Boolean = false,
    val selected: Boolean = false,
    val password: Boolean = false,
    /**
     * For an input field: true multi-line (Enter adds a line), false single-line (Enter runs the
     * field's action); null when not a field or unknown (web content may not report it).
     */
    val multiLine: Boolean? = null,
    /** For an input field: what its input type says it is for; null when not a field or unknown. */
    val input: FieldInput? = null,
) {
    override fun toString(): String =
        "ScreenItem(#$number ${role.label} $bounds text=${text?.length ?: "-"} desc=${description?.length ?: "-"})"
}

/**
 * A numbered list of what is on screen. [id] identifies the reading within its surface: element
 * operations name the reading they refer to, and are refused once the screen may have changed.
 */
class ScreenReading(
    val id: Long,
    val width: Int,
    val height: Int,
    val foregroundPackage: String?,
    val items: List<ScreenItem>,
    val truncated: Boolean,
) {
    fun item(number: Int): ScreenItem? = items.getOrNull(number - 1)?.takeIf { it.number == number }

    /** Compact text for a model, e.g. `1 button "Sign in" [100,1150,980,1250]`. Never log it. */
    fun toPromptText(): String = buildString {
        append("screen ").append(width).append('x').append(height)
        append(" app=").append(foregroundPackage ?: "?")
        append(" elements=").append(items.size)
        if (truncated) append(" truncated")
        for (e in items) {
            append('\n').append(e.number).append(' ').append(e.role.label)
            if (e.password) append(" password")
            e.text?.let { append(' ').append(quote(it)) }
            e.description?.takeIf { it != e.text }?.let { append(" desc=").append(quote(it)) }
            e.hint?.takeIf { it != e.text }?.let { append(" hint=").append(quote(it)) }
            append(' ').append(e.bounds)
            if (e.clickable && e.role != ItemRole.BUTTON) append(" click")
            if (e.longClickable) append(" longclick")
            if (e.editable && e.role != ItemRole.TEXT_FIELD) append(" edit")
            if (e.scrollable) append(" scroll")
            when (e.checked) {
                true -> append(" checked")
                false -> append(" unchecked")
                null -> Unit
            }
            if (e.focused) append(" focused")
            if (e.selected) append(" selected")
            if (!e.enabled) append(" disabled")
            if (e.packageName != null && e.packageName != foregroundPackage) append(" pkg=").append(e.packageName)
        }
    }

    /** The smallest enabled item containing (x, y) that [accept]s, or null. */
    fun itemAt(x: Float, y: Float, accept: (ScreenItem) -> Boolean): ScreenItem? =
        items.filter { it.enabled && it.bounds.contains(x, y) && accept(it) }
            .minByOrNull { it.bounds.width.toLong() * it.bounds.height }

    override fun toString(): String = "ScreenReading($id ${width}x$height items=${items.size} truncated=$truncated)"

    private fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

enum class ScrollWay { UP, DOWN, LEFT, RIGHT }

// ---- adapters --------------------------------------------------------------------------------

internal fun ScreenSnapshot.toReading(id: Long): ScreenReading =
    ScreenReading(id, screen.width, screen.height, foregroundPackage, elements.map { it.toItem() }, truncated)

private fun ScreenElement.toItem() = ScreenItem(
    number = number,
    role = role.toItemRole(),
    text = text,
    description = description,
    hint = hint,
    bounds = ItemBounds(bounds.left, bounds.top, bounds.right, bounds.bottom),
    packageName = packageName,
    clickable = clickable,
    longClickable = longClickable,
    editable = editable,
    scrollable = scrollable,
    checked = checked,
    enabled = enabled,
    focused = focused,
    selected = selected,
    password = password,
    multiLine = multiLine,
    input = when (input) {
        app.tapir.agent.direct.model.FieldInput.ADDRESS -> FieldInput.ADDRESS
        app.tapir.agent.direct.model.FieldInput.EMAIL -> FieldInput.EMAIL
        app.tapir.agent.direct.model.FieldInput.OTHER -> FieldInput.OTHER
        null -> null
    },
)

internal fun ElementRole.toItemRole(): ItemRole = when (this) {
    ElementRole.BUTTON -> ItemRole.BUTTON
    ElementRole.TEXT_FIELD -> ItemRole.TEXT_FIELD
    ElementRole.CHECKBOX -> ItemRole.CHECKBOX
    ElementRole.SWITCH -> ItemRole.SWITCH
    ElementRole.RADIO -> ItemRole.RADIO
    ElementRole.SLIDER -> ItemRole.SLIDER
    ElementRole.DROPDOWN -> ItemRole.DROPDOWN
    ElementRole.TAB -> ItemRole.TAB
    ElementRole.LIST -> ItemRole.LIST
    ElementRole.IMAGE -> ItemRole.IMAGE
    ElementRole.WEB_VIEW -> ItemRole.WEB_VIEW
    ElementRole.TEXT -> ItemRole.TEXT
    ElementRole.GROUP -> ItemRole.GROUP
}

/**
 * The hand's element list (virtual screen) in the same shape. Readings from the hand carry text,
 * description, hint and package per element, as direct control's do; older lists with only a
 * label (text, else description, else hint) put it in [ScreenItem.text]. A password field never
 * carries its text, in either form.
 */
internal fun ScreenElements.toReading(id: Long, foregroundPackage: String?): ScreenReading =
    ScreenReading(
        id = id,
        width = width,
        height = height,
        foregroundPackage = foregroundPackage,
        items = elements.map { e ->
            val detailed = e.text != null || e.description != null || e.hint != null
            ScreenItem(
                number = e.number,
                role = when (e.role) {
                    app.tapir.agent.hand.elements.ElementRole.BUTTON -> ItemRole.BUTTON
                    app.tapir.agent.hand.elements.ElementRole.INPUT -> ItemRole.TEXT_FIELD
                    app.tapir.agent.hand.elements.ElementRole.CHECKBOX -> ItemRole.CHECKBOX
                    app.tapir.agent.hand.elements.ElementRole.SWITCH -> ItemRole.SWITCH
                    app.tapir.agent.hand.elements.ElementRole.IMAGE -> ItemRole.IMAGE
                    app.tapir.agent.hand.elements.ElementRole.LIST -> ItemRole.LIST
                    app.tapir.agent.hand.elements.ElementRole.TEXT -> ItemRole.TEXT
                    app.tapir.agent.hand.elements.ElementRole.OTHER -> ItemRole.GROUP
                },
                text = when {
                    e.password -> null
                    detailed -> e.text?.ifEmpty { null }
                    else -> e.label.ifEmpty { null }
                },
                description = e.description?.ifEmpty { null },
                hint = e.hint?.ifEmpty { null },
                bounds = ItemBounds(e.bounds.left, e.bounds.top, e.bounds.right, e.bounds.bottom),
                packageName = e.packageName,
                clickable = e.clickable,
                longClickable = e.longClickable,
                editable = e.editable,
                scrollable = e.scrollable,
                checked = e.checked,
                enabled = e.enabled,
                focused = e.focused,
                selected = e.selected,
                password = e.password,
                multiLine = e.multiLine,
                input = when (e.input) {
                    app.tapir.agent.hand.elements.FieldInput.ADDRESS -> FieldInput.ADDRESS
                    app.tapir.agent.hand.elements.FieldInput.EMAIL -> FieldInput.EMAIL
                    app.tapir.agent.hand.elements.FieldInput.OTHER -> FieldInput.OTHER
                    null -> null
                },
            )
        },
        truncated = truncated,
    )
