package app.tapir.agent.pilot

/**
 * The level that applies to an app: Tapir itself first, then the user's choice, then the
 * defaults (sensitive and financial apps start forbidden, every other app "ask first").
 */
internal class AppGate(private val policy: AppPolicy, private val ownPackageName: String) {

    suspend fun levelOf(packageName: String): AppLevel = when {
        // The one hard block: an agent operating Tapir's own screens could approve its own
        // confirmations or change its own permissions. Every other app follows the user's level.
        packageName == ownPackageName -> AppLevel.FORBIDDEN
        else -> policy.level(packageName)
            ?: if (policy.isFinancial(packageName) || policy.isSensitive(packageName)) AppLevel.FORBIDDEN else AppLevel.ASK_EVERY_TIME
    }
}
