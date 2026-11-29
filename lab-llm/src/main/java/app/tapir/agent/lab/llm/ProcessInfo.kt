package app.tapir.agent.lab.llm

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.time.Instant

/**
 * Read-only facts about this process for the survival test: when it started, how many times
 * the lab's process has started, its current importance and oom_score_adj, and why the previous
 * process ended. No permission is needed for any of it (own process, own package).
 */
object ProcessInfo {
    private const val PREFS = "lab_process"

    /** Called once per process start (LabApp.onCreate): counts starts. Local only. */
    fun recordStart(ctx: Context) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.edit().putInt("starts", p.getInt("starts", 0) + 1).apply()
    }

    fun startWallMillis(): Long = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())

    fun uptimeMillis(): Long = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()

    /** pid, process start, start counter, and whether the process changed since the previous call. */
    fun checkpoint(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pid = Process.myPid()
        val start = startWallMillis()
        val lastPid = p.getInt("checkPid", -1)
        val lastStart = p.getLong("checkStart", -1)
        // Start times are derived from two clocks; allow a little jitter.
        val restarted = when {
            lastPid == -1 -> "first check"
            lastPid != pid || kotlin.math.abs(lastStart - start) > 2_000 -> "YES"
            else -> "no"
        }
        p.edit().putInt("checkPid", pid).putLong("checkStart", start).apply()
        return "pid=$pid started=${Instant.ofEpochMilli(start)} up=${duration(uptimeMillis())} starts=${p.getInt("starts", 0)} restarted-since-last-check=$restarted"
    }

    /** Importance as Android sees this process now, and the kernel's oom_score_adj. */
    fun importance(): String {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        val adj = runCatching { File("/proc/self/oom_score_adj").readText().trim() }.getOrDefault("?")
        return "importance=${info.importance} (${importanceName(info.importance)}) oom_score_adj=$adj trim=${info.lastTrimLevel}"
    }

    /** The most recent exit of an earlier process of this app (reason, when, its importance and memory). */
    fun lastExit(ctx: Context): String {
        val am = ctx.getSystemService(ActivityManager::class.java) ?: return "last exit: ?"
        val e = runCatching { am.getHistoricalProcessExitReasons(null, 0, 1).firstOrNull() }.getOrNull() ?: return "last exit: none recorded"
        return "last exit: ${reasonName(e.reason)} at ${Instant.ofEpochMilli(e.timestamp)} pid=${e.pid} importance=${e.importance} " +
            "pss=${LabController.size(e.pss * 1024)} rss=${LabController.size(e.rss * 1024)}"
    }

    fun duration(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "${s / 3600}h${(s % 3600) / 60}m" else if (s >= 60) "${s / 60}m${s % 60}s" else "${s}s"
    }

    private fun importanceName(i: Int): String = when {
        i <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> "foreground"
        i <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> "foreground service"
        i <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> "visible"
        i <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE -> "perceptible"
        i <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE -> "service"
        i <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED -> "cached"
        else -> "gone"
    }

    private fun reasonName(r: Int): String = when (r) {
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY (lmkd)"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "PACKAGE_UPDATED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        else -> "reason $r"
    }
}
