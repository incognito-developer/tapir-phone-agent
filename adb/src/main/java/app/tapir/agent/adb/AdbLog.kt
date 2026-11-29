package app.tapir.agent.adb

import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** One trace line. */
data class AdbLogEntry(val timeMillis: Long, val stage: AdbStage, val message: String)

/**
 * Process-wide [AdbTrace] that writes to logcat (tag `TapirAdb`) and replays recent entries to
 * collectors of [entries]. This is the default trace of [AdbClient] and the pairing service.
 * Entries never contain the pairing code or key material.
 */
object AdbLog : AdbTrace {
    const val TAG = "TapirAdb"

    private val flow = MutableSharedFlow<AdbLogEntry>(replay = 200, extraBufferCapacity = 200)

    val entries: SharedFlow<AdbLogEntry> = flow.asSharedFlow()

    override fun event(stage: AdbStage, message: String) {
        val line = "[$stage] $message"
        if (stage == AdbStage.ERROR) Log.w(TAG, line) else Log.i(TAG, line)
        flow.tryEmit(AdbLogEntry(System.currentTimeMillis(), stage, message))
    }
}

/** Sends every event to all of [traces]. */
internal class TeeTrace(private vararg val traces: AdbTrace) : AdbTrace {
    override fun event(stage: AdbStage, message: String) {
        for (t in traces) t.event(stage, message)
    }
}
