package app.tapir.agent.hand.client

import android.content.Context
import android.os.SystemClock
import kotlin.math.abs

/**
 * Remembers (in app-private SharedPreferences) the ids of virtual displays created through the
 * hand that have not been released cleanly. If a hand dies (e.g. with adbd), the window manager
 * may keep that display's tasks around; the next hand removes them via removeStrandedTasks.
 * Display ids restart after a reboot, so the ledger is dropped when the boot time changes.
 */
internal class DisplayLedger(context: Context) {
    private val prefs = context.getSharedPreferences("tapir_hand_displays", Context.MODE_PRIVATE)

    private fun bootWallMillis() = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    @Synchronized
    fun ids(): Set<Int> {
        val boot = prefs.getLong(KEY_BOOT, 0L)
        if (abs(boot - bootWallMillis()) > BOOT_TOLERANCE_MILLIS) {
            prefs.edit().clear().putLong(KEY_BOOT, bootWallMillis()).commit()
            return emptySet()
        }
        return prefs.getStringSet(KEY_IDS, emptySet()).orEmpty().mapNotNull { it.toIntOrNull() }.toSet()
    }

    @Synchronized
    fun add(id: Int) = write(ids() + id)

    @Synchronized
    fun remove(ids: Collection<Int>) = write(ids() - ids.toSet())

    private fun write(ids: Set<Int>) {
        prefs.edit()
            .putLong(KEY_BOOT, bootWallMillis())
            .putStringSet(KEY_IDS, ids.map { it.toString() }.toSet())
            .commit()
    }

    private companion object {
        const val KEY_BOOT = "boot"
        const val KEY_IDS = "ids"
        const val BOOT_TOLERANCE_MILLIS = 60_000L
    }
}
