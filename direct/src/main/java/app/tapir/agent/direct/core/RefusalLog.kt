package app.tapir.agent.direct.core

/**
 * Log lines for the deny refusals ([Refusal.DeniedWindow], [Refusal.TargetDenied],
 * [Refusal.DeniedPackage]): the package, the category and the shapes of that package's windows
 * (kind, layer, bounds, active/focused). Package names only; never titles or screen text. Pure.
 */
object RefusalLog {
    /** The line for [refusal] answered at [where] (e.g. "screen READ"); null for any other answer. */
    fun line(where: String, refusal: Refusal?, windows: List<WindowFacts>): String? {
        val (kind, pkg, category) = when (refusal) {
            is Refusal.DeniedWindow -> Triple("DeniedWindow", refusal.packageName, refusal.category)
            is Refusal.TargetDenied -> Triple("TargetDenied", refusal.packageName, refusal.category)
            is Refusal.DeniedPackage -> Triple("DeniedPackage", refusal.packageName, refusal.category)
            else -> return null
        }
        val shapes = windows.filter { it.packageName == pkg }.sortedByDescending { it.layer }.map(::shape)
        val small = if (refusal is Refusal.DeniedWindow) " small=${refusal.coverable}" else ""
        val tail = if (refusal is Refusal.DeniedPackage) "" else " windows=${if (shapes.isEmpty()) "none" else shapes.joinToString("; ")}"
        return "refused $where: $kind package=$pkg category=$category$small$tail"
    }

    /**
     * The line for small windows of denied packages that an allowed check covered (see
     * [SmallWindows]); null when none. Package names and window shapes only.
     */
    fun coveredLine(where: String, covered: List<WindowFacts>): String? {
        if (covered.isEmpty()) return null
        val parts = covered.sortedByDescending { it.layer }.joinToString("; ") { "package=${it.packageName} ${shape(it)}" }
        return "covered $where: $parts"
    }

    fun shape(w: WindowFacts): String =
        "#${w.id} ${w.kind} layer=${w.layer} bounds=${w.bounds} active=${w.active} focused=${w.focused}"

    /**
     * Drops a line identical to the one before it, so a repeated check (a retry, the next step on
     * the same screen) logs once. [clear] after an allowed answer, so the next refusal logs again.
     */
    class Limiter {
        private var last: String? = null

        @Synchronized
        fun take(line: String): String? = if (line == last) null else line.also { last = it }

        @Synchronized
        fun clear() {
            last = null
        }
    }
}
