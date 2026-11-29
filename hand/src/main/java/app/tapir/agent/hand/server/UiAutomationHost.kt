package app.tapir.agent.hand.server

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import app.tapir.agent.hand.IHandService
import java.lang.reflect.Constructor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * The hand's UiAutomation: an accessibility connection as uid shell, used only to read and act on
 * the windows of this hand's own virtual displays (see ScreenReader).
 *
 * Lifecycle: connected on demand by the first [use], never on the main thread (connecting waits
 * for a callback that may be delivered there); disconnected after [IDLE_MILLIS] without use, when
 * the last display is released, on shutdown, and by the host (disconnectUiAutomation). If the hand
 * dies, the system drops the connection with the process.
 *
 * Always connected with FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES, so TalkBack and every other
 * enabled accessibility service keep running.
 *
 * What others can observe while it is connected (also in the report): AccessibilityManager reports
 * accessibility as enabled to every app of the user, and getEnabledAccessibilityServiceList()
 * includes a UiAutomation entry (no component name); apps therefore start sending accessibility
 * events, from all displays, to system_server, which forwards the event types we keep to this
 * process, where they are dropped unread (no listener). Settings' list of accessibility services
 * and Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES do not change. Only one UiAutomation can be
 * connected per device: while ours is, `uiautomator`/instrumentation tests cannot connect (and
 * while theirs is, ours reports ERROR_UI_AUTOMATION_BUSY).
 *
 * Hidden API (all by reflection, every attempt recorded for [diagnostics]):
 *  - android.app.UiAutomationConnection() and android.app.IUiAutomationConnection
 *  - UiAutomation(Looper, IUiAutomationConnection), UiAutomation(Context, IUiAutomationConnection),
 *    UiAutomation(int displayId, Looper, IUiAutomationConnection): first one that exists
 *  - UiAutomation.connectWithTimeout(int flags, long) else connect(int flags); disconnect()
 *  - UiAutomationConnection.disconnect() and its field mClient (registered or not), used when
 *    UiAutomation.disconnect() failed half way (it forgets its own state before it unregisters)
 *
 * Ownership: UiAutomationConnection.connect() records Binder.getCallingUid() as its owner and
 * refuses disconnect() from any other uid. Construction, connect and teardown therefore always run
 * with the calling identity cleared ([HandIdentity.asSelf]), so the owner is this process (shell)
 * whichever thread gets there: a binder thread serving the host, the idle timer, or shutdown.
 *
 * Truthful state: if a teardown fails, the registration is kept as [State.ORPHANED] (not forgotten),
 * reported by [diagnostics], retried on the idle timer and before any new connect, and finally
 * dropped by the system when this process exits.
 */
internal class UiAutomationHost(private val context: Context) {
    enum class State { DISCONNECTED, CONNECTED, ORPHANED }
    enum class Teardown { DONE, BUSY, FAILED }

    private val lock = ReentrantLock()
    /** Usable UiAutomation while connected. */
    private var ui: UiAutomation? = null
    /** The UiAutomationConnection while it is (or may still be) registered with the system. */
    private var registered: Any? = null
    private var callbackThread: HandlerThread? = null
    private val timerThread = HandlerThread("tapir-uia-timer").apply { start() }
    private val timer = Handler(timerThread.looper)
    private val idleCheck = Runnable { disconnectIfIdle() }
    /** Displays whose windows this connection has already seen (later reads skip the settle wait). */
    private val windowsSeen = HashSet<Int>()

    @Volatile private var lastUse = 0L
    @Volatile private var constructedWith: String? = null
    @Volatile private var connectedWith: String? = null
    @Volatile private var lastError: String? = null
    @Volatile private var lastTeardownError: String? = null
    @Volatile private var connects = 0
    @Volatile private var teardowns = 0
    @Volatile private var teardownFailures = 0
    @Volatile private var orphanRetries = 0
    @Volatile private var connectMillis = -1L
    @Volatile private var lastSettle: String = "none"

    val state: State get() = when {
        ui != null -> State.CONNECTED
        registered != null -> State.ORPHANED
        else -> State.DISCONNECTED
    }

