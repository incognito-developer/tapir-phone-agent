package app.tapir.agent.hand.server

/**
 * Which tasks of one package may be removed from a display (pure; see
 * ActivityTaskApi.removePackageTasksOnDisplay). A root task lists its leaf tasks as parallel
 * arrays of ids and flattened component names; a leaf root task lists itself.
 */
internal object PackageTasks {
    /** ActivityTaskManager / WindowConfiguration.ACTIVITY_TYPE_STANDARD: ordinary app tasks. */
    const val ACTIVITY_TYPE_STANDARD = 1

    /** One root task as read from the platform; null fields could not be read. */
    data class Root(
        val taskId: Int,
        val childIds: IntArray?,
        val childNames: List<String>?,
        /** TaskInfo.topActivityType; null if it cannot be read. */
        val activityType: Int?,
    )

    /** The package's tasks could not be told apart from others; nothing is removed. */
    class Unreadable(message: String) : Exception(message)

    /**
     * Leaf task ids whose component belongs to exactly [packageName] (a "pkg/" prefix), in root
     * tasks of the standard activity type only (never home, recents, assistant or dream tasks).
     * A root task whose type cannot be read counts as standard; one whose children cannot be
     * paired with their names fails the whole answer ([Unreadable]): removing by guess could
     * close another app.
     */
    fun idsOf(roots: List<Root>, packageName: String): List<Int> {
        require(packageName.isNotBlank()) { "blank package" }
        val prefix = "$packageName/"
        val out = LinkedHashSet<Int>()
        for (r in roots) {
            if (r.activityType != null && r.activityType != ACTIVITY_TYPE_STANDARD) continue
            val ids = r.childIds ?: throw Unreadable("task ${r.taskId}: no child ids")
            val names = r.childNames ?: throw Unreadable("task ${r.taskId}: no child names")
            if (ids.size != names.size) throw Unreadable("task ${r.taskId}: ${ids.size} ids, ${names.size} names")
            for (i in ids.indices) if (names[i].startsWith(prefix)) out += ids[i]
        }
        return out.toList()
    }
}
