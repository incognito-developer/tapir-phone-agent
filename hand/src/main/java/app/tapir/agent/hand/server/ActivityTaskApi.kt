package app.tapir.agent.hand.server

import android.os.SystemClock
import android.util.Log

/**
 * Task queries/removal for one display (IActivityTaskManager, hidden; API 31+):
 *
 *  - ActivityTaskManager.getService()
 *  - getAllRootTaskInfosOnDisplay(int) -> List<RootTaskInfo{taskId, childTaskIds, childTaskNames}>
 *  - getAllRootTaskInfos()            (post-release verification)
 *  - removeTask(int taskId)            needs REMOVE_TASKS; the removal path on API 31+ (also what
 *                                      swiping a task away in Recents does)
 *  - removeRootTask(int)               only where a build has it (not on API 36 / One UI 8)
 */
internal object ActivityTaskApi {
    private const val TAG = HandMain.TAG

    private val iAtm by lazy { Reflect.clazz("android.app.IActivityTaskManager") }
    private val service: Any by lazy {
        val atm = Reflect.clazz("android.app.ActivityTaskManager")
        Reflect.invoke(Reflect.method(atm, "getService"), null)
            ?: throw HiddenApiException("ActivityTaskManager.getService", "returned null")
    }

    /** Root task ids and their child task ids currently on [displayId] (children first). */
    fun taskIdsOnDisplay(displayId: Int): List<Int> {
        val ids = LinkedHashSet<Int>()
        for (info in rootTasks(displayId)) {
            (Reflect.field(info, "childTaskIds") as IntArray?)?.forEach { ids += it }
            ids += Reflect.field(info, "taskId") as Int
        }
        return ids.toList()
    }

    private fun rootTasks(displayId: Int): List<Any> {
        val m = Reflect.method(iAtm, "getAllRootTaskInfosOnDisplay", Int::class.javaPrimitiveType!!)
        return (Reflect.invoke(m, service, displayId) as List<*>?).orEmpty().filterNotNull()
    }

    /**
     * True if any task on [displayId] contains an activity of [packageName]. Uses the flattened
     * component names the platform reports per root task (RootTaskInfo.childTaskNames) plus the
     * root's base/top activity. Fails closed (returns true) if the information cannot be read.
     */
    fun displayHasTaskOf(displayId: Int, packageName: String): Boolean = try {
        rootTasks(displayId).any { info ->
            val names = (Reflect.field(info, "childTaskNames") as Array<*>?).orEmpty().filterIsInstance<String>()
            val roots = listOf("baseActivity", "topActivity").mapNotNull {
                runCatching { (Reflect.field(info, it) as android.content.ComponentName?)?.packageName }.getOrNull()
            }
            roots.any { it == packageName } || names.any { it.startsWith("$packageName/") }
        }
    } catch (e: Exception) {
        Log.w(TAG, "cannot inspect tasks on display $displayId: $e")
        true
    }

    /**
     * Packages of the visible root tasks on [displayId] (top and base activity, plus the packages
     * named in childTaskNames). A root task whose visibility cannot be read counts as visible.
     * Throws if the task list cannot be read (callers fail closed).
     */
    fun visiblePackagesOnDisplay(displayId: Int): Set<String> {
        val out = LinkedHashSet<String>()
        for (info in rootTasks(displayId)) {
            val visible = runCatching { Reflect.field(info, "visible") as Boolean }
                .recoverCatching { Reflect.field(info, "isVisible") as Boolean }
                .getOrDefault(true)
            if (!visible) continue
            for (f in listOf("topActivity", "baseActivity")) {
                runCatching { (Reflect.field(info, f) as android.content.ComponentName?)?.packageName }.getOrNull()?.let { out += it }
            }
            (Reflect.field(info, "childTaskNames") as Array<*>?).orEmpty().filterIsInstance<String>()
                .forEach { out += it.substringBefore('/') }
        }
        return out
    }

    /**
     * Package of the top activity of the topmost visible root task on [displayId] (null when the
     * display holds no visible task). The platform lists root tasks top to bottom. Throws if the
     * task list cannot be read.
     */
    fun topPackageOnDisplay(displayId: Int): String? = TopTask.pick(
        rootTasks(displayId).map { info ->
            TopTask.Info(
                visible = runCatching { Reflect.field(info, "visible") as Boolean }
                    .recoverCatching { Reflect.field(info, "isVisible") as Boolean }
                    .getOrNull(),
                top = runCatching { (Reflect.field(info, "topActivity") as android.content.ComponentName?)?.packageName }.getOrNull(),
                base = runCatching { (Reflect.field(info, "baseActivity") as android.content.ComponentName?)?.packageName }.getOrNull(),
            )
        },
    )

    /**
     * IActivityTaskManager.removeRootTask(int), resolved once. Absent on API 36 / One UI 8 (and, as
     * far as known, on every API 31+ build: there `am stack remove <id>` itself calls removeTask
     * with the root task id). Used only on a build that has it, never as the normal path.
     */
    private val removeRootTask by lazy { Reflect.methodOrNull(iAtm, "removeRootTask", Int::class.javaPrimitiveType!!) }

    /** removeTask (like swiping from Recents, or `am stack remove` with a root task id). */
    private fun removeOne(taskId: Int, alsoRootTask: Boolean) {
        try {
            Reflect.invoke(Reflect.method(iAtm, "removeTask", Int::class.javaPrimitiveType!!), service, taskId)
        } catch (e: Exception) {
            Log.w(TAG, "removeTask($taskId) failed: $e")
        }
        val m = removeRootTask ?: return
        if (!alsoRootTask) return
        try {
            Reflect.invoke(m, service, taskId)
        } catch (e: Exception) {
            Log.w(TAG, "removeRootTask($taskId) failed: $e")
        }
    }

