package app.tapir.agent.hand.client

import android.os.DeadObjectException
import android.os.RemoteException
import app.tapir.agent.hand.HandWire
import app.tapir.agent.hand.IHandService
import kotlin.coroutines.cancellation.CancellationException

/**
 * Typed failures of the hand and of [app.tapir.agent.hand.screen.VirtualScreen].
 *
 * Every case is a real exception with a stable [code] (one of the `IHandService.ERROR_*`
 * constants) and a message meant for logs. To stay compatible with callers written before these
 * types existed, each case extends the exception class that was thrown for it before:
 * [IllegalArgumentException] for "bad input" cases, [SecurityException] for [CallerNotAllowed]
 * and [IllegalStateException] for everything else.
 *
 * ```
 * try { screen.launchApp(pkg) } catch (e: Exception) {
 *     when (e as? HandError) {
 *         is HandError.LaunchRefused -> ...
 *         is HandError.ScreenReleased -> ...
 *         null -> throw e
 *         else -> ...
 *     }
 * }
 * ```
 */
sealed interface HandError {
    /** One of the `IHandService.ERROR_*` constants. */
    val code: Int

    /** For logs; not stable. */
    val message: String?

    /** The display id is not one the connected hand created (or it was already released there). */
    class UnknownDisplay(message: String?, cause: Throwable? = null) :
        IllegalArgumentException(message, cause), HandError {
        override val code: Int get() = IHandService.ERROR_UNKNOWN_DISPLAY
    }

    /** The package has a task on the main display and its activity would reuse it; not launched. */
    class LaunchRefused(message: String?, cause: Throwable? = null) :
        IllegalStateException(message, cause), HandError {
        override val code: Int get() = IHandService.ERROR_LAUNCH_REFUSED_TASK_ON_DEFAULT_DISPLAY

        /** Whether that task is visible on the main display now; null when the hand could not tell (or is older). */
        val visibleOnMain: Boolean? = message?.let { VISIBLE.find(it)?.groupValues?.get(1)?.toBooleanStrictOrNull() }

        private companion object {
            val VISIBLE = Regex(""" visible=(true|false)$""")
        }
    }

    /** Not installed for this user, or no (exported) launchable activity. */
    class PackageNotLaunchable(message: String?, cause: Throwable? = null) :
        IllegalArgumentException(message, cause), HandError {
        override val code: Int get() = IHandService.ERROR_PACKAGE_NOT_LAUNCHABLE
    }

    /** No display was created, e.g. "destroy content on removal" could not be confirmed. */
    class DisplayCreationFailed(message: String?, cause: Throwable? = null) :
        IllegalStateException(message, cause), HandError {
        override val code: Int get() = IHandService.ERROR_DISPLAY_CREATION_FAILED
    }

    /** The hand refused this app's uid (it serves exactly one host app). */
    class CallerNotAllowed(message: String?, cause: Throwable? = null) :
        SecurityException(message, cause), HandError {
        override val code: Int get() = IHandService.ERROR_CALLER_NOT_ALLOWED
    }

    /** An argument the hand rejected (size, dpi, key code, power keys...). */
    class BadArgument(message: String?, cause: Throwable? = null) :
        IllegalArgumentException(message, cause), HandError {
        override val code: Int get() = IHandService.ERROR_BAD_ARGUMENT
    }

    /** Text with characters the key-event path cannot type (e.g. Hangul); nothing was typed. */
    class UnsupportedText(message: String?, cause: Throwable? = null) :
        IllegalArgumentException(message, cause), HandError {
        override val code: Int get() = IHandService.ERROR_UNSUPPORTED_TEXT
    }

    /** The platform refused or a hidden API is missing on this release (see the message). */
    class PlatformFailure(message: String?, cause: Throwable? = null) :
        IllegalStateException(message, cause), HandError {
        override val code: Int get() = IHandService.ERROR_PLATFORM_FAILURE
    }

    // ---- screen reading (protocol 4) ----

    /** UiAutomation could not be created/connected, or accessibility does not report the display's windows. */
    class UiAutomationUnavailable(message: String?, cause: Throwable? = null) :
        IllegalStateException(message, cause), HandError {
        override val code: Int get() = IHandService.ERROR_UI_AUTOMATION_UNAVAILABLE
    }

    /** Another UiAutomation (uiautomator, instrumentation) is connected, or the reader is busy. Retry later. */
    class UiAutomationBusy(message: String?, cause: Throwable? = null) :
        IllegalStateException(message, cause), HandError {
        override val code: Int get() = IHandService.ERROR_UI_AUTOMATION_BUSY
    }

    /** No input-focused field on the display. */
    class NoFocusedField(message: String?, cause: Throwable? = null) :
        IllegalStateException(message, cause), HandError {
        override val code: Int get() = IHandService.ERROR_NO_FOCUSED_FIELD
    }

    /** The reading is not the latest, or the display was acted on since. Read again. */
    class StaleReading(message: String?, cause: Throwable? = null) :
        IllegalStateException(message, cause), HandError {
        override val code: Int get() = IHandService.ERROR_STALE_READING
    }

    /** The element is no longer where the reading saw it. Read again. */
    class ElementChanged(message: String?, cause: Throwable? = null) :
        IllegalStateException(message, cause), HandError {
        override val code: Int get() = IHandService.ERROR_ELEMENT_CHANGED
    }

    /** Not editable, no set-text support, refused by the field, or insert into a non-empty password field. */
    class FieldRejectedText(message: String?, cause: Throwable? = null) :
        IllegalStateException(message, cause), HandError {
        override val code: Int get() = IHandService.ERROR_FIELD_REJECTED_TEXT
    }

