package app.tapir.agent.hand.server

import android.content.AttributionSource
import android.content.Intent
import android.content.pm.ProviderInfo
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import java.lang.reflect.Method

/**
 * Wrappers around IActivityManager / IContentProvider for the shell process.
 *
 * API shapes used (all hidden; present on every supported release, API 31+):
 *  - ActivityManager.getService(): IActivityManager
 *  - IActivityManager.getContentProviderExternal(String, int, IBinder, String)
 *  - IActivityManager.removeContentProviderExternalAsUser(String, IBinder, int)
 *  - IContentProvider.call(AttributionSource, String auth, String method, String arg, Bundle)
 *  - IActivityManager.startActivityAsUserWithFeature(12 args, as used by `am start`)
 */
internal object ActivityManagerApi {
    private val iActivityManager: Class<*> by lazy { Reflect.clazz("android.app.IActivityManager") }

    private val service: Any by lazy {
        val am = Reflect.clazz("android.app.ActivityManager")
        Reflect.invoke(Reflect.method(am, "getService"), null)
            ?: throw HiddenApiException("ActivityManager.getService", "returned null")
    }

    class ProviderHandle(val authority: String, val userId: Int, val info: ProviderInfo?, val provider: Any, val token: IBinder)

    fun acquireProvider(authority: String, userId: Int): ProviderHandle {
        val get = Reflect.method(
            iActivityManager, "getContentProviderExternal",
            String::class.java, Int::class.javaPrimitiveType!!, IBinder::class.java, String::class.java,
        )
        val token = Binder()
        val holder = Reflect.invoke(get, service, authority, userId, token, "tapir_hand")
            ?: throw IllegalStateException("No content provider with authority $authority for user $userId (is the host app installed?)")
        val provider = Reflect.field(holder, "provider")
            ?: throw IllegalStateException("Provider $authority could not be started")
        val info = Reflect.field(holder, "info") as ProviderInfo?
        return ProviderHandle(authority, userId, info, provider, token)
    }

    fun releaseProvider(handle: ProviderHandle) {
        val m = Reflect.method(
            iActivityManager, "removeContentProviderExternalAsUser",
            String::class.java, IBinder::class.java, Int::class.javaPrimitiveType!!,
        )
        Reflect.invoke(m, service, handle.authority, handle.token, handle.userId)
    }

    fun callProvider(handle: ProviderHandle, method: String, arg: String?, extras: Bundle): Bundle? {
        val icp = Reflect.clazz("android.content.IContentProvider")
        val call = Reflect.method(
            icp, "call", AttributionSource::class.java, String::class.java,
            String::class.java, String::class.java, Bundle::class.java,
        )
        // The receiving side checks that the AttributionSource uid equals the binder calling uid.
        val source = AttributionSource.Builder(Process.myUid()).setPackageName(ShellContext.SHELL_PACKAGE).build()
        return Reflect.invoke(call, handle.provider, source, handle.authority, method, arg, extras) as Bundle?
    }

    private val startActivity: Method by lazy {
        iActivityManager.methods.firstOrNull { it.name == "startActivityAsUserWithFeature" && it.parameterTypes.size == 12 }
            ?: throw HiddenApiException(
                "IActivityManager.startActivityAsUserWithFeature",
                "no 12-argument overload; available: " + iActivityManager.methods
                    .filter { it.name.startsWith("startActivity") }
                    .joinToString { "${it.name}/${it.parameterTypes.size}" },
            )
    }

    /** Starts [intent] as shell, exactly like `am start --user <userId>`. Returns the ActivityManager start result code. */
    fun startActivity(intent: Intent, options: Bundle?, userId: Int): Int {
        // (caller, callingPackage, callingFeatureId, intent, resolvedType, resultTo, resultWho,
        //  requestCode, flags, profilerInfo, options, userId)
        val result = Reflect.invoke(
            startActivity, service,
            null, ShellContext.SHELL_PACKAGE, null, intent, null, null, null, 0, 0, null, options, userId,
        )
        return result as Int
    }
}
