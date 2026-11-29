package app.tapir.agent.hand.elements

/**
 * Wire form of [ScreenElements] for IHandService.readScreenElements: one string, records
 * separated by U+001E, fields by U+001F. Labels never contain either: they are cleaned of control
 * characters when built, and [encode] strips them again. A field is empty for null and starts
 * with '=' otherwise. Pure; versioned by the first field.
 */
object ElementCodec {
    private const val VERSION = "E1"
    private const val RS = '\u001E'
    private const val US = '\u001F'

    private const val F_CLICKABLE = 1
    private const val F_LONG_CLICKABLE = 2
    private const val F_EDITABLE = 4
    private const val F_SCROLLABLE = 8
    private const val F_FOCUSED = 16
    private const val F_ENABLED = 32
    private const val F_SELECTED = 64
    private const val F_PASSWORD = 128

    // Added later: a hand without them sends neither, which reads as unknown (null).
    private const val F_MULTI_LINE = 256
    private const val F_SINGLE_LINE = 512

    // Added with the field's input kind (FieldInput); none of them reads as unknown (null).
    private const val F_INPUT_ADDRESS = 1024
    private const val F_INPUT_EMAIL = 2048
    private const val F_INPUT_OTHER = 4096

    fun encode(e: ScreenElements): String = buildString {
        fields(VERSION, e.readingId.toString(), e.displayId.toString(), e.width.toString(), e.height.toString(),
            if (e.truncated) "1" else "0", opt(e.foregroundPackage))
        for (el in e.elements) {
            append(RS)
            var flags = 0
            if (el.clickable) flags = flags or F_CLICKABLE
            if (el.longClickable) flags = flags or F_LONG_CLICKABLE
            if (el.editable) flags = flags or F_EDITABLE
            if (el.scrollable) flags = flags or F_SCROLLABLE
            if (el.focused) flags = flags or F_FOCUSED
            if (el.enabled) flags = flags or F_ENABLED
            if (el.selected) flags = flags or F_SELECTED
            if (el.password) flags = flags or F_PASSWORD
            when (el.multiLine) {
                true -> flags = flags or F_MULTI_LINE
                false -> flags = flags or F_SINGLE_LINE
                null -> Unit
            }
            when (el.input) {
                FieldInput.ADDRESS -> flags = flags or F_INPUT_ADDRESS
                FieldInput.EMAIL -> flags = flags or F_INPUT_EMAIL
                FieldInput.OTHER -> flags = flags or F_INPUT_OTHER
                null -> Unit
            }
            fields(
                el.number.toString(), el.role.name, "=" + strip(el.label), opt(el.text), opt(el.description), opt(el.hint),
                el.bounds.left.toString(), el.bounds.top.toString(), el.bounds.right.toString(), el.bounds.bottom.toString(),
                opt(el.packageName), flags.toString(),
                when (el.checked) { null -> "-1"; false -> "0"; true -> "1" },
            )
        }
    }

    /** Throws IllegalArgumentException on anything malformed. */
    fun decode(s: String): ScreenElements {
        val records = s.split(RS)
        val h = records[0].split(US)
        require(h.size == 7 && h[0] == VERSION) { "unknown element encoding" }
        val elements = records.drop(1).map { r ->
            val f = r.split(US)
            require(f.size == 13) { "bad element record" }
            val flags = f[11].toInt()
            ScreenElement(
                number = f[0].toInt(),
                role = ElementRole.valueOf(f[1]),
                label = value(f[2]) ?: "",
                text = value(f[3]),
                description = value(f[4]),
                hint = value(f[5]),
                bounds = Bounds(f[6].toInt(), f[7].toInt(), f[8].toInt(), f[9].toInt()),
                packageName = value(f[10]),
                clickable = flags and F_CLICKABLE != 0,
                longClickable = flags and F_LONG_CLICKABLE != 0,
                editable = flags and F_EDITABLE != 0,
                scrollable = flags and F_SCROLLABLE != 0,
                focused = flags and F_FOCUSED != 0,
                enabled = flags and F_ENABLED != 0,
                selected = flags and F_SELECTED != 0,
                password = flags and F_PASSWORD != 0,
                multiLine = when {
                    flags and F_MULTI_LINE != 0 -> true
                    flags and F_SINGLE_LINE != 0 -> false
                    else -> null
                },
                input = when {
                    flags and F_INPUT_EMAIL != 0 -> FieldInput.EMAIL
                    flags and F_INPUT_ADDRESS != 0 -> FieldInput.ADDRESS
                    flags and F_INPUT_OTHER != 0 -> FieldInput.OTHER
                    else -> null
                },
                checked = when (f[12]) { "-1" -> null; "0" -> false; "1" -> true; else -> throw IllegalArgumentException("bad checked") },
            )
        }
        return ScreenElements(
            displayId = h[2].toInt(),
            width = h[3].toInt(),
            height = h[4].toInt(),
            elements = elements,
            truncated = h[5] == "1",
            readingId = h[1].toLong(),
            foregroundPackage = value(h[6]),
        )
    }

    private fun StringBuilder.fields(vararg f: String) {
        f.forEachIndexed { i, v -> if (i > 0) append(US); append(v) }
    }

    private fun strip(s: String) = s.filter { it != RS && it != US }
    private fun opt(s: String?) = if (s == null) "" else "=" + strip(s)
    private fun value(f: String): String? = if (f.isEmpty()) null else {
        require(f[0] == '=') { "bad field" }
        f.substring(1)
    }
}
