package app.tapir.agent.hand.client

import android.content.Context
import android.os.Process
import app.tapir.agent.hand.HandProtocol

/**
 * Builds the shell command line that starts the hand. Run the result through an adb `shell:`
 * stream (uid shell); it returns immediately and the hand attaches via [HandProvider] within a
 * second or two (watch [HandConnection.state]).
 *
 * Shape of the command:
 * ```
 * CLASSPATH='<apk>' setsid app_process /system/bin --nice-name=tapir_hand \
 *     app.tapir.agent.hand.server.HandMain --package <pkg> --user <userId> --token <token> \
 *     </dev/null >/dev/null 2>&1 &
 * ```
 * `setsid` puts the hand in its own session and process group, so neither the SIGHUP sent when
 * the shell's session ends nor adbd killing the shell's process group reaches it; the trailing
 * `&` plus closed stdio lets the adb shell stream close at once.
 *
 * Idle shutdown: the hand exits after [DEFAULT_IDLE_TIMEOUT_MILLIS] (10 minutes) with no display
 * and no call. Pass another timeout, or [IDLE_TIMEOUT_DISABLED], to the overloads taking
 * `idleTimeoutMillis` (it is appended as `--idle-timeout <ms>`), or change it later with
 * `IHandService.setIdleTimeoutMillis`.
 */
class HandLauncher(context: Context) {
    private val appContext = context.applicationContext

    /** Generates a new one-time token, moves [HandConnection] to Starting, and returns the command. */
    fun prepareLaunchCommand(): String {
        val token = HandConnection.newLaunchToken()
        return buildCommand(
            apkPath = appContext.applicationInfo.sourceDir,
            packageName = appContext.packageName,
            userId = Process.myUid() / PER_USER_RANGE,
            token = token,
        )
    }

    /** As [prepareLaunchCommand], with an idle timeout (0 = [IDLE_TIMEOUT_DISABLED]; else 1 s .. 7 days). */
    fun prepareLaunchCommand(idleTimeoutMillis: Long): String {
        require(HandProtocol.isValidIdleTimeout(idleTimeoutMillis)) { "idle timeout out of range: $idleTimeoutMillis" }
        val token = HandConnection.newLaunchToken()
        return buildCommand(
            apkPath = appContext.applicationInfo.sourceDir,
            packageName = appContext.packageName,
            userId = Process.myUid() / PER_USER_RANGE,
            token = token,
            idleTimeoutMillis = idleTimeoutMillis,
        )
    }

    companion object {
        private const val PER_USER_RANGE = 100_000

        /** The hand's idle timeout when the command does not set one. */
        const val DEFAULT_IDLE_TIMEOUT_MILLIS: Long = HandProtocol.DEFAULT_IDLE_TIMEOUT_MILLIS

        /** Pass as idleTimeoutMillis to keep the hand running without displays or calls. */
        const val IDLE_TIMEOUT_DISABLED: Long = 0L

        /** Pure function; [token] must be hex, [packageName] a valid package name. */
        fun buildCommand(apkPath: String, packageName: String, userId: Int, token: String): String {
            require(packageName.matches(Regex("[A-Za-z0-9_.]+"))) { "bad package name" }
            require(token.matches(Regex("[0-9a-f]{16,128}"))) { "token must be lowercase hex" }
            require(userId >= 0)
            return "CLASSPATH=${shellQuote(apkPath)} setsid app_process /system/bin " +
                "--nice-name=${HandProtocol.PROCESS_NAME} ${HandProtocol.MAIN_CLASS} " +
                "--package $packageName --user $userId --token $token " +
                "</dev/null >/dev/null 2>&1 &"
        }

        /** As the four-argument form, plus `--idle-timeout <idleTimeoutMillis>`. */
        fun buildCommand(apkPath: String, packageName: String, userId: Int, token: String, idleTimeoutMillis: Long): String {
            require(HandProtocol.isValidIdleTimeout(idleTimeoutMillis)) { "idle timeout out of range: $idleTimeoutMillis" }
            val base = buildCommand(apkPath, packageName, userId, token)
            val tail = " </dev/null >/dev/null 2>&1 &"
            check(base.endsWith(tail))
            return base.removeSuffix(tail) + " ${HandProtocol.ARG_IDLE_TIMEOUT} $idleTimeoutMillis" + tail
        }

        /**
         * [command] safe for logs: the one-time token (any `--token` value) replaced by
         * `<redacted>`. Never log a launch command without this.
         */
        fun redactForLog(command: String): String =
            command.replace(Regex("(--token)(=|\\s+)\\S+"), "$1$2<redacted>")

        private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
    }
}