    /** Outcome of [removeAllTasksOnDisplay]; ids only, no task content. */
    data class Removal(
        val emptied: Boolean,
        /** Every task id seen on the display while removing (children and roots). */
        val taskIds: Set<Int>,
        val passes: Int,
        val millis: Long,
        /** Whether this build has removeRootTask (false: removeTask is the whole path). */
        val rootTaskCallAvailable: Boolean,
    ) {
        override fun toString() =
            "emptied=$emptied tasks=${taskIds.size} passes=$passes ms=$millis path=" +
                if (rootTaskCallAvailable) "removeTask+removeRootTask" else "removeTask"
    }

    /**
     * Removes every task on [displayId] and waits up to [timeoutMillis] until none is left.
     * The path is removeTask on every child and root task id, repeated every 250 ms while anything
     * is left (seen on One UI 8: removal of a task can lag; a later pass with the root id removes
     * what the first left). removeRootTask is added only where it exists.
     */
    fun removeAllTasksOnDisplay(displayId: Int, timeoutMillis: Long = 1_500): Removal {
        val t0 = SystemClock.uptimeMillis()
        val deadline = t0 + timeoutMillis
        val seen = LinkedHashSet<Int>()
        var attempt = 0
        var passes = 0
        val rootCall = removeRootTask != null
        fun result(emptied: Boolean) = Removal(emptied, seen, passes, SystemClock.uptimeMillis() - t0, rootCall)
        while (true) {
            val ids = try {
                taskIdsOnDisplay(displayId)
            } catch (e: Exception) {
                Log.w(TAG, "listing tasks on display $displayId failed: $e")
                return result(false)
            }
            seen += ids
            if (ids.isEmpty()) return result(true)
            if (SystemClock.uptimeMillis() > deadline) {
                Log.w(TAG, "tasks still on display $displayId after ${timeoutMillis} ms: $ids")
                return result(false)
            }
            if (attempt % 5 == 0) {
                ids.forEach { removeOne(it, alsoRootTask = attempt > 0) }
                passes++
            }
            attempt++
            Thread.sleep(50)
        }
    }

    /** [packageName]'s app tasks on [displayId] (see [PackageTasks.idsOf]). Throws if they cannot be told apart. */
    fun packageTaskIds(displayId: Int, packageName: String): List<Int> = PackageTasks.idsOf(
        rootTasks(displayId).map { info ->
            PackageTasks.Root(
                taskId = Reflect.field(info, "taskId") as Int,
                childIds = runCatching { Reflect.field(info, "childTaskIds") as IntArray? }.getOrNull(),
                childNames = runCatching { (Reflect.field(info, "childTaskNames") as Array<*>?)?.map { it as String } }.getOrNull(),
                activityType = runCatching { Reflect.field(info, "topActivityType") as Int }
                    .recoverCatching { Reflect.invoke(Reflect.method(info.javaClass, "getActivityType"), info) as Int }
                    .getOrNull(),
            )
        },
        packageName,
    )

    /** Outcome of [removePackageTasksOnDisplay]; ids and counts only. */
    data class PackageRemoval(val gone: Boolean, val removed: Int, val passes: Int, val millis: Long) {
        override fun toString() = "gone=$gone tasks=$removed passes=$passes ms=$millis"
    }

    /**
     * Removes [packageName]'s app tasks on [displayId] with removeTask, the call behind swiping a
     * task away in Recents (the app's process and background work are left alone; nothing is
     * force-stopped), and waits up to [timeoutMillis] until none is left, repeating the removal
     * every 250 ms for what is still there. Throws if the tasks cannot be read or told apart.
     */
    fun removePackageTasksOnDisplay(displayId: Int, packageName: String, timeoutMillis: Long = 1_500): PackageRemoval {
        val t0 = SystemClock.uptimeMillis()
        val deadline = t0 + timeoutMillis
        val seen = LinkedHashSet<Int>()
        var attempt = 0
        var passes = 0
        while (true) {
            val ids = packageTaskIds(displayId, packageName)
            seen += ids
            if (ids.isEmpty()) return PackageRemoval(true, seen.size, passes, SystemClock.uptimeMillis() - t0)
            if (SystemClock.uptimeMillis() > deadline) {
                Log.w(TAG, "${ids.size} task(s) still on display $displayId after $timeoutMillis ms")
                return PackageRemoval(false, seen.size, passes, SystemClock.uptimeMillis() - t0)
            }
            if (attempt % 5 == 0) {
                ids.forEach { removeOne(it, alsoRootTask = false) }
                passes++
            }
            attempt++
            Thread.sleep(50)
        }
    }

    /**
     * Which of [taskIds] still exist on any display (getAllRootTaskInfos), or null if that cannot be
     * read. Used after a display is released to verify that none of its tasks survived it.
     */
    fun surviving(taskIds: Collection<Int>): List<Int>? {
        if (taskIds.isEmpty()) return emptyList()
        return try {
            val m = Reflect.method(iAtm, "getAllRootTaskInfos")
            val present = HashSet<Int>()
            for (info in (Reflect.invoke(m, service) as List<*>?).orEmpty().filterNotNull()) {
                (Reflect.field(info, "childTaskIds") as IntArray?)?.forEach { present += it }
                present += Reflect.field(info, "taskId") as Int
            }
            taskIds.filter { it in present }
        } catch (e: Exception) {
            Log.w(TAG, "cannot list root tasks: $e")
            null
        }
    }
}
