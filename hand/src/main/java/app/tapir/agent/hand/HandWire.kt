package app.tapir.agent.hand

/**
 * How a typed failure crosses binder: as an IllegalArgumentException or IllegalStateException
 * (both are written and re-created by Parcel.writeException / readException with their message
 * intact) whose message starts with `[hand-error <code>] `. ServiceSpecificException would carry
 * the code natively, but it is not in the public SDK, and reading its errorCode in the app would
 * need reflection on a non-SDK field. Pure, shared by the hand and the client, unit-tested.
 */
internal object HandWire {
    private const val PREFIX = "[hand-error "
    private val pattern = Regex("""^\[hand-error (\d{1,9})] (.*)$""", RegexOption.DOT_MATCHES_ALL)

    fun format(code: Int, message: String): String {
        require(code >= 0) { "negative code" }
        return "$PREFIX$code] $message"
    }

    /** (code, message) if [message] is in wire form, else null. */
    fun parse(message: String?): Pair<Int, String>? {
        if (message == null || !message.startsWith(PREFIX)) return null
        val m = pattern.matchEntire(message) ?: return null
        val code = m.groupValues[1].toIntOrNull() ?: return null
        return code to m.groupValues[2]
    }

    /** Codes sent as IllegalArgumentException (the caller passed something wrong); the rest go as IllegalStateException. */
    fun isArgumentCode(code: Int): Boolean = code == IHandService.ERROR_UNKNOWN_DISPLAY ||
        code == IHandService.ERROR_PACKAGE_NOT_LAUNCHABLE ||
        code == IHandService.ERROR_BAD_ARGUMENT ||
        code == IHandService.ERROR_UNSUPPORTED_TEXT ||
        code == IHandService.ERROR_NO_SUCH_ELEMENT
}
