package app.tapir.agent.direct.core

import app.tapir.agent.direct.model.IntRect
import app.tapir.agent.direct.model.ScreenSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Small passive windows of denied packages: when they are covered and when they still refuse. */
class SmallWindowsTest {
    private val size = ScreenSize(1080, 2340)
    private val full = IntRect(0, 0, 1080, 2340)
    private val host = "app.tapir.agent"
    private val wallet = "com.samsung.android.spay"
    private var cover = true
    private val forbidden = mutableSetOf(wallet, "com.android.systemui")
    private val policy = ForegroundPolicy(DenyList.hostDecides(setOf(host), { it in forbidden }), coverSmallWindows = { cover })

    private val launcher = WindowFacts(1, WindowKind.APPLICATION, 1, full, true, true, "com.sec.android.app.launcher")
    private val statusBar = WindowFacts(10, WindowKind.SYSTEM, 20, IntRect(0, 0, 1080, 80), false, false, "com.android.systemui")

    /** The handle seen on the phone: NAVIGATION_BAR_PANEL, 522 x 72 px at the bottom. */
    private fun handle(
        bounds: IntRect = IntRect(279, 2268, 801, 2340),
        kind: WindowKind = WindowKind.SYSTEM,
        active: Boolean = false,
        focused: Boolean = false,
        pkg: String = wallet,
    ) = WindowFacts(7, kind, 30, bounds, active, focused, pkg)

    private fun check(vararg w: WindowFacts, purpose: GatePurpose = GatePurpose.READ) = policy.screenCheck(listOf(launcher, statusBar) + w, purpose, size)

    /** 5 % of 1080 x 2340 is 126,360 px; a 1080-wide window of 117 rows is 126,360. */
    private val atLimit = IntRect(0, 1000, 1080, 1117)
    private val overLimit = IntRect(0, 1000, 1080, 1118)

    @Test
    fun theWalletHandleIsCoveredNotRefused() {
        val r = check(handle())
        assertNull(r.refusal)
        assertEquals(listOf(7), r.covered.map { it.id })
        for (p in GatePurpose.entries) assertNull(check(handle(), purpose = p).refusal, p.name)
    }

    @Test
    fun aWindowAtTheLimitIsCovered_onePixelRowMoreRefuses() {
        assertNull(check(handle(atLimit)).refusal)
        assertEquals(Refusal.DeniedWindow(wallet, DenyCategory.HOST_EXTRA), check(handle(overLimit)).refusal)
        assertTrue(SmallWindows.qualifies(handle(atLimit), DenyCategory.HOST_EXTRA, size))
        assertTrue(!SmallWindows.qualifies(handle(overLimit), DenyCategory.HOST_EXTRA, size))
    }

    @Test
    fun focusedOrActiveRefusesAgain() {
        assertEquals(Refusal.DeniedWindow(wallet, DenyCategory.HOST_EXTRA), check(handle(focused = true)).refusal)
        assertEquals(Refusal.DeniedWindow(wallet, DenyCategory.HOST_EXTRA), check(handle(active = true)).refusal)
    }

    @Test
    fun onlySystemKindQualifies() {
        for (k in listOf(WindowKind.APPLICATION, WindowKind.INPUT_METHOD, WindowKind.UNKNOWN)) {
            assertEquals(Refusal.DeniedWindow(wallet, DenyCategory.HOST_EXTRA), check(handle(kind = k)).refusal, k.name)
        }
        // The app itself open (an application window), even a small one such as picture-in-picture.
        val pip = handle(IntRect(600, 1500, 1000, 1725), kind = WindowKind.APPLICATION)
        assertTrue(check(pip).refusal is Refusal.DeniedWindow)
    }

    @Test
    fun tapirsOwnSmallWindowIsNeverCovered() {
        val own = handle(pkg = host)
        assertEquals(Refusal.DeniedWindow(host, DenyCategory.TAPIR_OWN), check(own).refusal)
        assertEquals(Refusal.DeniedWindow("$host.lab", DenyCategory.TAPIR_OWN), check(handle(pkg = "$host.lab")).refusal)
        assertTrue(!SmallWindows.qualifies(own, DenyCategory.HOST_EXTRA, size), "Tapir's prefix alone excludes it")
    }

