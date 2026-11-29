package app.tapir.agent.ui.setup

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.TapirCore
import app.tapir.agent.direct.DirectControl
import app.tapir.agent.settings.AccessibilityConsent

/**
 * The setup card's actions. Create it in the activity's onCreate (it registers a permission
 * launcher). Tapir never changes system settings itself: it only opens the Settings screens
 * where the user does it.
 */
internal class SetupController(
    private val activity: ComponentActivity,
    private val core: TapirCore,
    /** Chooses a way of working; direct control asks for its accessibility disclosure first. */
    private val selectMode: (AgentMode) -> Unit,
    private val consent: AccessibilityConsent,
) : SetupActions {
    private val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val permission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        core.refresh()
    }

    override fun allowNotifications() {
        if (Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            val askedBefore = prefs.getBoolean(KEY_ASKED_NOTIFICATIONS, false)
            // After a second denial the system stops showing the dialog; then only Settings helps.
            if (!askedBefore || activity.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                prefs.edit().putBoolean(KEY_ASKED_NOTIFICATIONS, true).apply()
                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName))
    }

    override fun openDeveloperOptions() {
        // The fragment-args key asks AOSP-based Settings to highlight Wireless debugging; Settings
        // apps that do not know it just open Developer options.
        val dev = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .putExtra(EXTRA_FRAGMENT_ARG_KEY, WIRELESS_DEBUGGING_KEY)
        if (!open(dev)) open(Intent(Settings.ACTION_SETTINGS))
    }

    override fun openAboutPhone() {
        if (!open(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))) open(Intent(Settings.ACTION_SETTINGS))
    }

    override fun startPairing() {
        core.startPairing()
        openDeveloperOptions()
    }

    override fun cancelPairing() = core.stopPairing()

    override fun connect() {
        core.refresh()
        core.connect()
    }

    override fun openAccessibilitySettings() {
        // To turn the service on: never before the accessibility disclosure is agreed to (it is
        // shown instead, and opens the screen afterwards). Turning it off needs no agreement.
        // Only opens the screen; the user turns the service on or off there.
        if (!DirectControl.isEnabledInSettings(activity) && !consent.request(AccessibilityConsent.Then.OPEN_ACCESSIBILITY_SETTINGS)) return
        if (!DirectControl.openAccessibilitySettings(activity)) open(Intent(Settings.ACTION_SETTINGS))
    }

    override fun reviewAccessibilityDisclosure() {
        consent.request(AccessibilityConsent.Then.NOTHING)
    }

    override fun useMode(mode: AgentMode) = selectMode(mode)

    /** Settings tab: stops the virtual screen and the hand and deletes Tapir's ADB key. */
    fun forgetPairing() = core.forgetPairing()

    private fun open(intent: Intent): Boolean = try {
        activity.startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        Log.w("TapirSetup", "no activity for ${intent.action}")
        false
    }

    private companion object {
        const val PREFS = "tapir_setup"
        const val KEY_ASKED_NOTIFICATIONS = "asked_notifications"
        const val EXTRA_FRAGMENT_ARG_KEY = ":settings:fragment_args_key"
        const val WIRELESS_DEBUGGING_KEY = "toggle_adb_wireless"
    }
}
