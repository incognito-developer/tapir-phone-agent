package app.tapir.agent.direct.core

import app.tapir.agent.direct.model.IntRect
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnknownWindowWaitTest {
    private val policy = ForegroundPolicy(DenyList.standard())
    private val screen = IntRect(0, 0, 1080, 2340)

    private fun app(id: Int, pkg: String?, layer: Int = 1, active: Boolean = true, title: String? = null) =
        WindowFacts(id, WindowKind.APPLICATION, layer, screen, active = active, focused = active, packageName = pkg, title = title)

    private val launcher = listOf(app(1, "com.example.launcher"))

    /** Tapir's activity leaving: its window is in the list for a moment without a root. */
    private val leaving = listOf(app(1, "com.example.launcher", layer = 1, active = false), app(2, null, layer = 2, title = "secret title"))

    private class Clock {
        val waits = mutableListOf<Long>()
        val total get() = waits.sum()
    }

    private fun check(screens: List<List<WindowFacts>>, clock: Clock, mayRetry: () -> Boolean = { true }, unknowns: MutableList<Int>? = null) =
        runBlocking {
            var i = 0
            UnknownWindowWait.run(
                attempt = { val f = screens[minOf(i++, screens.lastIndex)]; f to policy.checkScreen(f, GatePurpose.READ) },
                wait = { clock.waits += it },
                mayRetry = mayRetry,
                onUnknown = { tries, _ -> unknowns?.add(tries) },
            )
        }

    @Test
    fun anAllowedScreenIsCheckedOnce() {
        val clock = Clock()
        val r = check(listOf(launcher), clock)
        assertNull(r.refusal)
        assertEquals(1, r.tries)
        assertTrue(clock.waits.isEmpty())
    }

    @Test
    fun aRootlessWindowThatGetsItsRootIsAllowedAfterAShortWait() {
        val clock = Clock()
        val unknowns = mutableListOf<Int>()
        val r = check(listOf(leaving, leaving, launcher), clock, unknowns = unknowns)
        assertNull(r.refusal)
        assertEquals(3, r.tries)
        assertEquals(launcher, r.value)
        assertEquals(listOf(100L, 200L), clock.waits)
        assertEquals(listOf(1), unknowns, "the first unknown answer is reported; a cleared one is not reported again")
    }

    @Test
    fun aWindowThatStaysRootlessIsRefusedAfterTheWait() {
        val clock = Clock()
        val unknowns = mutableListOf<Int>()
        val r = check(listOf(leaving), clock, unknowns = unknowns)
        assertEquals(Refusal.UnknownWindow, r.refusal)
        assertEquals(UnknownWindowWait.WAITS_MILLIS.size + 1, r.tries)
        assertEquals(1800L, clock.total)
        assertTrue(clock.total in 1500L..2000L)
        assertEquals(listOf(1, r.tries), unknowns)
    }

    @Test
    fun aDeniedWindowIsNotRetried() {
        val clock = Clock()
        val settings = listOf(app(1, "com.android.settings"))
        val r = check(listOf(settings, launcher), clock)
        assertTrue(r.refusal is Refusal.DeniedWindow)
        assertEquals(1, r.tries)
        assertTrue(clock.waits.isEmpty())
    }

    @Test
    fun anUnknownWindowThatTurnsOutDeniedIsRefusedAsDenied() {
        val clock = Clock()
        val tapir = listOf(app(1, "com.example.launcher", active = false), app(2, "app.tapir.agent", layer = 2))
        val r = check(listOf(leaving, tapir, launcher), clock)
        assertEquals(Refusal.DeniedWindow("app.tapir.agent", DenyCategory.TAPIR_OWN), r.refusal)
        assertEquals(2, r.tries)
    }

    @Test
    fun theWaitEndsWhenTheSessionStopsBeingActive() {
        val clock = Clock()
        var active = true
        val r = runBlocking {
            UnknownWindowWait.run(
                attempt = { leaving to policy.checkScreen(leaving, GatePurpose.ACT) },
                wait = { clock.waits += it; active = false },
                mayRetry = { active },
            )
        }
        assertEquals(Refusal.UnknownWindow, r.refusal, "still refused: nothing is allowed by stopping early")
        assertEquals(1, r.tries)
        assertEquals(listOf(100L), clock.waits)
    }

    @Test
    fun rootlessWindowsAreDescribedWithoutTheirTitle() {
        val lines = UnknownWindowWait.rootless(leaving)
        assertEquals(listOf("#2 APPLICATION layer=2 bounds=[0,0,1080,2340] active=true focused=true title=true"), lines)
        assertFalse(lines.any { "secret" in it })
    }
}
