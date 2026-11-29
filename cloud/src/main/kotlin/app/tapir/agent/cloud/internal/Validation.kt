package app.tapir.agent.cloud.internal

import app.tapir.agent.cloud.CloudRequest
import app.tapir.agent.cloud.Part
import app.tapir.agent.cloud.Role

/** Checks the provider-neutral rules of a [CloudRequest]; returns a problem description or null. */
internal fun CloudRequest.problem(): String? {
    if (maxOutputTokens <= 0) return "maxOutputTokens must be positive"
    if (turns.isEmpty()) return "At least one turn is required"
    if (turns.first().role != Role.User || turns.last().role != Role.User) {
        return "The conversation must start and end with a user turn"
    }
    // Empty text parts are not sent (the API refuses empty text blocks), so a turn of only empty
    // text would go out with no content at all, which the API refuses too.
    if (turns.any { t -> t.parts.none { it !is Part.Text || it.text.isNotEmpty() } }) {
        return "Every turn needs at least one part that is not empty text"
    }
    val names = tools.map { it.name }
    if (names.any { it.isBlank() } || names.toSet().size != names.size) return "Tool names must be non-blank and unique"
    for ((t, turn) in turns.withIndex()) {
        for (part in turn.parts) {
            when (part) {
                is Part.Image -> {
                    if (turn.role != Role.User) return "Images are only allowed in user turns"
                    if (part.bytes.isEmpty() || part.width <= 0 || part.height <= 0) return "Image is empty or has no size"
                }
                is Part.Text -> if (part.endsStablePrefix) {
                    if (t != 0) return "Only a part of the first turn can end the stable prefix"
                    if (part.text.isEmpty()) return "The part ending the stable prefix must not be empty"
                }
            }
        }
    }
    val first = turns.first().parts
    val markers = turns.sumOf { turn -> turn.parts.count { it is Part.Text && it.endsStablePrefix } }
    if (markers > 1) return "At most one part may end the stable prefix"
    val markerAt = first.indexOfFirst { it is Part.Text && it.endsStablePrefix }
    if (markerAt >= 0 && first.subList(0, markerAt).any { it is Part.Image }) {
        return "No image may precede the end of the stable prefix"
    }
    return null
}

/** Percent-encodes one URL path segment (RFC 3986 unreserved characters pass through). */
internal fun pathSegment(text: String): String = buildString {
    for (b in text.toByteArray(Charsets.UTF_8)) {
        val c = b.toInt() and 0xff
        if (c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code || c in '0'.code..'9'.code ||
            c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code
        ) {
            append(c.toChar())
        } else {
            append('%').append("0123456789ABCDEF"[c shr 4]).append("0123456789ABCDEF"[c and 15])
        }
    }
}
