package app.tapir.agent.hand.elements

// Which windows on a virtual display the agent may read or act on. The hand enforces only Tapir's
// own packages ([DenyList.standard]): every other app follows the user's level in the app (the
// pilot checks the app in front before every touch, takes no frame in a forbidden app and does not
// open one). [DenyList.SYSTEM_RULES] stays as the catalog of sensitive system packages that the
// app's policy starts as Forbidden. Pure; unit-tested.

/** Mirrors AccessibilityWindowInfo.TYPE_*. */
enum class WindowKind {
    APPLICATION,
    INPUT_METHOD,
    SYSTEM,
    ACCESSIBILITY_OVERLAY,
    SPLIT_SCREEN_DIVIDER,
    MAGNIFICATION_OVERLAY,
    UNKNOWN;

    /** Never targets and never read. */
    val isOverlay: Boolean get() = this == ACCESSIBILITY_OVERLAY || this == MAGNIFICATION_OVERLAY
}

/** A copy of what accessibility reports about one window. [title] is used for test windows only and never logged. */
data class WindowFacts(
    val id: Int,
    val kind: WindowKind,
    /** Z-order; higher is on top. */
    val layer: Int,
    val bounds: Bounds,
    val active: Boolean,
    val focused: Boolean,
    /** Package of the window's root node; null if the root is unavailable. */
    val packageName: String?,
    val title: String? = null,
) {
    override fun toString(): String = "Window(#$id $kind layer=$layer $bounds pkg=$packageName)"
}

/** Why a package is refused. */
enum class DenyCategory {
    PERMISSIONS,
    PACKAGE_INSTALLER,
    APP_STORE,
    SETTINGS,
    ACCESSIBILITY,
    SECURITY,
    DEVICE_ADMIN,
    ACCOUNTS_CREDENTIALS,
    SYSTEM_UI,
    SYSTEM_DIALOG,
    TAPIR_OWN,
    /** Resolved on the device: the handler of a sensitive system intent. */
    SENSITIVE_HANDLER,
}

/** [prefix] rules match the package and its sub-packages on a segment boundary. */
data class DenyRule(val packageName: String, val category: DenyCategory, val prefix: Boolean = false) {
    fun matches(pkg: String): Boolean =
        pkg == packageName || (prefix && pkg.length > packageName.length && pkg.startsWith(packageName) && pkg[packageName.length] == '.')
}

class DenyList(val rules: List<DenyRule>) {
    /** Exact rules win over prefix rules; among prefix rules the longest wins. */
    fun match(pkg: String): DenyRule? =
        rules.firstOrNull { !it.prefix && it.packageName == pkg }
            ?: rules.filter { it.prefix && it.matches(pkg) }.maxByOrNull { it.packageName.length }

    companion object {
        const val TAPIR_PREFIX = "app.tapir.agent"

        /**
         * Sensitive system packages (permissions, installers, app stores, Settings, accessibility,
         * security, device admin, accounts, System UI, system dialogs). Not enforced by the hand:
         * the app's policy starts them as Forbidden and the user may change that.
         */
        val SYSTEM_RULES: List<DenyRule> = buildList {
            fun add(c: DenyCategory, vararg p: String) = p.forEach { add(DenyRule(it, c)) }
            fun addPrefix(c: DenyCategory, vararg p: String) = p.forEach { add(DenyRule(it, c, prefix = true)) }
            add(DenyCategory.PERMISSIONS,
                "com.android.permissioncontroller", "com.google.android.permissioncontroller",
                "com.samsung.android.permissioncontroller")
            add(DenyCategory.PACKAGE_INSTALLER,
                "com.android.packageinstaller", "com.google.android.packageinstaller",
                "com.samsung.android.packageinstaller")
            add(DenyCategory.APP_STORE, "com.android.vending", "com.sec.android.app.samsungapps")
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
            addPrefix(DenyCategory.SECURITY, "com.samsung.android.knox", "com.samsung.knox", "com.sec.enterprise.knox")
            add(DenyCategory.DEVICE_ADMIN,
                "com.android.managedprovisioning", "com.google.android.apps.work.clouddpc",
                "com.android.companiondevicemanager")
            add(DenyCategory.ACCOUNTS_CREDENTIALS,
                "com.google.android.gms", "com.android.credentialmanager",
                "com.samsung.android.samsungpass", "com.samsung.android.samsungpassautofill", "com.osp.app.signin")
            add(DenyCategory.SYSTEM_UI, "com.android.systemui")
            add(DenyCategory.SYSTEM_DIALOG, "android", "com.android.shell")
        }

        /**
         * What the hand refuses by itself: every `app.tapir.agent*` package and the host. An
         * agent operating Tapir's own screens could approve its own confirmations or change its
         * own permissions; system settings, installers and the like are the user's decision
         * (their level in the app), so they are not in here.
         */
        fun standard(hostPackage: String): DenyList = DenyList(
            listOf(
                DenyRule(TAPIR_PREFIX, DenyCategory.TAPIR_OWN, prefix = true),
                DenyRule(hostPackage, DenyCategory.TAPIR_OWN),
            ),
        )
    }
}

