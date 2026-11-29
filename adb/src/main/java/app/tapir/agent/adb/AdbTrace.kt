package app.tapir.agent.adb

/** Protocol stages reported through [AdbTrace]; the lab app prints them so a device failure can be located. */
enum class AdbStage {
    // Discovery
    DISCOVERY,

    // Pairing
    PAIRING_SERVICE_FOUND,
    PAIRING_TCP_CONNECTED,
    PAIRING_TLS_UP,
    PAIRING_SPAKE2_SENT,
    PAIRING_SPAKE2_EXCHANGED,
    PAIRING_PEER_INFO_SENT,
    PAIRING_PEER_INFO_EXCHANGED,
    PAIRED,

    // Connecting
    CONNECT_SERVICE_FOUND,
    CONNECT_TCP_CONNECTED,
    CNXN_SENT,
    STLS_RECEIVED,
    STLS_SENT,
    CONNECT_TLS_UP,
    CNXN_RECEIVED,

    // Streams
    STREAM_OPEN_SENT,
    STREAM_OPENED,
    STREAM_OUTPUT,
    STREAM_EXIT,
    STREAM_CLOSED,

    // Identity / self-test
    IDENTITY,

    // Anything else
    INFO,
    ERROR,
}

/**
 * Receives protocol progress. Implementations must be thread-safe and fast; they are called from
 * I/O threads. Messages never contain the pairing code, keys or exported keying material.
 */
fun interface AdbTrace {
    fun event(stage: AdbStage, message: String)

    companion object {
        val NONE: AdbTrace = AdbTrace { _, _ -> }
    }
}
