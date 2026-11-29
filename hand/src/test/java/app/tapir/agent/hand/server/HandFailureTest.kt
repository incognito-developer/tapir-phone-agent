package app.tapir.agent.hand.server

import app.tapir.agent.hand.IHandService
import kotlin.test.Test
import kotlin.test.assertEquals

class HandFailureTest {
    @Test
    fun unclassifiedExceptionsGetCodes() {
        assertEquals(IHandService.ERROR_BAD_ARGUMENT, HandFailure.codeFor(IllegalArgumentException("x")))
        assertEquals(IHandService.ERROR_PLATFORM_FAILURE, HandFailure.codeFor(IllegalStateException("x")))
        // A system service refusing shell is a platform failure; SecurityException on the wire
        // is reserved for "caller not allowed".
        assertEquals(IHandService.ERROR_PLATFORM_FAILURE, HandFailure.codeFor(SecurityException("x")))
        assertEquals(IHandService.ERROR_PLATFORM_FAILURE, HandFailure.codeFor(NullPointerException()))
    }

    @Test
    fun describeKeepsClassAndMessage() {
        assertEquals("IllegalStateException: boom", HandFailure.describe(IllegalStateException("boom")))
        assertEquals("NullPointerException: (no message)", HandFailure.describe(NullPointerException()))
    }
}

class HandWireTest {
    @Test
    fun roundTripsThroughTheMessage() {
        val e = HandFailure.of(app.tapir.agent.hand.IHandService.ERROR_LAUNCH_REFUSED_TASK_ON_DEFAULT_DISPLAY, "pkg is open\non main")
        kotlin.test.assertIs<IllegalStateException>(e)
        assertEquals("[hand-error 2] pkg is open\non main", e.message)
        assertEquals(2 to "pkg is open\non main", app.tapir.agent.hand.HandWire.parse(e.message))
        kotlin.test.assertIs<IllegalArgumentException>(HandFailure.unknownDisplay(5))
        // Already coded: left alone by the onTransact safety net.
        kotlin.test.assertNull(HandFailure.codeFor(e))
        kotlin.test.assertSame(e, HandFailure.toWire(e))
    }

    @Test
    fun rejectsLookalikes() {
        val parse = app.tapir.agent.hand.HandWire::parse
        kotlin.test.assertNull(parse(null))
        kotlin.test.assertNull(parse("display 3 was not created"))
        kotlin.test.assertNull(parse("[hand-error x] nope"))
        kotlin.test.assertNull(parse("[hand-error 3]missing space"))
        kotlin.test.assertNull(parse("prefix [hand-error 3] not at start"))
    }

    @Test
    fun clientDecodesWireExceptions() {
        val wire = HandFailure.of(app.tapir.agent.hand.IHandService.ERROR_PACKAGE_NOT_LAUNCHABLE, "x is not installed")
        val typed = app.tapir.agent.hand.client.HandError.wrap(wire)
        kotlin.test.assertIs<app.tapir.agent.hand.client.HandError.PackageNotLaunchable>(typed)
        assertEquals("x is not installed", typed.message)
        kotlin.test.assertSame(wire, typed.cause)
        // An uncoded client-side IllegalStateException stays what it is.
        val plain = IllegalStateException("no frame within 3000 ms")
        kotlin.test.assertSame(plain, app.tapir.agent.hand.client.HandError.wrap(plain))
    }
}