    /** True while anything of ours may be registered with the system (connected or orphaned). */
    val isConnected: Boolean get() = registered != null

    /**
     * Runs [block] with a connected UiAutomation, connecting first if needed. Failures to connect
     * leave as ERROR_UI_AUTOMATION_UNAVAILABLE / _BUSY. A connection that broke during [block]
     * is torn down, so the next call connects again.
     */
    fun <T> use(block: (UiAutomation) -> T): T {
        check(Looper.myLooper() != Looper.getMainLooper()) { "UiAutomation is never used on the main thread" }
        if (!lock.tryLock(LOCK_WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
            throw HandFailure.of(IHandService.ERROR_UI_AUTOMATION_BUSY, "screen reader busy with another call")
        }
        try {
            val u = ui ?: connectLocked()
            lastUse = SystemClock.uptimeMillis()
            try {
                return HandIdentity.asSelf { block(u) }
            } catch (e: IllegalStateException) {
                // "not connected" etc.: drop it; typed errors from block are rethrown as they are.
                if (app.tapir.agent.hand.HandWire.parse(e.message) != null) throw e
                lastError = HandFailure.describe(e)
                teardownLocked("broken: ${e.javaClass.simpleName}")
                throw HandFailure.of(IHandService.ERROR_UI_AUTOMATION_UNAVAILABLE, "accessibility connection broke: ${HandFailure.describe(e)}")
            } finally {
                lastUse = SystemClock.uptimeMillis()
                timer.removeCallbacks(idleCheck)
                timer.postDelayed(idleCheck, IDLE_MILLIS)
            }
        } finally {
            lock.unlock()
        }
    }

    /**
     * Inside [use] only: waits (bounded by [maxMillis]) until [probe] sees windows of [displayId],
     * clearing the client's accessibility cache between tries. Skipped for a display this
     * connection has already seen, so later reads stay fast.
     */
    fun settle(ui: UiAutomation, displayId: Int, maxMillis: Long, probe: () -> Boolean): WindowSettle.Result? {
        check(lock.isHeldByCurrentThread) { "settle outside use" }
        if (displayId in windowsSeen) return null
        val r = WindowSettle.poll(
            maxMillis = maxMillis,
            stepMillis = SETTLE_STEP_MILLIS,
            now = SystemClock::uptimeMillis,
            sleep = { SystemClock.sleep(it) },
            between = { clearCache(ui) },
            probe = probe,
        )
        if (r.found) windowsSeen += displayId
        lastSettle = "display=$displayId $r"
        Log.i(TAG, "window settle $lastSettle")
        return r
    }

    /** Inside [use] only: records that windows of [displayId] were seen on this connection. */
    fun noteWindowsSeen(displayId: Int) {
        if (lock.isHeldByCurrentThread) windowsSeen += displayId
    }

    fun forgetDisplay(displayId: Int) {
        if (lock.tryLock()) try { windowsSeen -= displayId } finally { lock.unlock() }
    }

    private fun clearCache(ui: UiAutomation) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try { ui.clearCache() } catch (_: RuntimeException) { }
        }
        // Below 34 there is no public call; the cache is invalidated by window-change events.
    }

    /**
     * Tears down now if anything is registered; waits at most [waitMillis] for a running call.
     * Returns DONE only when nothing of ours is registered afterwards.
     */
    fun disconnect(reason: String, waitMillis: Long = LOCK_WAIT_MILLIS): Teardown {
        if (!lock.tryLock(waitMillis, TimeUnit.MILLISECONDS)) {
            Log.w(TAG, "UiAutomation teardown ($reason) skipped: in use")
            return Teardown.BUSY
        }
        try {
            return if (teardownLocked(reason)) Teardown.DONE else Teardown.FAILED
        } finally {
            lock.unlock()
        }
    }

    private fun disconnectIfIdle() {
        if (!lock.tryLock()) {
            timer.postDelayed(idleCheck, IDLE_MILLIS)
            return
        }
        try {
            when {
                ui != null && SystemClock.uptimeMillis() - lastUse >= IDLE_MILLIS -> teardownLocked("idle")
                ui == null && registered != null && orphanRetries < MAX_ORPHAN_RETRIES -> {
                    orphanRetries++
                    teardownLocked("orphan retry $orphanRetries")
                }
            }
        } finally {
            lock.unlock()
        }
    }

    private fun connectLocked(): UiAutomation {
        if (registered != null && !teardownLocked("before reconnect")) {
            throw HandFailure.of(IHandService.ERROR_UI_AUTOMATION_BUSY,
                "an earlier UiAutomation registration of this hand could not be removed: $lastTeardownError")
        }
        val t0 = SystemClock.uptimeMillis()
        val thread = HandlerThread("tapir-uia").apply { start() }
        var connection: Any? = null
        try {
            return HandIdentity.asSelf {
                connection = try {
                    Reflect.clazz("android.app.UiAutomationConnection").getDeclaredConstructor()
                        .apply { isAccessible = true }.newInstance()
                } catch (e: ReflectiveOperationException) {
                    throw HiddenApiException("UiAutomationConnection()", "cannot construct", e)
                }
                val connectionType = Reflect.clazz("android.app.IUiAutomationConnection")
                val u = construct(thread.looper, connection!!, connectionType)
                registered = connection // from here on it may be registered, whatever happens
                connect(u)
                ui = u
                callbackThread = thread
                tune(u)
                windowsSeen.clear()
                orphanRetries = 0
                connects++
                connectMillis = SystemClock.uptimeMillis() - t0
                lastError = null
                Log.i(TAG, "UiAutomation connected via $constructedWith / $connectedWith in $connectMillis ms")
                u
            }
        } catch (e: Throwable) {
            lastError = HandFailure.describe(e)
            Log.w(TAG, "UiAutomation connect failed: ${HandFailure.describe(e)}")
            if (registered != null) {
                if (ui == null) callbackThread = thread
                teardownLocked("connect failed")
            } else {
                thread.quitSafely()
            }
            if (e is RuntimeException && app.tapir.agent.hand.HandWire.parse(e.message) != null) throw e
            val busy = e is IllegalStateException && (e.message.orEmpty().contains("already", ignoreCase = true) ||
                e.message.orEmpty().contains("registered", ignoreCase = true))
            throw HandFailure.of(
                if (busy) IHandService.ERROR_UI_AUTOMATION_BUSY else IHandService.ERROR_UI_AUTOMATION_UNAVAILABLE,
                "UiAutomation could not connect: ${HandFailure.describe(e)}",
            )
        }
    }

    private fun construct(looper: Looper, connection: Any, connectionType: Class<*>): UiAutomation {
        val tried = ArrayList<String>()
        val candidates: List<Pair<String, () -> Constructor<UiAutomation>>> = listOf(
            "UiAutomation(Looper,IUiAutomationConnection)" to { UiAutomation::class.java.getDeclaredConstructor(Looper::class.java, connectionType) },
            "UiAutomation(Context,IUiAutomationConnection)" to { UiAutomation::class.java.getDeclaredConstructor(Context::class.java, connectionType) },
            "UiAutomation(int,Looper,IUiAutomationConnection)" to {
                UiAutomation::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType, Looper::class.java, connectionType)
            },
        )
        for ((name, find) in candidates) {
            val ctor = try { find() } catch (_: NoSuchMethodException) { tried += "$name: missing"; continue }
            ctor.isAccessible = true
            val args: Array<Any?> = when (ctor.parameterTypes.size) {
                3 -> arrayOf(0, looper, connection) // displayId only sets defaults we never use
                else -> if (ctor.parameterTypes[0] == Context::class.java) arrayOf(context, connection) else arrayOf(looper, connection)
            }
            try {
                val u = ctor.newInstance(*args)
                constructedWith = name
                return u
            } catch (e: java.lang.reflect.InvocationTargetException) {
                tried += "$name: ${HandFailure.describe(e.targetException ?: e)}"
            } catch (e: ReflectiveOperationException) {
                tried += "$name: ${HandFailure.describe(e)}"
            }
        }
        constructedWith = "none (${tried.joinToString("; ")})"
        throw HiddenApiException("UiAutomation constructor", tried.joinToString("; "))
    }

    private fun connect(u: UiAutomation) {
        val flags = UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES
        val withTimeout = Reflect.methodOrNull(UiAutomation::class.java, "connectWithTimeout",
            Int::class.javaPrimitiveType!!, Long::class.javaPrimitiveType!!)
        if (withTimeout != null) {
            Reflect.invoke(withTimeout, u, flags, CONNECT_TIMEOUT_MILLIS)
            connectedWith = "connectWithTimeout(FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)"
            return
        }
        Reflect.invoke(Reflect.method(UiAutomation::class.java, "connect", Int::class.javaPrimitiveType!!), u, flags)
        connectedWith = "connect(FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)"
    }

    /** Interactive windows of all displays (needed for getWindowsOnAllDisplays) and the full tree. */
    private fun tune(u: UiAutomation) {
        val info = u.serviceInfo ?: return
        info.flags = info.flags or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
            AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        u.serviceInfo = info
    }

    /** True / false if UiAutomationConnection.mClient can be read, null if not. */
    private fun stillRegistered(connection: Any): Boolean? =
        try { Reflect.field(connection, "mClient") != null } catch (_: Exception) { null }

    /**
     * UiAutomation.disconnect(), then UiAutomationConnection.disconnect() if the connection is still
     * registered (UiAutomation forgets its own state before it unregisters, so a failure half way
     * leaves only the connection to retry with). Returns true when nothing is registered after.
     */
    private fun teardownLocked(reason: String): Boolean {
        val connection = registered ?: return true
        val u = ui
        ui = null // never used again, whatever happens below
        windowsSeen.clear()
        timer.removeCallbacks(idleCheck)
        val errors = ArrayList<String>()
        HandIdentity.asSelf {
            if (u != null) {
                try {
                    Reflect.invoke(Reflect.method(UiAutomation::class.java, "disconnect"), u)
                } catch (e: Throwable) {
                    errors += "UiAutomation.disconnect: ${HandFailure.describe(e)}"
                }
            }
            if (u == null || errors.isNotEmpty() || stillRegistered(connection) == true) {
                if (stillRegistered(connection) != false) {
                    try {
                        Reflect.invoke(Reflect.method(connection.javaClass, "disconnect"), connection)
                    } catch (e: Throwable) {
                        errors += "UiAutomationConnection.disconnect: ${HandFailure.describe(e)}"
                    }
                }
            }
        }
        callbackThread?.quitSafely()
        callbackThread = null
        teardowns++
        // The field says it best; without it, only an error-free teardown counts as done.
        val still = stillRegistered(connection) ?: errors.isNotEmpty()
        if (!still) {
            registered = null
            lastTeardownError = null
            Log.i(TAG, "UiAutomation disconnected ($reason)" + if (errors.isEmpty()) "" else " after: ${errors.joinToString("; ")}")
            return true
        }
        teardownFailures++
        lastTeardownError = errors.joinToString("; ").ifEmpty { "still registered" }
        Log.w(TAG, "UiAutomation teardown ($reason) failed, registration kept: $lastTeardownError")
        if (orphanRetries < MAX_ORPHAN_RETRIES) timer.postDelayed(idleCheck, IDLE_MILLIS)
        return false
    }

    /** No screen content: how the connection was made, its state and the last errors. */
    fun diagnostics(): String =
        "uia state=$state connected=${ui != null} registered=${registered != null} constructedWith=$constructedWith " +
            "connectedWith=$connectedWith connects=$connects lastConnectMs=$connectMillis lastError=$lastError " +
            "teardowns=$teardowns teardownFailures=$teardownFailures lastTeardownError=$lastTeardownError " +
            "idleDisconnectMs=$IDLE_MILLIS lastSettle: $lastSettle"

    companion object {
        private const val TAG = HandMain.TAG
        const val IDLE_MILLIS = 30_000L
        /** First read of a display after a fresh connect: wait at most this long for its windows. */
        const val SETTLE_MAX_MILLIS = 1_500L
        private const val SETTLE_STEP_MILLIS = 100L
        private const val MAX_ORPHAN_RETRIES = 3
        private const val CONNECT_TIMEOUT_MILLIS = 5_000L
        private const val LOCK_WAIT_MILLIS = 10_000L
    }
}
