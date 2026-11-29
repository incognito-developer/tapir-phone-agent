package app.tapir.agent.hand.server

import android.os.Build
import android.os.IBinder
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * Thrown when a hidden platform API the hand relies on is missing or has an unexpected shape on
 * this device. The message always names the API and the SDK level so a bug report is actionable.
 */
internal class HiddenApiException(api: String, detail: String, cause: Throwable? = null) :
    IllegalStateException(
        "Hidden API $api unavailable on SDK ${Build.VERSION.SDK_INT} " +
            "(${Build.MANUFACTURER} ${Build.MODEL}, ${Build.DISPLAY}): $detail",
        cause,
    )

/** Small reflection helpers. Only used inside the shell process (no hidden-API enforcement there). */
internal object Reflect {
    fun clazz(name: String): Class<*> = try {
        Class.forName(name)
    } catch (e: ClassNotFoundException) {
        throw HiddenApiException(name, "class not found", e)
    }

    /** Finds a method by exact parameter types, searching declared methods up the hierarchy. */
    fun method(owner: Class<*>, name: String, vararg params: Class<*>): Method {
        var c: Class<*>? = owner
        while (c != null) {
            try {
                return c.getDeclaredMethod(name, *params).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                c = c.superclass
            }
        }
        try {
            return owner.getMethod(name, *params)
        } catch (e: NoSuchMethodException) {
            val candidates = owner.methods.filter { it.name == name }
                .joinToString { it.parameterTypes.joinToString(prefix = "(", postfix = ")") { p -> p.simpleName } }
            throw HiddenApiException(
                "${owner.name}.$name",
                "no overload ${params.joinToString(prefix = "(", postfix = ")") { it.simpleName }}; " +
                    "available: ${candidates.ifEmpty { "none" }}",
                e,
            )
        }
    }

    fun methodOrNull(owner: Class<*>, name: String, vararg params: Class<*>): Method? = try {
        method(owner, name, *params)
    } catch (_: HiddenApiException) {
        null
    }

    fun staticIntOrNull(owner: Class<*>, name: String): Int? = try {
        owner.getDeclaredField(name).apply { isAccessible = true }.getInt(null)
    } catch (_: ReflectiveOperationException) {
        null
    }

    fun field(target: Any, name: String): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            try {
                return c.getDeclaredField(name).apply { isAccessible = true }.get(target)
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            }
        }
        throw HiddenApiException("${target.javaClass.name}.$name", "field not found")
    }

    /** Invokes and unwraps InvocationTargetException so remote exceptions keep their type. */
    fun invoke(method: Method, target: Any?, vararg args: Any?): Any? = try {
        method.invoke(target, *args)
    } catch (e: InvocationTargetException) {
        throw e.targetException ?: e
    }

    /** ServiceManager.getService(name) + IFoo.Stub.asInterface(binder). */
    fun systemService(serviceName: String, aidlInterface: String): Any {
        val sm = clazz("android.os.ServiceManager")
        val binder = invoke(method(sm, "getService", String::class.java), null, serviceName) as IBinder?
            ?: throw HiddenApiException("ServiceManager.getService(\"$serviceName\")", "service not found")
        val stub = clazz("$aidlInterface\$Stub")
        return invoke(method(stub, "asInterface", IBinder::class.java), null, binder)
            ?: throw HiddenApiException("$aidlInterface.Stub.asInterface", "returned null")
    }
}
