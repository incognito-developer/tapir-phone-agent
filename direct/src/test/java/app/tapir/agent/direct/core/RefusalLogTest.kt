package app.tapir.agent.direct.core

import app.tapir.agent.direct.model.IntRect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class RefusalLogTest {
    private val wallet = WindowFacts(
        7, WindowKind.SYSTEM, 30, IntRect(1040, 900, 1080, 1300), active = false, focused = false,
        packageName = "com.samsung.android.spay", title = "secret title",
    )
    private val launcher = WindowFacts(2, WindowKind.APPLICATION, 1, IntRect(0, 0, 1080, 2340), true, true, "com.sec.android.app.launcher")

    @Test
    fun aDeniedWindowNamesThePackageCategoryAndItsWindowShapes() {
        val line = RefusalLog.line("screen READ", Refusal.DeniedWindow("com.samsung.android.spay", DenyCategory.HOST_EXTRA), listOf(launcher, wallet))
        assertEquals(
            "refused screen READ: DeniedWindow package=com.samsung.android.spay category=HOST_EXTRA small=false " +
                "windows=#7 SYSTEM layer=30 bounds=[1040,900,1080,1300] active=false focused=false",
            line,
        )
        assertFalse("secret" in line!!)
    }

    @Test
    fun aCoverableWindowSaysSo_andCoveredWindowsHaveTheirOwnLine() {
        val line = RefusalLog.line("screen ACT", Refusal.DeniedWindow("com.samsung.android.spay", DenyCategory.HOST_EXTRA, coverable = true), listOf(wallet))
        assertEquals(
            "refused screen ACT: DeniedWindow package=com.samsung.android.spay category=HOST_EXTRA small=true " +
                "windows=#7 SYSTEM layer=30 bounds=[1040,900,1080,1300] active=false focused=false",
            line,
        )
        assertEquals(
            "covered screen READ: package=com.samsung.android.spay #7 SYSTEM layer=30 bounds=[1040,900,1080,1300] active=false focused=false",
            RefusalLog.coveredLine("screen READ", listOf(wallet)),
        )
        assertNull(RefusalLog.coveredLine("screen READ", emptyList()))
        assertFalse("secret" in RefusalLog.coveredLine("x", listOf(wallet))!!)
    }

    @Test
    fun targetAndLaunchRefusalsToo_otherAnswersNot() {
        assertEquals(
            "refused target: TargetDenied package=com.android.systemui category=SYSTEM_UI windows=none",
            RefusalLog.line("target", Refusal.TargetDenied("com.android.systemui", DenyCategory.SYSTEM_UI), listOf(launcher)),
        )
        assertEquals(
            "refused launch: DeniedPackage package=com.example.bank category=HOST_EXTRA",
            RefusalLog.line("launch", Refusal.DeniedPackage("com.example.bank", DenyCategory.HOST_EXTRA), emptyList()),
        )
        assertNull(RefusalLog.line("screen READ", Refusal.UnknownWindow, listOf(launcher)))
        assertNull(RefusalLog.line("screen READ", null, listOf(launcher)))
    }

    @Test
    fun identicalConsecutiveLinesAreLoggedOnceUntilAnAllowedAnswer() {
        val limiter = RefusalLog.Limiter()
        assertEquals("a", limiter.take("a"))
        assertNull(limiter.take("a"))
        assertNull(limiter.take("a"))
        assertEquals("b", limiter.take("b"))
        assertEquals("a", limiter.take("a"))
        limiter.clear()
        assertEquals("a", limiter.take("a"))
    }
}
