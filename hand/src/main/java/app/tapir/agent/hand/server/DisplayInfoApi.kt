package app.tapir.agent.hand.server

import android.view.Display

/**
 * Read-only display state as the display manager reports it (hidden API):
 *
 *  - DisplayManagerGlobal.getInstance().getDisplayInfo(int) -> DisplayInfo
 *  - DisplayInfo.displayGroupId (int), DisplayInfo.flags (int)
 *  - Display.FLAG_ALWAYS_UNLOCKED (hidden constant, read by name)
 *
 * Used to check what the platform actually did with OPTION_ALWAYS_UNLOCKED: the flags we pass
 * are requests, and a display can still land in the main display group.
 */
internal object DisplayInfoApi {
    private val dmgClass by lazy { Reflect.clazz("android.hardware.display.DisplayManagerGlobal") }
    private val global: Any by lazy {
        Reflect.invoke(Reflect.method(dmgClass, "getInstance"), null)
            ?: throw HiddenApiException("DisplayManagerGlobal.getInstance", "returned null")
    }

    private fun info(displayId: Int): Any? =
        Reflect.invoke(Reflect.method(dmgClass, "getDisplayInfo", Int::class.javaPrimitiveType!!), global, displayId)

    /** DisplayInfo.displayGroupId, or -1 if the display does not exist or the field cannot be read. */
    fun groupId(displayId: Int): Int = try {
        info(displayId)?.let { Reflect.field(it, "displayGroupId") as Int } ?: -1
    } catch (e: Exception) {
        -1
    }

    /** True / false from DisplayInfo.flags, or null if the flag or the info cannot be read. */
    fun isAlwaysUnlocked(displayId: Int): Boolean? = try {
        val flag = Reflect.staticIntOrNull(Display::class.java, "FLAG_ALWAYS_UNLOCKED")
        val flags = info(displayId)?.let { Reflect.field(it, "flags") as Int }
        if (flag == null || flags == null) null else flags and flag != 0
    } catch (e: Exception) {
        null
    }

    /** One line for notes/diagnostics, e.g. "displayGroup=3 (main 0, own) alwaysUnlocked=true". */
    fun describe(displayId: Int): String {
        val group = groupId(displayId)
        val main = groupId(Display.DEFAULT_DISPLAY)
        val own = when {
            group < 0 || main < 0 -> "unknown"
            group != main -> "own"
            else -> "SHARED with main display"
        }
        return "displayGroup=$group (main $main, $own) alwaysUnlocked=${isAlwaysUnlocked(displayId) ?: "unknown"}"
    }
}
