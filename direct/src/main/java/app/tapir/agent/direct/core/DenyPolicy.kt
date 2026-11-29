package app.tapir.agent.direct.core

import app.tapir.agent.direct.model.IntRect
import app.tapir.agent.direct.model.ScreenSize

/**
 * A package rule. [prefix] rules match the package itself and its sub-packages on a segment
 * boundary ("com.android.settings" matches "com.android.settings.intelligence", not
 * "com.android.settingsx").
 */
data class DenyRule(val packageName: String, val category: DenyCategory, val prefix: Boolean = false) {
    fun matches(pkg: String): Boolean =
        pkg == packageName || (prefix && pkg.length > packageName.length && pkg.startsWith(packageName) && pkg[packageName.length] == '.')
}

/**
 * Packages the agent must never act on or read: everything that can grant permissions, install
 * software, change accessibility / security / device-admin / developer settings, manage accounts
 * and credentials, and Tapir itself. Deliberately broad: whole apps are denied because a page
 * inside an app (e.g. Accessibility inside Settings) cannot be identified reliably without reading
 * its content.
 */
class DenyList(
    val rules: List<DenyRule>,
    /**
     * The host's own decision for every package [rules] do not cover (see [hostDecides]); null:
     * [rules] alone decide. Called on whatever thread checks a screen; must be thread-safe.
     */
    private val deniedByHost: ((String) -> Boolean)? = null,
) {
    /**
     * Exact rules win over prefix rules; among prefix rules the longest wins. Then the host: a
     * package it denies keeps its [SYSTEM_RULES] category when it has one (so System UI chrome is
     * still told apart from System UI in use), else [DenyCategory.HOST_EXTRA].
     */
    fun match(pkg: String): DenyRule? {
        ruleIn(rules, pkg)?.let { return it }
        val host = deniedByHost ?: return null
        if (!host(pkg)) return null
        return ruleIn(SYSTEM_RULES, pkg) ?: DenyRule(pkg, DenyCategory.HOST_EXTRA)
    }

    fun isDenied(pkg: String): Boolean = match(pkg) != null

    operator fun plus(more: List<DenyRule>) = DenyList(rules + more, deniedByHost)

    companion object {
        /** Package prefix of every Tapir build (app, labs). */
        const val TAPIR_PREFIX = "app.tapir.agent"

        private fun ruleIn(rules: List<DenyRule>, pkg: String): DenyRule? =
            rules.firstOrNull { !it.prefix && it.packageName == pkg }
                ?: rules.filter { it.prefix && it.matches(pkg) }.maxByOrNull { it.packageName.length }

        val SYSTEM_RULES: List<DenyRule> = buildList {
            fun add(category: DenyCategory, vararg packages: String) = packages.forEach { add(DenyRule(it, category)) }
            fun addPrefix(category: DenyCategory, vararg packages: String) = packages.forEach { add(DenyRule(it, category, prefix = true)) }

            add(DenyCategory.PERMISSIONS,
                "com.android.permissioncontroller", "com.google.android.permissioncontroller",
                "com.samsung.android.permissioncontroller")
            add(DenyCategory.PACKAGE_INSTALLER,
                "com.android.packageinstaller", "com.google.android.packageinstaller",
                "com.samsung.android.packageinstaller")
            add(DenyCategory.APP_STORE,
                "com.android.vending", "com.sec.android.app.samsungapps")
            // The whole Settings app: accessibility, device admin, developer options, Wireless
            // debugging, security, special app access, default apps all live in it.
            addPrefix(DenyCategory.SETTINGS,
                "com.android.settings", "com.samsung.android.settings", "com.google.android.settings")
            add(DenyCategory.ACCESSIBILITY,
                "com.samsung.accessibility", "com.samsung.android.accessibility.talkback",
                "com.google.android.marvin.talkback", "com.samsung.android.app.talkback",
                "com.google.android.accessibility.switchaccess", "com.google.android.apps.accessibility.voiceaccess")
            add(DenyCategory.SECURITY,
                "com.samsung.android.lool", "com.samsung.android.sm", "com.samsung.android.sm_cn",
                "com.samsung.android.sm.devicesecurity", "com.samsung.android.kgclient",
                "com.samsung.klmsagent", "com.samsung.android.biometrics.app.setting",
                "com.samsung.android.fmm", "com.android.keychain", "com.android.certinstaller",
                "com.android.vpndialogs", "com.android.devicelockcontroller")
            addPrefix(DenyCategory.SECURITY,
                "com.samsung.android.knox", "com.samsung.knox", "com.sec.enterprise.knox")
            add(DenyCategory.DEVICE_ADMIN,
                "com.android.managedprovisioning", "com.google.android.apps.work.clouddpc",
                "com.android.companiondevicemanager")
            add(DenyCategory.ACCOUNTS_CREDENTIALS,
                "com.google.android.gms", "com.android.credentialmanager",
                "com.samsung.android.samsungpass", "com.samsung.android.samsungpassautofill",
                "com.osp.app.signin")
            // System UI hosts the status bar and navigation bar (always present, inert unless
            // active), and when active: notification shade, quick settings, USB-debugging and
            // screen-capture consent dialogs.
            add(DenyCategory.SYSTEM_UI, "com.android.systemui")
            // "android" hosts system dialogs, e.g. the accessibility shortcut chooser; com.android.shell
            // is bug reports.
            add(DenyCategory.SYSTEM_DIALOG, "android", "com.android.shell")
        }

        /**
         * The standard list: [SYSTEM_RULES], every `app.tapir.agent*` package, the host's own
         * [ownPackages], device-resolved [sensitiveHandlers] and the host's [extra] packages.
         * Only ever extended; nothing can be removed from it.
         */
        fun standard(
            ownPackages: Set<String> = emptySet(),
            sensitiveHandlers: Set<String> = emptySet(),
            extra: Set<String> = emptySet(),
        ): DenyList = DenyList(
            SYSTEM_RULES +
                DenyRule(TAPIR_PREFIX, DenyCategory.TAPIR_OWN, prefix = true) +
                ownPackages.map { DenyRule(it, DenyCategory.TAPIR_OWN) } +
                sensitiveHandlers.map { DenyRule(it, DenyCategory.SENSITIVE_HANDLER) } +
                extra.map { DenyRule(it, DenyCategory.HOST_EXTRA) },
        )

        /**
         * The host decides: only every `app.tapir.agent*` package and the host's [ownPackages]
         * are refused by direct control itself (an agent operating Tapir's own screens could
         * approve its own confirmations or change its own permissions). Every other package,
         * system settings and installers included, is refused exactly when [deniedByHost] says so
         * (e.g. the user's Forbidden level), plus the fixed [extra] packages.
         */
        fun hostDecides(
            ownPackages: Set<String>,
            deniedByHost: (String) -> Boolean,
            extra: Set<String> = emptySet(),
        ): DenyList = DenyList(
            listOf(DenyRule(TAPIR_PREFIX, DenyCategory.TAPIR_OWN, prefix = true)) +
                ownPackages.map { DenyRule(it, DenyCategory.TAPIR_OWN) } +
                extra.map { DenyRule(it, DenyCategory.HOST_EXTRA) },
            deniedByHost,
        )
    }
}

