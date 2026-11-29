package app.tapir.agent.hand.server

import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.util.Log
import app.tapir.agent.hand.HandProtocol
import kotlin.system.exitProcess

/**
 * Entry point of the hand process, started by `app_process` as uid shell (see HandLauncher).
 *
 * Arguments: --package <host package> --user <host user id> --token <one-time token>
 *            [--idle-timeout <ms>]   (default 10 minutes; 0 = never exit for being idle)
 *
 * Lifecycle: build a shell Context, resolve the host uid from the package name, hand our binder
 * to the host's HandProvider (which checks our uid and the token), then serve binder calls until
 * the host process dies, calls shutdown(), or the hand has had no display and no call for the
 * idle timeout (it then tells the host first, see HandProtocol.NOTICE_IDLE_EXIT). Virtual
 * displays never outlive this process:
 * DisplayManagerService releases them when our process (their callback binder) dies, and they
 * are created with DESTROY_CONTENT_ON_REMOVAL so their activities are destroyed, not moved.
 */
object HandMain {
    internal const val TAG = "TapirHand"

    private var service: HandService? = null

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            run(parseArgs(args))
        } catch (t: Throwable) {
            Log.e(TAG, "hand failed", t)
            System.err.println("tapir hand failed: $t")
            service?.releaseAll()
            exitProcess(1)
        }
    }

    private class Args(val packageName: String, val userId: Int, val token: String, val idleTimeoutMillis: Long)

    private fun parseArgs(args: Array<String>): Args {
        var pkg: String? = null
        var user = 0
        var token: String? = null
        var idle = HandProtocol.DEFAULT_IDLE_TIMEOUT_MILLIS
        var i = 0
        while (i < args.size) {
            val value = args.getOrNull(i + 1) ?: throw IllegalArgumentException("missing value for ${args[i]}")
            when (args[i]) {
                "--package" -> pkg = value
                "--user" -> user = value.toInt()
                "--token" -> token = value
                HandProtocol.ARG_IDLE_TIMEOUT -> idle = value.toLong()
                else -> throw IllegalArgumentException("unknown argument ${args[i]}")
            }
            i += 2
        }
        require(!pkg.isNullOrBlank() && pkg.matches(Regex("[A-Za-z0-9_.]+"))) { "--package missing or invalid" }
        require(!token.isNullOrBlank()) { "--token missing" }
        require(user >= 0) { "--user invalid" }
        require(HandProtocol.isValidIdleTimeout(idle)) { "${HandProtocol.ARG_IDLE_TIMEOUT} invalid: $idle" }
        return Args(pkg, user, token, idle)
    }

    private fun run(args: Args) {
        val uid = Process.myUid()
        check(uid == Process.SHELL_UID || uid == Process.ROOT_UID) {
            "the hand must run as shell (2000) or root (0), not uid $uid"
        }
        @Suppress("DEPRECATION")
        Looper.prepareMainLooper()
        val mainHandler = Handler(Looper.getMainLooper())
        val context = ShellContext.create()

        // Resolve the host uid ourselves; nothing on the command line is trusted for this.
        val hostUid = try {
            packageManagerForUser(context, args.userId).getPackageUid(args.packageName, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            throw IllegalArgumentException("package ${args.packageName} is not installed for user ${args.userId}")
        }
        Log.i(TAG, "starting for ${args.packageName} uid=$hostUid user=${args.userId} pid=${Process.myPid()} sdk=${android.os.Build.VERSION.SDK_INT}")

        var clientToken: IBinder? = null
        val svc = HandService(
            context, args.packageName, hostUid, args.userId, mainHandler,
            initialIdleTimeoutMillis = args.idleTimeoutMillis,
            onIdle = { timeout ->
                clientToken?.let { notifyIdleExit(it, timeout) }
                // Give the one-way notice a head start over the death notification.
                mainHandler.postDelayed({ shutdown(0) }, 100)
            },
            onShutdown = { shutdown(0) },
        )
        service = svc

        val token = deliverBinder(args, hostUid, svc)
        clientToken = token
        token.linkToDeath({
            Log.i(TAG, "host process died; exiting")
            mainHandler.post { shutdown(0) }
        }, 0)
        if (!token.isBinderAlive) shutdown(0)

        svc.startIdleWatch()
        Log.i(TAG, "attached to ${args.packageName}; serving (idle timeout ${args.idleTimeoutMillis} ms)")
        Looper.loop()
    }

    private fun deliverBinder(args: Args, hostUid: Int, svc: HandService): IBinder {
        val authority = HandProtocol.authorityFor(args.packageName)
        val handle = ActivityManagerApi.acquireProvider(authority, args.userId)
        try {
            val info = handle.info
            if (info != null && (info.packageName != args.packageName || info.applicationInfo?.uid != hostUid)) {
                throw SecurityException("authority $authority belongs to ${info.packageName} (uid ${info.applicationInfo?.uid}), " +
                    "expected ${args.packageName} (uid $hostUid)")
            }
            val extras = Bundle().apply {
                putString(HandProtocol.EXTRA_TOKEN, args.token)
                putBinder(HandProtocol.EXTRA_BINDER, svc.asBinder())
                putInt(HandProtocol.EXTRA_PID, Process.myPid())
                putInt(HandProtocol.EXTRA_PROTOCOL, app.tapir.agent.hand.IHandService.PROTOCOL_VERSION)
                putInt(HandProtocol.EXTRA_SDK, android.os.Build.VERSION.SDK_INT)
            }
            val token = Binder.clearCallingIdentity()
            val reply = try {
                ActivityManagerApi.callProvider(handle, HandProtocol.METHOD_ATTACH, null, extras)
            } finally {
                Binder.restoreCallingIdentity(token)
            }
            if (reply == null || !reply.getBoolean(HandProtocol.EXTRA_OK, false)) {
                throw SecurityException("host ${args.packageName} rejected the hand: ${reply?.getString(HandProtocol.EXTRA_ERROR) ?: "no reply"}")
            }
            return reply.getBinder(HandProtocol.EXTRA_CLIENT)
                ?: throw IllegalStateException("host reply has no client token")
        } finally {
            try {
                ActivityManagerApi.releaseProvider(handle)
            } catch (e: Exception) {
                Log.w(TAG, "releasing provider reference failed", e)
            }
        }
    }

    /** One-way, best effort: tells the host this exit is an idle exit, not a crash. */
    private fun notifyIdleExit(clientToken: IBinder, timeoutMillis: Long) {
        val data = android.os.Parcel.obtain()
        try {
            data.writeLong(timeoutMillis)
            clientToken.transact(HandProtocol.NOTICE_IDLE_EXIT, data, null, IBinder.FLAG_ONEWAY)
        } catch (e: Exception) {
            Log.w(TAG, "idle-exit notice failed: $e")
        } finally {
            data.recycle()
        }
    }

    /** PackageManager acting for [userId]; Context.createContextAsUser and UserHandle.of are @SystemApi. */
    internal fun packageManagerForUser(context: Context, userId: Int): PackageManager {
        if (userId == 0) return context.packageManager
        val handle = Reflect.invoke(Reflect.method(UserHandle::class.java, "of", Int::class.javaPrimitiveType!!), null, userId)
        val userContext = Reflect.invoke(
            Reflect.method(Context::class.java, "createContextAsUser", UserHandle::class.java, Int::class.javaPrimitiveType!!),
            context, handle, 0,
        ) as Context
        return userContext.packageManager
    }

    private fun shutdown(code: Int) {
        Log.i(TAG, "shutting down")
        try {
            service?.releaseAll()
        } finally {
            exitProcess(code)
        }
    }
}
