package app.tapir.agent.hand.client

import app.tapir.agent.hand.IHandService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class HandErrorTest {
    @Test
    fun codesAreStable() {
        // These numbers are a wire contract; changing one breaks old logs and mixed builds.
        assertEquals(0, IHandService.ERROR_UNKNOWN)
        assertEquals(1, IHandService.ERROR_UNKNOWN_DISPLAY)
        assertEquals(2, IHandService.ERROR_LAUNCH_REFUSED_TASK_ON_DEFAULT_DISPLAY)
        assertEquals(3, IHandService.ERROR_PACKAGE_NOT_LAUNCHABLE)
        assertEquals(4, IHandService.ERROR_DISPLAY_CREATION_FAILED)
        assertEquals(5, IHandService.ERROR_CALLER_NOT_ALLOWED)
        assertEquals(6, IHandService.ERROR_BAD_ARGUMENT)
        assertEquals(7, IHandService.ERROR_UNSUPPORTED_TEXT)
        assertEquals(8, IHandService.ERROR_PLATFORM_FAILURE)
        assertEquals(100, IHandService.ERROR_SCREEN_RELEASED)
        assertEquals(101, IHandService.ERROR_HAND_NOT_ALIVE)
        assertEquals(listOf(9, 10, 11, 12, 13, 14, 15, 16), listOf(
            IHandService.ERROR_UI_AUTOMATION_UNAVAILABLE, IHandService.ERROR_UI_AUTOMATION_BUSY,
            IHandService.ERROR_NO_FOCUSED_FIELD, IHandService.ERROR_STALE_READING, IHandService.ERROR_ELEMENT_CHANGED,
            IHandService.ERROR_FIELD_REJECTED_TEXT, IHandService.ERROR_SCREEN_DENIED, IHandService.ERROR_NO_SUCH_ELEMENT,
        ))
        assertEquals(8, IHandService.PROTOCOL_VERSION)
    }

    @Test
    fun launchRefusedSaysWhetherTheTaskIsVisibleOnTheMainDisplay() {
        fun refused(message: String) = HandError.wrap(
            IllegalStateException(app.tapir.agent.hand.HandWire.format(IHandService.ERROR_LAUNCH_REFUSED_TASK_ON_DEFAULT_DISPLAY, message)),
        ) as HandError.LaunchRefused
        assertEquals(true, refused("com.android.chrome is open on the main display ...; refusing visible=true").visibleOnMain)
        assertEquals(false, refused("com.android.chrome is open on the main display ...; refusing visible=false").visibleOnMain)
        assertEquals(null, refused("com.android.chrome is open on the main display ...; refusing").visibleOnMain, "older hand, or not known")
        assertEquals(null, HandError.LaunchRefused(null).visibleOnMain)
    }

    @Test
    fun screenDeniedCarriesCategoryAndPackage() {
        val e = HandError.fromCode(IHandService.ERROR_SCREEN_DENIED, "denied: category=SETTINGS package=com.android.settings")
        assertIs<HandError.ScreenDenied>(e)
        assertEquals("SETTINGS", e.category)
        assertEquals("com.android.settings", e.packageName)
        val u = HandError.fromCode(IHandService.ERROR_SCREEN_DENIED, "denied: category=UNKNOWN_WINDOW") as HandError.ScreenDenied
        assertEquals("UNKNOWN_WINDOW", u.category)
        assertEquals(null, u.packageName)
        assertIs<IllegalArgumentException>(HandError.fromCode(IHandService.ERROR_NO_SUCH_ELEMENT, null))
    }

    @Test
    fun everyWireCodeMapsToItsCase() {
        val cases = mapOf(
            IHandService.ERROR_UNKNOWN_DISPLAY to HandError.UnknownDisplay::class,
            IHandService.ERROR_LAUNCH_REFUSED_TASK_ON_DEFAULT_DISPLAY to HandError.LaunchRefused::class,
            IHandService.ERROR_PACKAGE_NOT_LAUNCHABLE to HandError.PackageNotLaunchable::class,
            IHandService.ERROR_DISPLAY_CREATION_FAILED to HandError.DisplayCreationFailed::class,
            IHandService.ERROR_CALLER_NOT_ALLOWED to HandError.CallerNotAllowed::class,
            IHandService.ERROR_BAD_ARGUMENT to HandError.BadArgument::class,
            IHandService.ERROR_UNSUPPORTED_TEXT to HandError.UnsupportedText::class,
            IHandService.ERROR_PLATFORM_FAILURE to HandError.PlatformFailure::class,
            IHandService.ERROR_HAND_NOT_ALIVE to HandError.HandNotAlive::class,
            IHandService.ERROR_UI_AUTOMATION_UNAVAILABLE to HandError.UiAutomationUnavailable::class,
            IHandService.ERROR_UI_AUTOMATION_BUSY to HandError.UiAutomationBusy::class,
            IHandService.ERROR_NO_FOCUSED_FIELD to HandError.NoFocusedField::class,
            IHandService.ERROR_STALE_READING to HandError.StaleReading::class,
            IHandService.ERROR_ELEMENT_CHANGED to HandError.ElementChanged::class,
            IHandService.ERROR_FIELD_REJECTED_TEXT to HandError.FieldRejectedText::class,
            IHandService.ERROR_SCREEN_DENIED to HandError.ScreenDenied::class,
            IHandService.ERROR_NO_SUCH_ELEMENT to HandError.NoSuchElement::class,
        )
        for ((code, type) in cases) {
            val e = HandError.fromCode(code, "msg $code")
            assertTrue(type.isInstance(e), "code $code -> ${e::class}")
            assertEquals(code, e.code)
            assertEquals("msg $code", e.message)
        }
    }

    @Test
    fun unknownCodeIsKept() {
        val e = HandError.fromCode(42, "from a newer hand")
        assertIs<HandError.Unknown>(e)
        assertEquals(42, e.code)
    }

    @Test
    fun casesKeepTheirPreviousExceptionTypes() {
        // Callers written before HandError catch these base classes (e.g. the app's launch result).
        assertIs<IllegalArgumentException>(HandError.fromCode(IHandService.ERROR_PACKAGE_NOT_LAUNCHABLE, null))
        assertIs<IllegalArgumentException>(HandError.fromCode(IHandService.ERROR_UNKNOWN_DISPLAY, null))
        assertIs<IllegalArgumentException>(HandError.fromCode(IHandService.ERROR_UNSUPPORTED_TEXT, null))
        assertIs<IllegalStateException>(HandError.fromCode(IHandService.ERROR_LAUNCH_REFUSED_TASK_ON_DEFAULT_DISPLAY, null))
        assertIs<IllegalStateException>(HandError.fromCode(IHandService.ERROR_DISPLAY_CREATION_FAILED, null))
        assertIs<SecurityException>(HandError.fromCode(IHandService.ERROR_CALLER_NOT_ALLOWED, null))
        val released = HandError.ScreenReleased(7, handDied = false)
        assertIs<IllegalStateException>(released)
        assertEquals(IHandService.ERROR_SCREEN_RELEASED, released.code)
        assertTrue(HandError.ScreenReleased(7, handDied = true).message!!.contains("hand process died"))
    }

    @Test
    fun wrapLeavesNonHandFailuresAlone() {
        val cancel = kotlinx.coroutines.CancellationException("caller cancelled")
        assertSame(cancel, HandError.wrap(cancel))
        val arg = IllegalArgumentException("client-side check")
        assertSame(arg, HandError.wrap(arg))
        val typed = HandError.LaunchRefused("x")
        assertSame(typed, HandError.wrap(typed))
        val sec = SecurityException("Caller uid 99010 is not allowed")
        val wrapped = HandError.wrap(sec)
        assertIs<HandError.CallerNotAllowed>(wrapped)
        assertSame(sec, wrapped.cause)
    }
}