/**
 * A window of the host's own package that the agent may use anyway: only for debuggable lab
 * builds (the Android side enforces that) and only a window with exactly this title.
 */
data class TestTarget(val packageName: String, val windowTitle: String)

/** What the caller is about to do; see [ForegroundPolicy.checkScreen]. */
enum class GatePurpose {
    /** Reading elements or a frame. */
    READ,
    /** Touching, typing, back. */
    ACT,
    /** Home, recents, launching an app: leaves the current app without touching its content. */
    NAVIGATE_AWAY,
}

/** The deny-list decisions. Pure; null means allowed. */
class ForegroundPolicy(
    val denyList: DenyList,
    testTargets: Set<TestTarget> = emptySet(),
    /**
     * The host's option for small passive windows of denied packages ([SmallWindows]); read once
     * per screen check, on whatever thread checks. Default off: every denied window refuses.
     */
    private val coverSmallWindows: () -> Boolean = { false },
) {
    private val testTargets = testTargets.toSet()

    private fun isTestTarget(w: WindowFacts) =
        w.packageName != null && w.title != null && testTargets.any { it.packageName == w.packageName && it.windowTitle == w.title }

    /** Rule that applies to this window, honouring the test-target exception (own windows only). */
    private fun ruleFor(w: WindowFacts): DenyRule? {
        val pkg = w.packageName ?: return null
        val rule = denyList.match(pkg) ?: return null
        if (rule.category == DenyCategory.TAPIR_OWN && isTestTarget(w)) return null
        return rule
    }

    /**
     * May anything be done or read on this screen? Refused if any visible window belongs to a
     * denied package, except System UI chrome (status / navigation bar) that is neither active nor
     * focused, Tapir's own windows for [GatePurpose.NAVIGATE_AWAY], and (with the host's option)
     * small passive windows, which are covered instead ([screenCheck]). An application window whose
     * package is unknown refuses everything (fail closed; the engine asks again for a short while
     * first, see [UnknownWindowWait]). Overlay windows are ignored.
     */
    fun checkScreen(windows: List<WindowFacts>, purpose: GatePurpose, screen: ScreenSize? = null): Refusal? =
        screenCheck(windows, purpose, screen).refusal

    /**
     * [checkScreen] with the windows it covers: with the host's option on, a denied window that
     * qualifies as a small passive window on [screen] ([SmallWindows]) does not refuse the screen
     * but is returned in [ScreenCheck.covered] (to be painted over; it is never readable and
     * never a touch target). With the option off such a window refuses as
     * [Refusal.DeniedWindow] with `coverable = true`. Without [screen] nothing qualifies.
     */
    fun screenCheck(windows: List<WindowFacts>, purpose: GatePurpose, screen: ScreenSize? = null): ScreenCheck {
        val cover = coverSmallWindows()
        val covered = mutableListOf<WindowFacts>()
        for (w in windows.sortedByDescending { it.layer }) {
            if (w.kind.isOverlay || w.kind == WindowKind.SPLIT_SCREEN_DIVIDER) continue
            val pkg = w.packageName
            if (pkg == null) {
                if (w.kind == WindowKind.APPLICATION || w.kind == WindowKind.UNKNOWN) return ScreenCheck(Refusal.UnknownWindow)
                continue
            }
            val rule = ruleFor(w) ?: continue
            if (rule.category == DenyCategory.SYSTEM_UI && !w.active && !w.focused) continue
            if (rule.category == DenyCategory.TAPIR_OWN && purpose == GatePurpose.NAVIGATE_AWAY) continue
            val small = SmallWindows.qualifies(w, rule.category, screen)
            if (small && cover) {
                covered += w
                continue
            }
            return ScreenCheck(Refusal.DeniedWindow(pkg, rule.category, coverable = small))
        }
        return ScreenCheck(null, covered)
    }

    /**
     * Where would a finger going down at (x, y) land? Tapir's panel is ignored here because the
     * engine makes it non-touchable for the duration of the gesture; while the user is typing in
     * it, coordinate gestures are refused altogether. Everything else: the top-most non-overlay
     * window containing the point must be allowed (System UI chrome is never a valid target).
     */
    fun checkTarget(windows: List<WindowFacts>, x: Float, y: Float, overlay: OverlayGeometry): Refusal? {
        if (overlay.panelInputFocused) return Refusal.PanelHasInputFocus
        if (overlay.watcherBounds?.contains(x, y) == true) return Refusal.OutOfBounds
        val top = windows
            .filter { !it.kind.isOverlay && it.bounds.contains(x, y) }
            .maxByOrNull { it.layer }
            ?: return Refusal.NoWindowAtPoint
        val pkg = top.packageName ?: return Refusal.UnknownWindow
        val rule = ruleFor(top) ?: return null
        return Refusal.TargetDenied(pkg, rule.category)
    }

    /** May the agent launch this package? No exception for test targets. */
    fun checkLaunch(pkg: String): Refusal? = denyList.match(pkg)?.let { Refusal.DeniedPackage(pkg, it.category) }

    /** May a node action be performed on a node in this window? */
    fun checkNodeWindow(w: WindowFacts?): Refusal? {
        if (w == null || w.kind.isOverlay) return Refusal.ElementChanged
        val pkg = w.packageName ?: return Refusal.UnknownWindow
        val rule = ruleFor(w) ?: return null
        return Refusal.TargetDenied(pkg, rule.category)
    }

    /**
     * Windows whose content goes into the element list: not overlays (so never Tapir's panel or
     * border), not denied (so never System UI chrome or Tapir's own app), and not the keyboard
     * while the user is typing in Tapir's panel.
     */
    fun readableWindows(windows: List<WindowFacts>, overlay: OverlayGeometry): List<WindowFacts> =
        windows.filter { w ->
            when {
                w.kind.isOverlay || w.kind == WindowKind.SPLIT_SCREEN_DIVIDER -> false
                w.packageName == null -> false
                w.kind == WindowKind.INPUT_METHOD && overlay.panelInputFocused -> false
                else -> ruleFor(w) == null
            }
        }

    /** Rectangles the frame must not show and taps must not rely on: the user's keyboard while typing in the panel. */
    fun userKeyboardBounds(windows: List<WindowFacts>, overlay: OverlayGeometry): List<IntRect> =
        if (!overlay.panelInputFocused) emptyList()
        else windows.filter { it.kind == WindowKind.INPUT_METHOD }.map { it.bounds }
}
