package app.tapir.agent.hand.client

import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.util.Log
import app.tapir.agent.hand.HandProtocol
import app.tapir.agent.hand.IHandService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.security.MessageDigest
import java.security.SecureRandom

/** Connection state of the hand, as seen by the host app. */
sealed interface HandState {
    /** No hand is attached. [reason] says why (null before the first launch). */
    data class Disconnected(val reason: String?) : HandState

    /** A launch command was prepared; waiting for the hand to attach through HandProvider. */
    data class Starting(val sinceUptimeMillis: Long) : HandState

    /** The hand is attached and alive. */
    data class Connected(val service: IHandService, val pid: Int, val sdkInt: Int) : HandState
}

/**
 * Process-wide connection to the hand. The hand attaches itself by calling [HandProvider];
 * everything else in the app observes [state] or calls [service].
 */
object HandConnection {
    private const val TAG = "TapirHandClient"
    /** How long a launch token stays valid and how long [HandState.Starting] lasts at most. */
    const val LAUNCH_TIMEOUT_MILLIS = 30_000L

    /** [HandState.Disconnected.reason] starts with this when the hand exited for being idle. */
    const val IDLE_EXIT_REASON_PREFIX = "hand exited after"

    private val lock = Any()
    private val _state = MutableStateFlow<HandState>(HandState.Disconnected(null))
    private val mainHandler = Handler(Looper.getMainLooper())
    private val random = SecureRandom()

    private var pendingToken: ByteArray? = null
    private var pendingIssuedAt = 0L
    private var connectedBinder: IBinder? = null
    /** Kept alive for as long as the hand is attached; the hand exits when this process dies. */
    private var clientToken: ClientToken? = null

