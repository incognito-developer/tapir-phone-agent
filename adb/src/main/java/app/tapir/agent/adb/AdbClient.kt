package app.tapir.agent.adb

import android.content.Context
import android.os.Build
import android.provider.Settings
import app.tapir.agent.adb.pairing.PairingClient
import app.tapir.agent.adb.protocol.AdbConnection
import app.tapir.agent.adb.protocol.AdbConnector
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * Entry point: this app's own ADB client for the phone's Wireless debugging.
 *
 * All suspend functions run their blocking work on [Dispatchers.IO]; call them from any coroutine
 * (including the main thread's). One instance per process is enough; it is thread-safe.
 *
 * @param keyName shown by Settings as the paired device's name ("Paired devices" list). Spaces and
 *   unusual characters are replaced.
 */
class AdbClient(
    context: Context,
    keyName: String = "tapir@" + Build.MODEL,
    private val trace: AdbTrace = AdbLog,
) {
    private val appContext = context.applicationContext
    private val identities = AdbIdentityStore(appContext, keyName, trace)
    val discovery = AdbServiceDiscovery(appContext, trace)
    private val lastPortFile = File(appContext.noBackupFilesDir, "tapir-adb/last-connect-port")

    /** Loads the persisted identity, creating it (with an on-device TLS self-test) on first use. */
    suspend fun identity(): AdbIdentity = withContext(Dispatchers.IO) {
        try {
            identities.loadOrCreate()
        } catch (e: AdbException) {
            throw e
        } catch (e: Exception) {
            throw AdbException.IdentityUnavailable("could not create the ADB identity: ${e.message}", e)
        }
    }

    /** Deletes the identity; the next [identity] call makes a new one, which must be paired again. */
    suspend fun resetIdentity() = withContext(Dispatchers.IO) { identities.reset() }

    /** Re-runs the on-device TLS self-test (diagnostics). Returns a one-line verdict. */
    suspend fun selfTest(): String = withContext(Dispatchers.IO) {
        val r = identities.selfTest()
        (if (r.ok) "PASS: " else "FAIL: ") + r.detail
    }

    /**
     * Pairs with the device using the 6-digit code from "Pair device with pairing code".
     * If [endpoint] is null the pairing service is found through mDNS within [discoveryTimeoutMillis].
     * Returns the device's GUID on success.
     *
     * Throws [AdbException.WrongPairingCode], [AdbException.PairingServiceNotFound],
     * [AdbException.WirelessDebuggingOff], [AdbException.Timeout], [AdbException.ConnectionLost].
     */
    suspend fun pair(code: CharSequence, endpoint: AdbEndpoint? = null, discoveryTimeoutMillis: Long = 15_000): String {
        val codeBytes = PairingClient.normalizeCode(code)
        try {
            val id = identity()
            val ep = endpoint ?: run {
                ensureWirelessDebuggingMaybeOn()
                discovery.find(AdbServiceDiscovery.Type.PAIRING, discoveryTimeoutMillis)
                    ?: throw AdbException.PairingServiceNotFound()
            }
            trace.event(AdbStage.PAIRING_SERVICE_FOUND, "pairing service at ${ep.host}:${ep.port}${ep.serviceName?.let { " (\"$it\")" } ?: ""}")
            return runInterruptible(Dispatchers.IO) {
                PairingClient.pair(ep.host, ep.port, codeBytes, id.tls, id.adbPublicKey, AndroidTlsExporter, trace)
            }
        } catch (e: AdbException) {
            trace.event(AdbStage.ERROR, "pairing failed: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        } finally {
            codeBytes.fill(0)
        }
    }

    /**
     * Connects to adbd over TLS. With [endpoint] null: tries the last port that worked, then mDNS
     * discovery of `_adb-tls-connect._tcp` within [discoveryTimeoutMillis].
     *
     * Throws [AdbException.NotPaired] if adbd does not accept our key, plus the discovery/connection
     * failures listed on [AdbException].
     */
    suspend fun connect(endpoint: AdbEndpoint? = null, discoveryTimeoutMillis: Long = 10_000): AdbConnection {
        try {
            val id = identity()
            if (endpoint != null) return connectTo(endpoint, id)

            val last = readLastPort()
            if (last != null) {
                try {
                    trace.event(AdbStage.CONNECT_SERVICE_FOUND, "trying last known connect port $last")
                    return connectTo(AdbEndpoint(last), id)
                } catch (e: AdbException.ConnectServiceNotFound) {
                    trace.event(AdbStage.INFO, "last port $last no longer open; discovering")
                } catch (e: AdbException.ProtocolError) {
                    trace.event(AdbStage.INFO, "last port $last is not adbd any more; discovering")
                }
            }
            ensureWirelessDebuggingMaybeOn()
            val ep = discovery.find(AdbServiceDiscovery.Type.CONNECT, discoveryTimeoutMillis)
                ?: throw if (wirelessDebuggingEnabled() == false) AdbException.WirelessDebuggingOff()
                else AdbException.ConnectServiceNotFound()
            return connectTo(ep, id)
        } catch (e: AdbException) {
            trace.event(AdbStage.ERROR, "connect failed: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
    }

    private suspend fun connectTo(ep: AdbEndpoint, id: AdbIdentity): AdbConnection {
        trace.event(AdbStage.CONNECT_SERVICE_FOUND, "adbd at ${ep.host}:${ep.port}${ep.serviceName?.let { " (\"$it\")" } ?: ""}")
        val conn = runInterruptible(Dispatchers.IO) { AdbConnector.connect(ep.host, ep.port, id.tls, trace) }
        withContext(Dispatchers.IO) { writeLastPort(ep.port) }
        return conn
    }

    /**
     * Settings.Global "adb_wifi_enabled": true/false, or null if the platform does not let this
     * app read it.
     */
    fun wirelessDebuggingEnabled(): Boolean? = try {
        val v = Settings.Global.getString(appContext.contentResolver, "adb_wifi_enabled")
        v?.let { it == "1" }
    } catch (_: SecurityException) {
        null
    }

    /** Settings.Global DEVELOPMENT_SETTINGS_ENABLED, or null if unreadable. */
    fun developerOptionsEnabled(): Boolean? = try {
        Settings.Global.getInt(appContext.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
    } catch (_: SecurityException) {
        null
    }

    private fun ensureWirelessDebuggingMaybeOn() {
        if (wirelessDebuggingEnabled() == false) throw AdbException.WirelessDebuggingOff()
    }

    private fun readLastPort(): Int? = try {
        lastPortFile.takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 }
    } catch (_: Exception) {
        null
    }

    private fun writeLastPort(port: Int) {
        try {
            lastPortFile.parentFile?.mkdirs()
            lastPortFile.writeText(port.toString())
        } catch (_: Exception) {
        }
    }
}