/** Why reading or acting was refused. Carries a package name at most, never screen text. */
sealed interface ScreenDenial {
    data class Denied(val packageName: String, val category: DenyCategory) : ScreenDenial
    /** An application window whose package cannot be determined: refused to fail closed. */
    data object UnknownWindow : ScreenDenial

    /** One line for the wire / logs, e.g. `category=SETTINGS package=com.android.settings`. */
    fun describe(): String = when (this) {
        is Denied -> "category=${category.name} package=$packageName"
        UnknownWindow -> "category=UNKNOWN_WINDOW"
    }
}

/**
 * The decisions. [testWindowTitles] exempt the host's own windows with exactly those titles, and
 * only when [hostDebuggable] (the hand checks that on the device): that is how the lab's dummy
 * activity can be read while every other host window, and any Tapir build, stays denied.
 */
class ScreenPolicy(
    val denyList: DenyList,
    private val hostPackage: String,
    private val hostDebuggable: Boolean,
    testWindowTitles: Set<String> = emptySet(),
) {
    private val testTitles = if (hostDebuggable) testWindowTitles.toSet() else emptySet()

    private fun isTestWindow(w: WindowFacts) =
        testTitles.isNotEmpty() && w.packageName == hostPackage && w.title != null && w.title in testTitles

    private fun ruleFor(w: WindowFacts): DenyRule? {
        val pkg = w.packageName ?: return null
        val rule = denyList.match(pkg) ?: return null
        if (rule.category == DenyCategory.TAPIR_OWN && isTestWindow(w)) return null
        return rule
    }

    /**
     * Refused if any window on the display belongs to a denied package (System UI only when it is
     * active or focused), or an application window's package is unknown. Overlays are ignored.
     */
    fun checkWindows(windows: List<WindowFacts>): ScreenDenial? {
        for (w in windows.sortedByDescending { it.layer }) {
            if (w.kind.isOverlay || w.kind == WindowKind.SPLIT_SCREEN_DIVIDER) continue
            val pkg = w.packageName
            if (pkg == null) {
                if (w.kind == WindowKind.APPLICATION || w.kind == WindowKind.UNKNOWN) return ScreenDenial.UnknownWindow
                continue
            }
            val rule = ruleFor(w) ?: continue
            if (rule.category == DenyCategory.SYSTEM_UI && !w.active && !w.focused) continue
            return ScreenDenial.Denied(pkg, rule.category)
        }
        return null
    }

    /**
     * The same check on the packages of the display's visible tasks (from the activity manager,
     * no accessibility needed). Task names carry no window title, so in test mode the host's own
     * package is let through here and the window check decides.
     */
    fun checkTaskPackages(packages: Collection<String>): ScreenDenial? {
        for (pkg in packages) {
            val rule = denyList.match(pkg) ?: continue
            if (rule.category == DenyCategory.TAPIR_OWN && pkg == hostPackage && testTitles.isNotEmpty()) continue
            return ScreenDenial.Denied(pkg, rule.category)
        }
        return null
    }

    /** Windows whose content goes into the element list (call after [checkWindows] passed). */
    fun readableWindows(windows: List<WindowFacts>): List<WindowFacts> = windows.filter { w ->
        !w.kind.isOverlay && w.kind != WindowKind.SPLIT_SCREEN_DIVIDER && w.packageName != null && ruleFor(w) == null
    }
}
