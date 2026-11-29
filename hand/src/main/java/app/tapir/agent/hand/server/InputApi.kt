package app.tapir.agent.hand.server

import android.view.InputEvent
import java.lang.reflect.Method

/**
 * Input injection for the shell process (shell holds INJECT_EVENTS).
 *
 *  - IInputManager.injectInputEvent(InputEvent, int mode)   (the service is used directly because
 *    InputManager.getInstance() moved to InputManagerGlobal in API 34)
 *  - InputEvent.setDisplayId(int)
 */
internal object InputApi {
    /** InputEventInjectionSync.NONE / InputManager.INJECT_INPUT_EVENT_MODE_ASYNC. */
    const val MODE_ASYNC = 0

    private val service: Any by lazy { Reflect.systemService("input", "android.hardware.input.IInputManager") }

    private val inject: Method by lazy {
        Reflect.method(Reflect.clazz("android.hardware.input.IInputManager"), "injectInputEvent",
            InputEvent::class.java, Int::class.javaPrimitiveType!!)
    }

    private val setDisplayId: Method by lazy {
        Reflect.method(InputEvent::class.java, "setDisplayId", Int::class.javaPrimitiveType!!)
    }

    fun inject(event: InputEvent, displayId: Int, mode: Int = MODE_ASYNC): Boolean {
        Reflect.invoke(setDisplayId, event, displayId)
        return Reflect.invoke(inject, service, event, mode) as Boolean
    }
}

/**
 * Window manager calls (shell holds INTERNAL_SYSTEM_WINDOW, which these need).
 *
 *  - IWindowManager.setDisplayImePolicy(int displayId, int policy)
 *  - IWindowManager.setRemoveContentMode / getRemoveContentMode(int displayId)
 */
internal object WindowManagerApi {
    // android.view.WindowManager.DISPLAY_IME_POLICY_* (hidden, values stable since 31).
    private const val POLICY_LOCAL_FALLBACK = 0
    private const val POLICY_HIDE_FALLBACK = 2

    private val iWindowManager by lazy { Reflect.clazz("android.view.IWindowManager") }
    private val service: Any by lazy { Reflect.systemService("window", "android.view.IWindowManager") }

    // android.view.WindowManager.REMOVE_CONTENT_MODE_DESTROY (hidden, value 2).
    private const val REMOVE_CONTENT_DESTROY_FALLBACK = 2

    /**
     * Tells the window manager to destroy (never move to the default display) whatever is on
     * [displayId] when the display goes away, then reads the setting back.
     *
         *  - IWindowManager.setRemoveContentMode(int displayId, int mode)
     *  - IWindowManager.getRemoveContentMode(int displayId)
     *
     * This complements VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL (DisplayManager side):
     * depending on the release, WM consults its own per-display setting, whose default for a
     * *public* display is "move to primary". Throws if the mode cannot be set and confirmed.
     */
    fun requireDestroyContentOnRemoval(displayId: Int) {
        val wm = Reflect.clazz("android.view.WindowManager")
        val destroy = Reflect.staticIntOrNull(wm, "REMOVE_CONTENT_MODE_DESTROY") ?: REMOVE_CONTENT_DESTROY_FALLBACK
        val set = Reflect.method(iWindowManager, "setRemoveContentMode",
            Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
        Reflect.invoke(set, service, displayId, destroy)
        val get = Reflect.method(iWindowManager, "getRemoveContentMode", Int::class.javaPrimitiveType!!)
        val now = Reflect.invoke(get, service, displayId) as Int
        check(now == destroy) { "remove-content mode of display $displayId is $now after setting $destroy" }
    }

    /** Returns a description of what was applied. Throws HiddenApiException / SecurityException on failure. */
    fun setImeOnDisplay(displayId: Int, show: Boolean): String {
        val set = Reflect.method(iWindowManager, "setDisplayImePolicy",
            Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
        val wm = Reflect.clazz("android.view.WindowManager")
        val policy = if (show) {
            Reflect.staticIntOrNull(wm, "DISPLAY_IME_POLICY_LOCAL") ?: POLICY_LOCAL_FALLBACK
        } else {
            Reflect.staticIntOrNull(wm, "DISPLAY_IME_POLICY_HIDE") ?: POLICY_HIDE_FALLBACK
        }
        Reflect.invoke(set, service, displayId, policy)
        return if (show) "ime=LOCAL" else "ime=HIDE"
    }
}
