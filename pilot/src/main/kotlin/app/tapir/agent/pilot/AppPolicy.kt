package app.tapir.agent.pilot

/** What the agent may do in one app. The user sets it per app. */
enum class AppLevel {
    ALLOWED,

    /** Every tap and long-press needs the user's approval. */
    EXTRA_CONFIRM,

    /** The user is asked the first time in a task ("once", "always" or "no"). Default for new apps. */
    ASK_EVERY_TIME,

    /** The agent never opens or acts in it. */
    FORBIDDEN,
}

/**
 * The user's per-app levels. The user decides for every app; only Tapir itself
 * ([PilotConfig.ownPackageName]) is always forbidden. Financial ([isFinancial]) and sensitive
 * system apps ([isSensitive]) start forbidden until the user chooses a level for them.
 *
 * The home launcher should answer [AppLevel.ALLOWED], or every task that passes the home screen
 * asks about it.
 */
interface AppPolicy {
    /** The level the user chose, or null if they never decided. */
    suspend fun level(packageName: String): AppLevel?

    /** Remembers the user's choice (from an "always" answer). */
    suspend fun setLevel(packageName: String, level: AppLevel)

    /** Banking, payment, brokerage and similar apps: forbidden until the user decides otherwise. */
    suspend fun isFinancial(packageName: String): Boolean

    /**
     * System settings, package installers, app stores, the permission controller, device-admin
     * and similar system apps: forbidden until the user decides otherwise (their choice wins).
     */
    suspend fun isSensitive(packageName: String): Boolean
}

/** An app as shown to the user. */
data class AppRef(val packageName: String, val label: String)
