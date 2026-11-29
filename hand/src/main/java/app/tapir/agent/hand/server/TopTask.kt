package app.tapir.agent.hand.server

/** Picks the app in front from a display's root tasks (pure; see ActivityTaskApi.topPackageOnDisplay). */
internal object TopTask {
    /** One root task as read from the platform; null fields could not be read. */
    data class Info(val visible: Boolean?, val top: String?, val base: String?)

    /**
     * [tasks] are top to bottom. The first task that is visible (or whose visibility cannot be
     * read) and names a package wins: its top activity, else its base activity.
     */
    fun pick(tasks: List<Info>): String? = tasks.asSequence()
        .filter { it.visible != false }
        .mapNotNull { (it.top ?: it.base)?.takeIf { pkg -> pkg.isNotBlank() } }
        .firstOrNull()
}
