package app.tapir.agent.lab.hand

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import app.tapir.agent.hand.IHandService

/**
 * Isolated-process service (its own uid, 99000+). Transaction 1 carries the hand's binder; the
 * service calls the hand with it and replies with what happened.
 */
class ProbeService : Service() {
    override fun onBind(intent: Intent?): IBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != PROBE) return super.onTransact(code, data, reply, flags)
            val hand = data.readStrongBinder()
            val outcome = try {
                val v = IHandService.Stub.asInterface(hand).protocolVersion
                "NOT REJECTED (got protocol $v)"
            } catch (e: SecurityException) {
                "rejected with SecurityException: ${e.message}"
            } catch (e: Exception) {
                "failed with $e"
            }
            reply?.writeString("probe uid=${Process.myUid()}: $outcome")
            return true
        }
    }

    companion object {
        const val PROBE = 1
    }
}
