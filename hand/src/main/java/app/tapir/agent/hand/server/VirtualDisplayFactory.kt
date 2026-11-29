package app.tapir.agent.hand.server

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Handler
import android.os.Process
import android.view.Surface
import app.tapir.agent.hand.IHandService

/**
 * Creates virtual displays as uid shell.
 *
 * The public DisplayManager.createVirtualDisplay(...) is used, but on a DisplayManager whose
 * Context reports package "com.android.shell" (DisplayManagerService checks that the package
 * belongs to the calling uid). Hidden VIRTUAL_DISPLAY_FLAG_* values are read by name from
 * DisplayManager, so a flag that does not exist on this release is simply not requested; flags
 * that need a permission are only requested if shell holds it here.
 *
 * Flags by release (AOSP; minSdk is 31):
 *  PUBLIC, OWN_CONTENT_ONLY                     public
 *  SUPPORTS_TOUCH, DESTROY_CONTENT_ON_REMOVAL   hidden              (always; required)
 *  ROTATES_WITH_CONTENT                         hidden              turns with an app that asks for landscape
 *  TRUSTED                                      hidden              needs ADD_TRUSTED_DISPLAY
 *  OWN_DISPLAY_GROUP                            hidden              needs ADD_TRUSTED_DISPLAY   (OPTION_ALWAYS_UNLOCKED)
 *  ALWAYS_UNLOCKED                              hidden, 33+         needs ADD_ALWAYS_UNLOCKED_DISPLAY (OPTION_ALWAYS_UNLOCKED)
 *  TOUCH_FEEDBACK_DISABLED                      hidden, 33+         no haptics/sounds for agent taps
 *  OWN_FOCUS                                    hidden, 34+         needs TRUSTED: display keeps its own focus
 *  STEAL_TOP_FOCUS_DISABLED                     hidden, 35+         needs OWN_FOCUS: never becomes top focused display
 *
 * Never requested: SECURE (would let FLAG_SECURE windows render), AUTO_MIRROR, PRESENTATION,
 * SHOULD_SHOW_SYSTEM_DECORATIONS (would put a launcher / system bars on it).
 *
 * The flags are requests: whether the display really got its own group / always-unlocked state
 * is read back afterwards (DisplayInfoApi) and reported, never assumed.
 *
 * ROTATES_WITH_CONTENT: without it the display never turns (the window manager fixes it to its
 * user rotation) and a landscape app is letterboxed in a small band of the portrait display.
 * With it, the window manager turns the display as the app asks (no sensor: the phone's own tilt
 * never reaches a virtual display); its logical size turns, its frames keep the natural size
 * with the picture turned in them. See screen.DisplayTurn. [rotates] = false leaves it out.
 */
internal class VirtualDisplayFactory(private val context: Context) {

    class Created(val display: VirtualDisplay, val flags: Int, val notes: List<String>, val rotates: Boolean)

    private val displayManager: DisplayManager by lazy {
        try {
            DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
                .apply { isAccessible = true }
                .newInstance(context)
        } catch (e: ReflectiveOperationException) {
            throw HiddenApiException("DisplayManager(Context)", "cannot construct", e)
        }
    }

    private fun hiddenFlag(name: String): Int? =
        Reflect.staticIntOrNull(DisplayManager::class.java, "VIRTUAL_DISPLAY_FLAG_$name")

    private fun hasPermission(permission: String): Boolean =
        context.checkPermission(permission, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED

    fun create(name: String, width: Int, height: Int, dpi: Int, surface: Surface, options: Int, handler: Handler, rotates: Boolean = true): Created {
        val notes = mutableListOf<String>()
        var flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY

        flags = flags or (hiddenFlag("SUPPORTS_TOUCH") ?: throw HiddenApiException("VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH", "missing"))
        // Without this, tasks on the display would be moved onto the user's main display on release.
        flags = flags or (hiddenFlag("DESTROY_CONTENT_ON_REMOVAL")
            ?: throw HiddenApiException("VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL", "missing"))

        hiddenFlag("TOUCH_FEEDBACK_DISABLED")?.let { flags = flags or it; notes += "touchFeedbackDisabled" }

        val turning = if (rotates) hiddenFlag("ROTATES_WITH_CONTENT") else null
        if (turning != null) {
            flags = flags or turning
            notes += "rotatesWithContent"
        } else {
            notes += if (rotates) "WARNING: no ROTATES_WITH_CONTENT; landscape apps are letterboxed" else "rotatesWithContent off"
        }

        val trusted = hiddenFlag("TRUSTED")
        val canTrust = trusted != null && hasPermission("android.permission.ADD_TRUSTED_DISPLAY")
        if (canTrust) {
            flags = flags or trusted
            notes += "trusted"
            val ownFocus = hiddenFlag("OWN_FOCUS")
            if (ownFocus != null) {
                flags = flags or ownFocus
                notes += "ownFocus"
                hiddenFlag("STEAL_TOP_FOCUS_DISABLED")?.let { flags = flags or it; notes += "stealTopFocusDisabled" }
            } else {
                notes += "WARNING: no OWN_FOCUS on SDK ${Build.VERSION.SDK_INT}; launching/tapping may move focus off the main display"
            }
        } else {
            notes += "WARNING: untrusted display (ADD_TRUSTED_DISPLAY ${if (trusted == null) "flag missing" else "not granted to shell"}); " +
                "IME and focus isolation unavailable"
        }

        if (options and IHandService.OPTION_ALWAYS_UNLOCKED != 0) {
            val group = hiddenFlag("OWN_DISPLAY_GROUP")
            val unlocked = hiddenFlag("ALWAYS_UNLOCKED")
            if (canTrust && group != null && unlocked != null && hasPermission("android.permission.ADD_ALWAYS_UNLOCKED_DISPLAY")) {
                flags = flags or group or unlocked
                notes += "ownDisplayGroup"
                notes += "alwaysUnlocked"
            } else {
                notes += "WARNING: OPTION_ALWAYS_UNLOCKED unavailable on this device"
            }
        }

        val display = displayManager.createVirtualDisplay(name, width, height, dpi, surface, flags, null, handler)
            ?: throw IllegalStateException("DisplayManager refused to create virtual display (flags=0x${flags.toString(16)})")
        return Created(display, flags, notes, rotates = turning != null)
    }
}
