package app.tapir.agent.hand.server

import app.tapir.agent.hand.HandWire
import app.tapir.agent.hand.IHandService

/**
 * How the hand reports failures across binder (see the header of IHandService.aidl): an
 * IllegalArgumentException / IllegalStateException in [HandWire] form carrying an
 * `IHandService.ERROR_*` code, or SecurityException for a caller that is not the host (thrown in
 * HandService.onTransact only).
 */
internal object HandFailure {
    fun of(code: Int, message: String): RuntimeException {
        val text = HandWire.format(code, message)
        return if (HandWire.isArgumentCode(code)) IllegalArgumentException(text) else IllegalStateException(text)
    }

    fun unknownDisplay(displayId: Int): RuntimeException =
        of(IHandService.ERROR_UNKNOWN_DISPLAY, "display $displayId was not created by this hand session")

    fun badArgument(message: String): RuntimeException = of(IHandService.ERROR_BAD_ARGUMENT, message)

    /** `require` for binder arguments: fails with ERROR_BAD_ARGUMENT. */
    inline fun requireArg(ok: Boolean, message: () -> String) {
        if (!ok) throw badArgument(message())
    }

    /**
     * The code for an exception that escaped a binder method without being given one, or null if
     * it is already in wire form. Pure, so it is unit-tested on the JVM.
     *  - IllegalArgumentException (a missed argument check)       -> ERROR_BAD_ARGUMENT
     *  - IllegalStateException, incl. HiddenApiException           -> ERROR_PLATFORM_FAILURE
     *  - SecurityException from a *system service* we called       -> ERROR_PLATFORM_FAILURE
     *    (SecurityException on the wire means "caller not allowed" and nothing else)
     *  - anything else                                             -> ERROR_PLATFORM_FAILURE
     */
    fun codeFor(t: Throwable): Int? = when {
        (t is IllegalArgumentException || t is IllegalStateException) && HandWire.parse(t.message) != null -> null
        t is IllegalArgumentException -> IHandService.ERROR_BAD_ARGUMENT
        else -> IHandService.ERROR_PLATFORM_FAILURE
    }

    /** Message for [codeFor]'s cases: keeps the exception class so logs stay actionable. */
    fun describe(t: Throwable): String = "${t.javaClass.simpleName}: ${t.message ?: "(no message)"}"

    fun toWire(t: RuntimeException): RuntimeException {
        val code = codeFor(t) ?: return t
        return of(code, describe(t))
    }
}
