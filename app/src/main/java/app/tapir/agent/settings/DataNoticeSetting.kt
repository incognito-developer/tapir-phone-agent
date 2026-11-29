package app.tapir.agent.settings

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The first-run notice (what is sent to the AI service): shown until the user taps its
 * "Agree and start" button, which is the only thing that records it. Leaving the app, Back or
 * Home records nothing, so it is there again next time. Asked once; never again after that (no
 * version is kept). Installs from before this notice existed have no value and see it once.
 *
 * Until it is accepted no new task starts and no request goes to an AI service
 * ([mayStartTask]); a task already in flight (impossible after an update, which restarts the
 * process, but kept safe) is neither stopped nor blocked from its own replies.
 */
internal class DataNoticeSetting(private val store: FlagStore) {
    private val _accepted = MutableStateFlow(store.read() == true)
    val accepted: StateFlow<Boolean> = _accepted.asStateFlow()

    /** The notice's button. */
    fun accept() {
        if (_accepted.value) return
        store.write(true)
        _accepted.value = true
    }

    companion object {
        const val KEY = "data_notice_accepted"

        /** A new task may start (or an interrupted one be continued) only once the notice is accepted. */
        fun mayStartTask(accepted: Boolean, taskInFlight: Boolean): Boolean = accepted || taskInFlight
    }
}