    /**
     * A denied window or task is on the display (permission dialog, installer, Settings,
     * accessibility/security pages, accounts, Tapir itself) or an app window of unknown package.
     * [category] is a DenyCategory name or "UNKNOWN_WINDOW"; [packageName] null for the latter.
     */
    class ScreenDenied(message: String?, cause: Throwable? = null) :
        IllegalStateException(message, cause), HandError {
        override val code: Int get() = IHandService.ERROR_SCREEN_DENIED
        val category: String? = message?.let { CATEGORY.find(it)?.groupValues?.get(1) }
        val packageName: String? = message?.let { PACKAGE.find(it)?.groupValues?.get(1) }

        private companion object {
            val CATEGORY = Regex("""category=([A-Z_]+)""")
            val PACKAGE = Regex("""package=([A-Za-z0-9_.]+)""")
        }
    }

    /** The reading has no element with that number. */
    class NoSuchElement(message: String?, cause: Throwable? = null) :
        IllegalArgumentException(message, cause), HandError {
        override val code: Int get() = IHandService.ERROR_NO_SUCH_ELEMENT
    }

    /**
     * The screen was released, by [release][app.tapir.agent.hand.screen.VirtualScreen.release]
     * or because the hand died ([handDied]). Also what calls racing `release()` get, instead of
     * a CancellationException their caller did not ask for.
     */
    class ScreenReleased(val displayId: Int, val handDied: Boolean, cause: Throwable? = null) :
        IllegalStateException(
            "VirtualScreen $displayId was released" + if (handDied) " (hand process died)" else "",
            cause,
        ),
        HandError {
        override val code: Int get() = IHandService.ERROR_SCREEN_RELEASED
    }

    /** No hand is connected, or it died during the call. */
    class HandNotAlive(message: String?, cause: Throwable? = null) :
        IllegalStateException(message, cause), HandError {
        override val code: Int get() = IHandService.ERROR_HAND_NOT_ALIVE
    }

    /** A code this client does not know (or an unexpected failure); [code] is kept as received. */
    class Unknown(override val code: Int, message: String?, cause: Throwable? = null) :
        IllegalStateException(message, cause), HandError

    companion object {
        /** The case for a code received from the hand. Pure; [cause] is the original exception. */
        fun fromCode(code: Int, message: String?, cause: Throwable? = null): HandError = when (code) {
            IHandService.ERROR_UNKNOWN_DISPLAY -> UnknownDisplay(message, cause)
            IHandService.ERROR_LAUNCH_REFUSED_TASK_ON_DEFAULT_DISPLAY -> LaunchRefused(message, cause)
            IHandService.ERROR_PACKAGE_NOT_LAUNCHABLE -> PackageNotLaunchable(message, cause)
            IHandService.ERROR_DISPLAY_CREATION_FAILED -> DisplayCreationFailed(message, cause)
            IHandService.ERROR_CALLER_NOT_ALLOWED -> CallerNotAllowed(message, cause)
            IHandService.ERROR_BAD_ARGUMENT -> BadArgument(message, cause)
            IHandService.ERROR_UNSUPPORTED_TEXT -> UnsupportedText(message, cause)
            IHandService.ERROR_PLATFORM_FAILURE -> PlatformFailure(message, cause)
            IHandService.ERROR_HAND_NOT_ALIVE -> HandNotAlive(message, cause)
            IHandService.ERROR_UI_AUTOMATION_UNAVAILABLE -> UiAutomationUnavailable(message, cause)
            IHandService.ERROR_UI_AUTOMATION_BUSY -> UiAutomationBusy(message, cause)
            IHandService.ERROR_NO_FOCUSED_FIELD -> NoFocusedField(message, cause)
            IHandService.ERROR_STALE_READING -> StaleReading(message, cause)
            IHandService.ERROR_ELEMENT_CHANGED -> ElementChanged(message, cause)
            IHandService.ERROR_FIELD_REJECTED_TEXT -> FieldRejectedText(message, cause)
            IHandService.ERROR_SCREEN_DENIED -> ScreenDenied(message, cause)
            IHandService.ERROR_NO_SUCH_ELEMENT -> NoSuchElement(message, cause)
            // ERROR_SCREEN_RELEASED needs a display id and is produced by VirtualScreen itself.
            else -> Unknown(code, message, cause)
        }

        /**
         * Converts what a direct [IHandService] call threw into a [HandError]: a coded failure
         * from the hand by its code (see the IHandService.aidl header), SecurityException as
         * [CallerNotAllowed], DeadObjectException as [HandNotAlive], other RemoteExceptions as
         * [Unknown]. Anything else (CancellationException, Errors, client-side argument checks
         * without a code, a HandError already) is returned unchanged.
         */
        fun wrap(t: Throwable): Throwable {
            if (t is HandError || t is CancellationException || t is Error) return t
            if (t is IllegalArgumentException || t is IllegalStateException) {
                val (code, message) = HandWire.parse(t.message) ?: return t
                return fromCode(code, message, t) as Throwable
            }
            return wrapRemote(t)
        }

        private fun wrapRemote(t: Throwable): Throwable = when (t) {
            is SecurityException -> CallerNotAllowed(t.message, t)
            is DeadObjectException -> HandNotAlive("hand process died: ${t.message ?: "dead object"}", t)
            is RemoteException -> Unknown(IHandService.ERROR_UNKNOWN, "binder call failed: $t", t)
            else -> t
        }

        /** Runs a direct [IHandService] call and rethrows its failure as a [HandError]. */
        inline fun <T> call(block: () -> T): T = try {
            block()
        } catch (t: Throwable) {
            throw wrap(t)
        }
    }
}
