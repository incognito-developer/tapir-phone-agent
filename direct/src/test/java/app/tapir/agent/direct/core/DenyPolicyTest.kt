package app.tapir.agent.direct.core

import app.tapir.agent.direct.model.IntRect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DenyPolicyTest {
    private val screen = IntRect(0, 0, 1080, 2340)
    private val host = "app.tapir.agent"
    private val policy = ForegroundPolicy(DenyList.standard(ownPackages = setOf(host)))

    private fun win(id: Int, kind: WindowKind, pkg: String?, layer: Int, bounds: IntRect = screen, active: Boolean = false, focused: Boolean = false, title: String? = null) =
        WindowFacts(id, kind, layer, bounds, active, focused, pkg, title)

    private val statusBar = win(10, WindowKind.SYSTEM, "com.android.systemui", 20, IntRect(0, 0, 1080, 80))
    private val navBar = win(11, WindowKind.SYSTEM, "com.android.systemui", 21, IntRect(0, 2250, 1080, 2340))
    private val tapirPanel = win(12, WindowKind.ACCESSIBILITY_OVERLAY, host, 30, IntRect(300, 2000, 780, 2200))
    private fun appWin(pkg: String = "com.example.chat", active: Boolean = true) = win(1, WindowKind.APPLICATION, pkg, 1, active = active, focused = active)
    private fun screenWith(vararg extra: WindowFacts) = listOf(appWin(), statusBar, navBar, tapirPanel) + extra

    @Test
    fun ruleMatchingRespectsSegmentBoundaries() {
        val l = DenyList.standard()
        assertEquals(DenyCategory.SETTINGS, l.match("com.android.settings")?.category)
        assertEquals(DenyCategory.SETTINGS, l.match("com.android.settings.intelligence")?.category)
        assertNull(l.match("com.android.settingsx"))
        assertEquals(DenyCategory.TAPIR_OWN, l.match("app.tapir.agent.lab.direct")?.category)
        assertNull(l.match("app.tapir.agentx"))
        assertEquals(DenyCategory.SECURITY, l.match("com.samsung.knox.securefolder")?.category)
    }

    @Test
    fun theFullListCoversTheRequiredCategories() {
        val l = DenyList.standard(ownPackages = setOf(host))
        val expected = mapOf(
            "com.google.android.permissioncontroller" to DenyCategory.PERMISSIONS,
            "com.android.permissioncontroller" to DenyCategory.PERMISSIONS,
            "com.google.android.packageinstaller" to DenyCategory.PACKAGE_INSTALLER,
            "com.android.packageinstaller" to DenyCategory.PACKAGE_INSTALLER,
            "com.android.vending" to DenyCategory.APP_STORE,
            "com.android.settings" to DenyCategory.SETTINGS,
            "com.samsung.accessibility" to DenyCategory.ACCESSIBILITY,
            "com.google.android.marvin.talkback" to DenyCategory.ACCESSIBILITY,
            "com.android.managedprovisioning" to DenyCategory.DEVICE_ADMIN,
            "com.android.vpndialogs" to DenyCategory.SECURITY,
            "com.google.android.gms" to DenyCategory.ACCOUNTS_CREDENTIALS,
            "com.android.systemui" to DenyCategory.SYSTEM_UI,
            "android" to DenyCategory.SYSTEM_DIALOG,
            host to DenyCategory.TAPIR_OWN,
        )
        for ((pkg, cat) in expected) assertEquals(cat, l.match(pkg)?.category, pkg)
        for (ok in listOf("com.example.chat", "com.sec.android.app.launcher", "com.samsung.android.honeyboard", "com.android.chrome")) {
            assertNull(l.match(ok), ok)
        }
    }

    @Test
    fun resolvedHandlersAndHostExtrasAreAdded() {
        val l = DenyList.standard(sensitiveHandlers = setOf("com.oem.secure"), extra = setOf("com.bank.app"))
        assertEquals(DenyCategory.SENSITIVE_HANDLER, l.match("com.oem.secure")?.category)
        assertEquals(DenyCategory.HOST_EXTRA, l.match("com.bank.app")?.category)
        // Extras can only add: a duplicate of a system entry is still denied.
        assertTrue(DenyList.standard(extra = setOf("com.android.settings")).isDenied("com.android.settings"))
    }

    @Test
    fun whenTheHostDecidesOnlyTapirIsBuiltIn() {
        val forbidden = mutableSetOf("com.example.bank", "com.android.systemui")
        val l = DenyList.hostDecides(setOf(host), { it in forbidden })
        // Settings, installers, stores, the permission controller: the host's (the user's) call.
        for (pkg in listOf("com.android.settings", "com.android.packageinstaller", "com.android.vending", "com.google.android.permissioncontroller")) {
            assertNull(l.match(pkg), pkg)
        }
        assertEquals(DenyCategory.TAPIR_OWN, l.match(host)?.category)
        assertEquals(DenyCategory.TAPIR_OWN, l.match("app.tapir.agent.lab.direct")?.category)
        assertEquals(DenyCategory.HOST_EXTRA, l.match("com.example.bank")?.category)
        // A host-denied system package keeps its category, so inert chrome is still told apart.
        assertEquals(DenyCategory.SYSTEM_UI, l.match("com.android.systemui")?.category)
        forbidden += "com.android.settings"
        assertEquals(DenyCategory.SETTINGS, l.match("com.android.settings")?.category, "the host's answer is read at every check")
        // Tapir stays refused even if the host would allow it.
        assertEquals(DenyCategory.TAPIR_OWN, DenyList.hostDecides(setOf(host), { false }).match(host)?.category)
    }

    @Test
    fun anAllowedSettingsAppCanBeReadAndTouchedAndAForbiddenOneCannot() {
        val forbidden = mutableSetOf("com.android.systemui")
        val p = ForegroundPolicy(DenyList.hostDecides(setOf(host), { it in forbidden }))
        val settings = listOf(appWin("com.android.settings"), statusBar, navBar, tapirPanel)
        assertNull(p.checkScreen(settings, GatePurpose.READ))
        assertNull(p.checkTarget(settings, 500f, 1000f, OverlayGeometry.NONE))
        assertNull(p.checkLaunch("com.android.settings"))
        forbidden += "com.android.settings"
        assertEquals(Refusal.DeniedWindow("com.android.settings", DenyCategory.SETTINGS), p.checkScreen(settings, GatePurpose.READ))
        assertEquals(Refusal.DeniedPackage("com.android.settings", DenyCategory.SETTINGS), p.checkLaunch("com.android.settings"))
        assertEquals(DenyCategory.TAPIR_OWN, (p.checkLaunch(host) as Refusal.DeniedPackage).category)
    }

    @Test
    fun ordinaryAppWithInertChromeAndOwnOverlayIsAllowed() {
        assertNull(policy.checkScreen(screenWith(), GatePurpose.ACT))
        assertNull(policy.checkScreen(screenWith(), GatePurpose.READ))
    }

    @Test
    fun deniedForegroundAppsAreRefusedWithTypedResult() {
        for (pkg in listOf("com.android.settings", "com.google.android.permissioncontroller", "com.google.android.packageinstaller", "com.android.vending")) {
            val r = policy.checkScreen(listOf(appWin(pkg), statusBar, navBar), GatePurpose.READ)
            assertTrue(r is Refusal.DeniedWindow && r.packageName == pkg, pkg)
        }
    }

    @Test
    fun permissionDialogOverAnAllowedAppIsRefused() {
        val dialog = win(2, WindowKind.APPLICATION, "com.google.android.permissioncontroller", 5, IntRect(100, 900, 980, 1500), active = true, focused = true)
        val r = policy.checkScreen(listOf(appWin(active = false), dialog, statusBar), GatePurpose.ACT)
        assertEquals(Refusal.DeniedWindow("com.google.android.permissioncontroller", DenyCategory.PERMISSIONS), r)
    }

    @Test
    fun deniedAppInSplitScreenIsRefusedEvenIfNotActive() {
        val settingsHalf = win(3, WindowKind.APPLICATION, "com.android.settings", 2, IntRect(0, 1170, 1080, 2340))
        assertTrue(policy.checkScreen(listOf(appWin(), settingsHalf), GatePurpose.ACT) is Refusal.DeniedWindow)
    }

    @Test
    fun activeSystemUiIsRefusedInertChromeIsNot() {
        val shade = win(13, WindowKind.SYSTEM, "com.android.systemui", 25, active = true, focused = true)
        assertEquals(Refusal.DeniedWindow("com.android.systemui", DenyCategory.SYSTEM_UI), policy.checkScreen(screenWith(shade), GatePurpose.READ))
    }

    @Test
    fun ownAppIsRefusedExceptForNavigatingAway() {
        val own = listOf(appWin(host), statusBar, navBar)
        assertEquals(Refusal.DeniedWindow(host, DenyCategory.TAPIR_OWN), policy.checkScreen(own, GatePurpose.ACT))
        assertEquals(Refusal.DeniedWindow(host, DenyCategory.TAPIR_OWN), policy.checkScreen(own, GatePurpose.READ))
        assertNull(policy.checkScreen(own, GatePurpose.NAVIGATE_AWAY))
        // Navigating away never excuses a system category.
        assertTrue(policy.checkScreen(listOf(appWin("com.android.settings")), GatePurpose.NAVIGATE_AWAY) is Refusal.DeniedWindow)
    }

    @Test
    fun unknownApplicationWindowFailsClosed() {
        assertEquals(Refusal.UnknownWindow, policy.checkScreen(listOf(appWin(), win(4, WindowKind.APPLICATION, null, 3)), GatePurpose.READ))
        // An unknown-package system window is ignored for the screen check but never a target.
        val sys = win(5, WindowKind.SYSTEM, null, 40, IntRect(0, 0, 100, 100))
        assertNull(policy.checkScreen(listOf(appWin(), sys), GatePurpose.READ))
        assertEquals(Refusal.UnknownWindow, policy.checkTarget(listOf(appWin(), sys), 50f, 50f, OverlayGeometry.NONE))
    }

    @Test
    fun testTargetExemptsOnlyTheTitledOwnWindow() {
        val lab = "app.tapir.agent.lab.direct"
        val p = ForegroundPolicy(DenyList.standard(setOf(lab)), setOf(TestTarget(lab, "Tapir direct test dummy")))
        val dummy = win(1, WindowKind.APPLICATION, lab, 1, active = true, title = "Tapir direct test dummy")
        val labMain = win(1, WindowKind.APPLICATION, lab, 1, active = true, title = "Tapir direct lab")
        assertNull(p.checkScreen(listOf(dummy, statusBar), GatePurpose.ACT))
        assertEquals(Refusal.DeniedWindow(lab, DenyCategory.TAPIR_OWN), p.checkScreen(listOf(labMain, statusBar), GatePurpose.ACT))
        // A test target can never exempt a system package, even with a matching title.
        val p2 = ForegroundPolicy(DenyList.standard(), setOf(TestTarget("com.android.settings", "x")))
        assertTrue(p2.checkScreen(listOf(win(1, WindowKind.APPLICATION, "com.android.settings", 1, title = "x")), GatePurpose.ACT) is Refusal.DeniedWindow)
        // Launching is never exempted.
        assertTrue(p.checkLaunch(lab) is Refusal.DeniedPackage)
    }

    @Test
    fun targetsUnderStatusBarOrNavBarAreRefused() {
        val w = screenWith()
        assertEquals(Refusal.TargetDenied("com.android.systemui", DenyCategory.SYSTEM_UI), policy.checkTarget(w, 500f, 40f, OverlayGeometry.NONE))
        assertEquals(Refusal.TargetDenied("com.android.systemui", DenyCategory.SYSTEM_UI), policy.checkTarget(w, 500f, 2300f, OverlayGeometry.NONE))
        assertNull(policy.checkTarget(w, 500f, 1000f, OverlayGeometry.NONE))
    }

    @Test
    fun gesturesPassThroughThePanelButNotWhileTheUserTypes() {
        val w = screenWith()
        val underPanel = OverlayGeometry(IntRect(300, 2000, 780, 2200), panelInputFocused = false)
        assertNull(policy.checkTarget(w, 500f, 2100f, underPanel))
        val typing = underPanel.copy(panelInputFocused = true)
        assertEquals(Refusal.PanelHasInputFocus, policy.checkTarget(w, 500f, 1000f, typing))
    }

    @Test
    fun watcherPixelIsNeverATarget() {
        val g = OverlayGeometry(null, false, watcherBounds = IntRect(0, 0, 1, 1))
        val w = listOf(appWin())
        assertEquals(Refusal.OutOfBounds, policy.checkTarget(w, 0.5f, 0.5f, g))
        assertNull(policy.checkTarget(w, 1f, 1f, g))
    }

    @Test
    fun nothingUnderThePointIsRefused() {
        assertEquals(Refusal.NoWindowAtPoint, policy.checkTarget(listOf(appWin().copy(bounds = IntRect(0, 0, 100, 100))), 500f, 500f, OverlayGeometry.NONE))
    }

    @Test
    fun launchChecks() {
        assertNull(policy.checkLaunch("com.example.chat"))
        assertEquals(Refusal.DeniedPackage("com.android.settings", DenyCategory.SETTINGS), policy.checkLaunch("com.android.settings"))
        assertEquals(Refusal.DeniedPackage(host, DenyCategory.TAPIR_OWN), policy.checkLaunch(host))
    }

    @Test
    fun readableWindowsExcludeTapirChromeAndTheUsersKeyboard() {
        val ime = win(14, WindowKind.INPUT_METHOD, "com.samsung.android.honeyboard", 15, IntRect(0, 1500, 1080, 2250))
        val all = screenWith(ime)
        assertEquals(listOf(1, 14), policy.readableWindows(all, OverlayGeometry.NONE).map { it.id })
        val typing = OverlayGeometry(IntRect(300, 1300, 780, 1500), panelInputFocused = true)
        assertEquals(listOf(1), policy.readableWindows(all, typing).map { it.id })
        assertEquals(listOf(ime.bounds), policy.userKeyboardBounds(all, typing))
        assertEquals(emptyList(), policy.userKeyboardBounds(all, OverlayGeometry.NONE))
    }

    @Test
    fun nodeWindowChecks() {
        assertNull(policy.checkNodeWindow(appWin()))
        assertEquals(Refusal.ElementChanged, policy.checkNodeWindow(null))
        assertEquals(Refusal.ElementChanged, policy.checkNodeWindow(tapirPanel))
        assertTrue(policy.checkNodeWindow(statusBar) is Refusal.TargetDenied)
    }
}
