package app.tapir.agent.adb

import android.annotation.SuppressLint
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.Executor
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A wireless-debugging service of *this* device. [host] is always the loopback address: both the
 * pairing server and adbd's TLS server listen on all interfaces, and loopback avoids depending on
 * the Wi-Fi address.
 */
data class AdbEndpoint(
    val port: Int,
    val host: String = "127.0.0.1",
    /** mDNS instance name, when found through discovery. */
    val serviceName: String? = null,
)

/**
 * mDNS (NsdManager) discovery of `_adb-tls-pairing._tcp` and `_adb-tls-connect._tcp`, keeping only
 * services whose resolved address belongs to this device (other phones on the same Wi-Fi advertise
 * the same service types).
 */
class AdbServiceDiscovery(context: Context, private val trace: AdbTrace = AdbLog) {
    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)

    enum class Type(val nsdType: String) {
        PAIRING("_adb-tls-pairing._tcp"),
        CONNECT("_adb-tls-connect._tcp"),
    }

    /** Live set of this device's services of [type] (most recently resolved last). */
    fun watch(type: Type): Flow<List<AdbEndpoint>> = callbackFlow {
        val found = LinkedHashMap<String, AdbEndpoint>()
        val executor = Executor { it.run() }
        val infoCallbacks = HashMap<String, Any>()

        fun publish() {
            trySend(found.values.toList())
        }

        fun accept(name: String, port: Int, addresses: List<InetAddress>) {
            if (port <= 0) return
            val local = addresses.isEmpty() || addresses.any { isLocalAddress(it) }
            if (!local) {
                trace.event(AdbStage.DISCOVERY, "ignoring ${type.nsdType} \"$name\" on another host (${addresses.joinToString { it.hostAddress ?: "?" }})")
                return
            }
            val ep = AdbEndpoint(port = port, serviceName = name)
            synchronized(found) {
                if (found[name] == ep) return
                found.remove(name)
                found[name] = ep
            }
            trace.event(AdbStage.DISCOVERY, "found ${type.nsdType} \"$name\" port $port")
            publish()
        }

        fun lost(name: String) {
            val removed = synchronized(found) { found.remove(name) }
            if (removed != null) {
                trace.event(AdbStage.DISCOVERY, "lost ${type.nsdType} \"$name\"")
                publish()
            }
        }

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                trace.event(AdbStage.DISCOVERY, "mDNS discovery started for ${type.nsdType}")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                trace.event(AdbStage.ERROR, "mDNS discovery failed to start (error $errorCode)")
                close(AdbException.ProtocolError("mDNS discovery failed to start (error $errorCode)"))
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onServiceFound(info: NsdServiceInfo) {
                resolve(info, executor, infoCallbacks, ::accept, ::lost)
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                lost(info.serviceName)
            }
        }

        nsd.discoverServices(type.nsdType, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        awaitClose {
            runCatching { nsd.stopServiceDiscovery(discoveryListener) }
            if (Build.VERSION.SDK_INT >= 34) {
                synchronized(infoCallbacks) {
                    for (cb in infoCallbacks.values) runCatching { nsd.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback) }
                    infoCallbacks.clear()
                }
            }
        }
    }.conflate()

    /** First local service of [type] within [timeoutMillis], or null. */
    suspend fun find(type: Type, timeoutMillis: Long): AdbEndpoint? =
        withTimeoutOrNull(timeoutMillis) { watch(type).first { it.isNotEmpty() }.last() }

    @SuppressLint("NewApi")
    private fun resolve(
        info: NsdServiceInfo,
        executor: Executor,
        infoCallbacks: HashMap<String, Any>,
        accept: (String, Int, List<InetAddress>) -> Unit,
        lost: (String) -> Unit,
    ) {
        val name = info.serviceName
        if (Build.VERSION.SDK_INT >= 34) {
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    trace.event(AdbStage.ERROR, "resolving \"$name\" failed (error $errorCode)")
                }

                override fun onServiceUpdated(si: NsdServiceInfo) = accept(name, si.port, si.hostAddresses)
                override fun onServiceLost() = lost(name)
                override fun onServiceInfoCallbackUnregistered() = Unit
            }
            synchronized(infoCallbacks) {
                if (infoCallbacks.containsKey(name)) return
                infoCallbacks[name] = cb
            }
            try {
                nsd.registerServiceInfoCallback(info, executor, cb)
            } catch (e: IllegalArgumentException) {
                synchronized(infoCallbacks) { infoCallbacks.remove(name) }
                trace.event(AdbStage.ERROR, "cannot resolve \"$name\": ${e.message}")
            }
        } else {
            resolveQueued(info, accept)
        }
    }

    /** API < 34: NsdManager.resolveService allows one resolve at a time per process on older releases; serialize. */
    @Suppress("DEPRECATION")
    private fun resolveQueued(info: NsdServiceInfo, accept: (String, Int, List<InetAddress>) -> Unit) {
        synchronized(resolveQueue) {
            resolveQueue.addLast(info to accept)
            if (resolveBusy) return
            resolveBusy = true
        }
        resolveNextQueued()
    }

    @Suppress("DEPRECATION")
    private fun resolveNextQueued() {
        val next = synchronized(resolveQueue) {
            val n = resolveQueue.removeFirstOrNull()
            if (n == null) resolveBusy = false
            n
        } ?: return
        val (info, accept) = next
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {
                trace.event(AdbStage.ERROR, "resolving \"${si.serviceName}\" failed (error $errorCode)")
                resolveNextQueued()
            }

            override fun onServiceResolved(si: NsdServiceInfo) {
                accept(si.serviceName, si.port, listOfNotNull(si.host))
                resolveNextQueued()
            }
        })
    }

    private val resolveQueue = ArrayDeque<Pair<NsdServiceInfo, (String, Int, List<InetAddress>) -> Unit>>()
    private var resolveBusy = false

    companion object {
        /** True if [addr] is loopback or assigned to one of this device's interfaces. */
        fun isLocalAddress(addr: InetAddress): Boolean {
            if (addr.isLoopbackAddress) return true
            return try {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().any { nif ->
                    nif.inetAddresses.toList().any { a ->
                        a == addr || (a is Inet4Address && addr is Inet4Address && a.hostAddress == addr.hostAddress)
                    }
                }
            } catch (_: Exception) {
                false
            }
        }
    }
}