    @Test
    fun systemUiKeepsItsOwnRule() {
        val shadeHandle = WindowFacts(8, WindowKind.SYSTEM, 31, IntRect(0, 0, 200, 80), active = true, focused = false, packageName = "com.android.systemui")
        assertEquals(Refusal.DeniedWindow("com.android.systemui", DenyCategory.SYSTEM_UI), check(shadeHandle).refusal)
        // Inert chrome is simply ignored, not covered.
        assertEquals(emptyList(), check(handle()).covered.filter { it.packageName == "com.android.systemui" })
    }

    @Test
    fun optionOffRefusesAndSaysTheWindowWasCoverable() {
        cover = false
        assertEquals(Refusal.DeniedWindow(wallet, DenyCategory.HOST_EXTRA, coverable = true), check(handle()).refusal)
        assertEquals(Refusal.DeniedWindow(wallet, DenyCategory.HOST_EXTRA, coverable = false), check(handle(focused = true)).refusal)
        // The module's default is off.
        val strict = ForegroundPolicy(DenyList.hostDecides(setOf(host), { it in forbidden }))
        assertEquals(Refusal.DeniedWindow(wallet, DenyCategory.HOST_EXTRA, coverable = true), strict.checkScreen(listOf(launcher, handle()), GatePurpose.READ, size))
    }

    @Test
    fun withoutAScreenSizeNothingQualifies() {
        assertEquals(Refusal.DeniedWindow(wallet, DenyCategory.HOST_EXTRA), policy.checkScreen(listOf(launcher, handle()), GatePurpose.READ))
    }

    @Test
    fun aForbiddenAppBelowACoveredWindowStillRefuses() {
        forbidden += "com.example.bank"
        val bank = WindowFacts(2, WindowKind.APPLICATION, 2, full, true, true, "com.example.bank")
        assertEquals(Refusal.DeniedWindow("com.example.bank", DenyCategory.HOST_EXTRA), check(bank, handle()).refusal)
    }

    @Test
    fun aCoveredWindowIsNeverReadAndNeverATarget() {
        val windows = listOf(launcher, statusBar, handle())
        assertEquals(listOf(1), policy.readableWindows(windows, OverlayGeometry.NONE).map { it.id })
        // A tap on it and a swipe that starts on it are refused as before.
        assertEquals(Refusal.TargetDenied(wallet, DenyCategory.HOST_EXTRA), policy.checkTarget(windows, 540f, 2300f, OverlayGeometry.NONE))
        assertEquals(Refusal.TargetDenied(wallet, DenyCategory.HOST_EXTRA), policy.checkNodeWindow(handle()))
        // Next to it is fine.
        assertNull(policy.checkTarget(windows, 100f, 2300f, OverlayGeometry.NONE))
    }

    @Test
    fun theMaskCoversTheWholeWindowInAScaledFrame() {
        val r = IntRect(279, 2268, 801, 2340)
        assertEquals(listOf(r), FrameMask.pixelRects(listOf(r), size, 1080, 2340))
        // Half size: rounded outward, so no edge pixel of the window survives.
        assertEquals(listOf(IntRect(139, 1134, 401, 1170)), FrameMask.pixelRects(listOf(r), size, 540, 1170))
        // A third: 279/3 = 93, 2268/3 = 756, 801/3 = 267, 2340/3 = 780.
        assertEquals(listOf(IntRect(93, 756, 267, 780)), FrameMask.pixelRects(listOf(r), size, 360, 780))
        // Clipped to the frame; empty ones dropped.
        assertEquals(listOf(IntRect(1000, 0, 1080, 50)), FrameMask.pixelRects(listOf(IntRect(1000, -20, 1200, 50)), size, 1080, 2340))
        assertEquals(emptyList(), FrameMask.pixelRects(listOf(IntRect(2000, 0, 2100, 10)), size, 1080, 2340))
    }
}