    /**
     * The binder the hand holds on to. Its death tells the hand this process is gone; in the other
     * direction the hand sends [HandProtocol.NOTICE_IDLE_EXIT] on it before an idle exit.
     */
    private class ClientToken : Binder() {
        @Volatile var idleExitTimeoutMillis = -1L

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == HandProtocol.NOTICE_IDLE_EXIT) {
                val uid = getCallingUid()
                if (uid != Process.SHELL_UID && uid != Process.ROOT_UID) return false
                idleExitTimeoutMillis = data.readLong()
                Log.i(TAG, "hand announced idle exit (timeout $idleExitTimeoutMillis ms)")
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    val state: StateFlow<HandState> = _state.asStateFlow()

    /** Displays created but not cleanly released (survives app restarts); set up by HandProvider. */
    @Volatile internal var ledger: DisplayLedger? = null
        private set

    internal fun init(appContext: android.content.Context) {
        if (ledger == null) ledger = DisplayLedger(appContext)
    }

    /** The attached hand, or null. */
    val service: IHandService? get() = (_state.value as? HandState.Connected)?.service

    /** The attached hand; throws [HandError.HandNotAlive] (an IllegalStateException) if there is none. */
    fun requireService(): IHandService =
        service ?: throw HandError.HandNotAlive("Tapir hand is not connected (${_state.value})")

    /** Suspends until a hand is connected. */
    suspend fun awaitService(timeoutMillis: Long = LAUNCH_TIMEOUT_MILLIS): IHandService =
        withTimeout(timeoutMillis) { state.filterIsInstance<HandState.Connected>().first().service }

    /** Asks the attached hand to release its displays and exit. */
    fun shutdown() {
        val svc: IHandService?
        synchronized(lock) {
            svc = service
            connectedBinder = null
            clientToken = null
            pendingToken = null
            _state.value = HandState.Disconnected("shut down by app")
        }
        if (svc != null) {
            Thread({
                try {
                    svc.shutdown()
                } catch (e: Exception) {
                    Log.i(TAG, "hand shutdown call: $e")
                }
            }, "tapir-hand-shutdown").start()
        }
    }

    /** Reports that starting the hand failed before it could attach (e.g. adb shell error). */
    fun launchFailed(reason: String) {
        synchronized(lock) {
            if (_state.value is HandState.Starting) {
                pendingToken = null
                _state.value = HandState.Disconnected(reason)
            }
        }
    }

    /** Generates a fresh one-time token (replacing any earlier pending one). */
    internal fun newLaunchToken(): String {
        val bytes = ByteArray(32).also { random.nextBytes(it) }
        val hex = bytes.joinToString("") { "%02x".format(it) }
        val now = SystemClock.uptimeMillis()
        synchronized(lock) {
            pendingToken = hex.toByteArray()
            pendingIssuedAt = now
            if (_state.value !is HandState.Connected) _state.value = HandState.Starting(now)
        }
        mainHandler.postDelayed({
            synchronized(lock) {
                if (pendingIssuedAt == now && pendingToken != null) {
                    pendingToken = null
                    if (_state.value is HandState.Starting) {
                        _state.value = HandState.Disconnected("hand did not connect within ${LAUNCH_TIMEOUT_MILLIS / 1000} s")
                    }
                }
            }
        }, LAUNCH_TIMEOUT_MILLIS)
        return hex
    }

    /** Called by [HandProvider] on a binder thread. Returns the reply bundle for the hand. */
    internal fun attach(callingUid: Int, extras: Bundle?): Bundle {
        if (callingUid != Process.SHELL_UID && callingUid != Process.ROOT_UID) {
            Log.w(TAG, "rejected attach from uid $callingUid")
            return reject("caller uid not allowed")
        }
        val token = extras?.getString(HandProtocol.EXTRA_TOKEN)
        val binder = extras?.getBinder(HandProtocol.EXTRA_BINDER)
        val protocol = extras?.getInt(HandProtocol.EXTRA_PROTOCOL, -1) ?: -1
        val pid = extras?.getInt(HandProtocol.EXTRA_PID, -1) ?: -1
        val sdk = extras?.getInt(HandProtocol.EXTRA_SDK, -1) ?: -1
        if (token == null) return reject("missing token")

        val previous: IHandService?
        val client = ClientToken()
        synchronized(lock) {
            val expected = pendingToken
            val fresh = SystemClock.uptimeMillis() - pendingIssuedAt <= LAUNCH_TIMEOUT_MILLIS
            if (expected == null || !fresh || !MessageDigest.isEqual(expected, token.toByteArray())) {
                Log.w(TAG, "rejected attach from uid $callingUid: token mismatch or expired")
                return reject("invalid token")
            }
            if (binder == null) return reject("missing binder")
            if (protocol != IHandService.PROTOCOL_VERSION) {
                pendingToken = null
                _state.value = HandState.Disconnected("hand protocol $protocol, app expects ${IHandService.PROTOCOL_VERSION}")
                return reject("protocol mismatch")
            }
            pendingToken = null // one-time
            try {
                binder.linkToDeath({ onHandDied(binder, client) }, 0)
            } catch (e: Exception) {
                _state.value = HandState.Disconnected("hand died during attach")
                return reject("binder dead")
            }
            previous = service
            connectedBinder = binder
            clientToken = client
            _state.value = HandState.Connected(IHandService.Stub.asInterface(binder), pid, sdk)
        }
        Log.i(TAG, "hand attached: pid=$pid sdk=$sdk")
        cleanUpAfterEarlierHands(IHandService.Stub.asInterface(binder))
        if (previous != null && previous.asBinder() != binder) {
            Thread({ runCatching { previous.shutdown() } }, "tapir-hand-replace").start()
        }
        return Bundle().apply {
            putBoolean(HandProtocol.EXTRA_OK, true)
            putBinder(HandProtocol.EXTRA_CLIENT, client)
        }
    }

    /** Removes tasks a dead hand may have left on displays that no longer exist (off the binder thread). */
    private fun cleanUpAfterEarlierHands(hand: IHandService) {
        val ledger = ledger ?: return
        Thread({
            try {
                val ids = ledger.ids()
                if (ids.isNotEmpty()) {
                    val clean = hand.removeStrandedTasks(ids.toIntArray())
                    ledger.remove(clean.toList())
                    Log.i(TAG, "stranded-task cleanup: recorded=$ids clean=${clean.toList()}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "stranded-task cleanup failed", e)
            }
        }, "tapir-hand-cleanup").start()
    }

    private fun onHandDied(binder: IBinder, client: ClientToken) {
        synchronized(lock) {
            if (connectedBinder == binder) {
                connectedBinder = null
                clientToken = null
                val idle = client.idleExitTimeoutMillis
                _state.value = HandState.Disconnected(
                    if (idle >= 0) "$IDLE_EXIT_REASON_PREFIX ${idle / 1000} s without displays or calls" else "hand process died",
                )
            }
        }
        Log.i(TAG, "hand binder died")
    }

    private fun reject(why: String) = Bundle().apply {
        putBoolean(HandProtocol.EXTRA_OK, false)
        putString(HandProtocol.EXTRA_ERROR, why)
    }
}
