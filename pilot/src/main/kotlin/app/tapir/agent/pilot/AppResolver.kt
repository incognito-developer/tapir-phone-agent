package app.tapir.agent.pilot

/** Finds the launchable app the model named (a label as shown under the icon, or a package). */
internal object AppResolver {
    sealed interface Result {
        data class Found(val app: LaunchableApp) : Result

        /** [problem]: an English sentence for the model; [several]: more than one app matched (else none did). */
        data class Problem(val problem: String, val several: Boolean = false) : Result
    }

    private const val MAX_LISTED = 5

    fun resolve(query: String, apps: List<LaunchableApp>): Result {
        val q = query.trim()
        apps.firstOrNull { it.packageName.equals(q, ignoreCase = true) }?.let { return Result.Found(it) }
        val exact = apps.filter { it.label.trim().equals(q, ignoreCase = true) }
        if (exact.size == 1) return Result.Found(exact.single())
        val candidates = exact.ifEmpty {
            if (q.length < 2) emptyList()
            else apps.filter { it.label.contains(q, ignoreCase = true) || (it.label.length >= 2 && q.contains(it.label, ignoreCase = true)) }
        }
        return when (candidates.size) {
            0 -> Result.Problem("No installed app matches \"$q\".")
            1 -> Result.Found(candidates.single())
            else -> Result.Problem(
                "Several apps match \"$q\": " +
                    candidates.take(MAX_LISTED).joinToString { "${it.label} (${it.packageName})" } +
                    ". Use the exact name or the package.",
                several = true,
            )
        }
    }
}
