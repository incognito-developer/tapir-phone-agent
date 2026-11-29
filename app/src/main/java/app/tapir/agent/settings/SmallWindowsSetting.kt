package app.tapir.agent.settings

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One stored on/off value; null when never set. */
internal interface FlagStore {
    fun read(): Boolean?
    fun write(value: Boolean)
}

internal class MemoryFlagStore(var value: Boolean? = null) : FlagStore {
    override fun read() = value
    override fun write(value: Boolean) {
        this.value = value
    }
}

internal class PrefsFlagStore(context: Context, private val key: String) : FlagStore {
    private val prefs = context.applicationContext.getSharedPreferences("tapir_settings", Context.MODE_PRIVATE)
    override fun read(): Boolean? = if (prefs.contains(key)) prefs.getBoolean(key, false) else null
    override fun write(value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }
}

/**
 * "Work around small windows of forbidden apps" (direct control): on, a small passive window of
 * a Forbidden app (a wallet's handle on the home screen) is covered and never touched, and Tapir
 * keeps working; off, such a window stops it like any other window of a Forbidden app. The value
 * goes to the direct module through DirectConfig.coverSmallDeniedWindows, read at every screen
 * check (any thread). [DEFAULT_ON] until the user changes it.
 */
internal class SmallWindowsSetting(private val store: FlagStore) {
    private val _on = MutableStateFlow(store.read() ?: DEFAULT_ON)
    val on: StateFlow<Boolean> = _on.asStateFlow()

    fun set(on: Boolean) {
        if (_on.value == on) return
        store.write(on)
        _on.value = on
    }

    companion object {
        const val DEFAULT_ON = true
        const val KEY = "cover_small_forbidden_windows"
    }
}
