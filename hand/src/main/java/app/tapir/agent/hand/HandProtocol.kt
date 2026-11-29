package app.tapir.agent.hand

/** Constants shared by the hand process and the host app (provider hand-off). */
internal object HandProtocol {
    /** Authority of HandProvider; matches `${applicationId}.hand` in the module manifest. */
    fun authorityFor(packageName: String): String = "$packageName.hand"

    const val METHOD_ATTACH = "attach"
    const val EXTRA_TOKEN = "token"
    const val EXTRA_BINDER = "hand"
    const val EXTRA_PID = "pid"
    const val EXTRA_PROTOCOL = "protocol"
    const val EXTRA_SDK = "sdk"
    const val EXTRA_OK = "ok"
    const val EXTRA_ERROR = "error"
    const val EXTRA_CLIENT = "client"

    /** Fully qualified entry class started by app_process. */
    const val MAIN_CLASS = "app.tapir.agent.hand.server.HandMain"
    const val PROCESS_NAME = "tapir_hand"

    /** Launch argument: idle timeout in milliseconds (0 = never exit for being idle). */
    const val ARG_IDLE_TIMEOUT = "--idle-timeout"
    const val DEFAULT_IDLE_TIMEOUT_MILLIS = 10 * 60 * 1000L
    const val MIN_IDLE_TIMEOUT_MILLIS = 1_000L
    /** Upper bound, so a typo cannot keep a forgotten hand around for years. */
    const val MAX_IDLE_TIMEOUT_MILLIS = 7 * 24 * 60 * 60 * 1000L

    /** True for 0 (disabled) and for MIN..MAX. */
    fun isValidIdleTimeout(millis: Long): Boolean =
        millis == 0L || millis in MIN_IDLE_TIMEOUT_MILLIS..MAX_IDLE_TIMEOUT_MILLIS

    /**
     * One-way transaction the hand sends to the client token just before it exits because it was
     * idle (payload: the timeout as a long), so the host can tell an idle exit from a crash.
     */
    const val NOTICE_IDLE_EXIT = 1
}
