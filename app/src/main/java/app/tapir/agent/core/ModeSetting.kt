package app.tapir.agent.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Where the chosen way of working is kept (SharedPreferences in the app). */
internal interface ModeStore {
    /** The stored name, or null if nothing was ever chosen. */
    fun read(): String?
    fun write(name: String)
}

/**
 * The user's choice of how Tapir works. Defaults to [AgentMode.VIRTUAL_SCREEN]; an unknown stored
 * value (e.g. from a newer build) also reads as the default, without overwriting it.
 *
 * Only [userSelected] changes it, and only code that runs because the user picked a mode (the
 * picker, or a suggestion the user accepted) may call it. Nothing in the core does.
 */
internal class ModeSetting(private val store: ModeStore) {
    private val _mode = MutableStateFlow(parse(store.read()))
    val mode: StateFlow<AgentMode> = _mode.asStateFlow()

    /** Returns true if the mode changed. */
    fun userSelected(mode: AgentMode): Boolean {
        if (_mode.value == mode) return false
        store.write(mode.name)
        _mode.value = mode
        return true
    }

    private fun parse(name: String?): AgentMode =
        AgentMode.entries.firstOrNull { it.name == name } ?: AgentMode.VIRTUAL_SCREEN
}
