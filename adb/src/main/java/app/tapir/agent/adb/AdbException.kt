package app.tapir.agent.adb

import java.io.IOException

/**
 * Every failure this module reports. Each subtype is something the UI can explain to the user;
 * [message] is an English developer-facing description (never contains the pairing code or key
 * material).
 */
sealed class AdbException(message: String, cause: Throwable? = null) : IOException(message, cause) {

    /** Wireless debugging is switched off (or no ADB service is advertised at all). */
    class WirelessDebuggingOff(message: String = "Wireless debugging is off") : AdbException(message)

    /** No `_adb-tls-pairing._tcp` service for this device appeared in time (pairing dialog not open). */
    class PairingServiceNotFound(message: String = "Pairing service not found; open \"Pair device with pairing code\"") :
        AdbException(message)

    /** No `_adb-tls-connect._tcp` service for this device was found. */
    class ConnectServiceNotFound(message: String = "Wireless debugging connect service not found") :
        AdbException(message)

    /** The pairing code was wrong (the encrypted PeerInfo did not authenticate), or the dialog rejected it. */
    class WrongPairingCode(message: String = "Wrong pairing code", cause: Throwable? = null) :
        AdbException(message, cause)

    /** The device does not know our key (never paired, or the pairing was revoked/forgotten). */
    class NotPaired(message: String = "This app is not paired (key rejected by adbd)", cause: Throwable? = null) :
        AdbException(message, cause)

    /** The TCP/TLS connection dropped or could not be made. */
    class ConnectionLost(message: String = "Connection lost", cause: Throwable? = null) :
        AdbException(message, cause)

    /** An operation did not complete in time. */
    class Timeout(message: String, cause: Throwable? = null) : AdbException(message, cause)

    /** The peer sent something this client does not understand. */
    class ProtocolError(message: String, cause: Throwable? = null) : AdbException(message, cause)

    /** adbd refused to open the requested service (e.g. unknown service name). */
    class ServiceRefused(message: String) : AdbException(message)

    /** The app's ADB identity (key/certificate) could not be created or loaded. */
    class IdentityUnavailable(message: String, cause: Throwable? = null) : AdbException(message, cause)

    /**
     * Not possible on this Android version. Pairing needs Android 12 (API 31): the RFC 8446 TLS
     * exporter it depends on has no public API on Android 11.
     */
    class Unsupported(message: String) : AdbException(message)
}
