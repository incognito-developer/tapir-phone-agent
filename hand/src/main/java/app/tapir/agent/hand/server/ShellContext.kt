package app.tapir.agent.hand.server

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import android.os.Process

/**
 * A Context for code running under app_process as uid shell.
 *
 * There is no application here, so we build ActivityThread's *system* context (a ContextImpl for
 * the "android" package, which works without attaching to system_server) and wrap it so that
 * every package/attribution name the framework sends to system services is "com.android.shell".
 * Services validate that the calling uid owns the package name, and shell owns com.android.shell.
 */
internal class ShellContext private constructor(base: Context) : ContextWrapper(base) {

    override fun getPackageName(): String = SHELL_PACKAGE
    override fun getOpPackageName(): String = SHELL_PACKAGE
    override fun getApplicationContext(): Context = this

    override fun getAttributionSource(): AttributionSource =
        AttributionSource.Builder(Process.myUid()).setPackageName(SHELL_PACKAGE).build()

    companion object {
        const val SHELL_PACKAGE = "com.android.shell"

        /** Must be called on a thread that has a Looper (ActivityThread's constructor creates a Handler). */
        @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
        fun create(): ShellContext {
            check(Looper.myLooper() != null) { "ShellContext.create() needs a Looper on the calling thread" }
            val atClass = Reflect.clazz("android.app.ActivityThread")
            val thread = try {
                atClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            } catch (e: ReflectiveOperationException) {
                throw HiddenApiException("ActivityThread()", "cannot construct", e)
            }
            // Framework code (e.g. ActivityThread.currentActivityThread()) expects this to be set.
            try {
                atClass.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, thread)
            } catch (e: ReflectiveOperationException) {
                throw HiddenApiException("ActivityThread.sCurrentActivityThread", "cannot set", e)
            }
            fillConfigurationController(atClass, thread)
            val system = Reflect.invoke(Reflect.method(atClass, "getSystemContext"), thread) as Context?
                ?: throw HiddenApiException("ActivityThread.getSystemContext", "returned null")
            return ShellContext(system)
        }

        /**
         * ActivityThread.getConfiguration() delegates to mConfigurationController, which is
         * only created in attach(). Samsung One UI (seen on One UI 8 / Android 16) calls it while
         * building the system context (CompatSandbox via DisplayManagerGlobal.getDisplayInfo), so
         * an unattached thread NPEs. Create the controller ourselves.
         */
        private fun fillConfigurationController(atClass: Class<*>, thread: Any) {
            val field = try {
                atClass.getDeclaredField("mConfigurationController").apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
                return
            }
            if (field.get(thread) != null) return
            try {
                val ccClass = Reflect.clazz("android.app.ConfigurationController")
                val internal = Reflect.clazz("android.app.ActivityThreadInternal")
                val controller = ccClass.getDeclaredConstructor(internal).apply { isAccessible = true }.newInstance(thread)
                field.set(thread, controller)
            } catch (e: ReflectiveOperationException) {
                throw HiddenApiException("ActivityThread.mConfigurationController", "cannot create ConfigurationController", e)
            }
        }
    }
}
