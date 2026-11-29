package app.tapir.agent.settings

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The accessibility disclosure for direct control (Google Play's rule for apps that use the
 * AccessibilityService and are not accessibility tools): what the service accesses and where it
 * goes, then "Agree" or "Don't agree". Asked when the user chooses direct control, before Tapir
 * sends them to Accessibility settings, and at the next attempt to use direct control when an
 * existing install had it on before this disclosure existed. Until it is agreed to no direct
 * session starts (the core's direct backend needs it, [agreed]).
 *
 * Only "Agree" records anything. "Don't agree", Back or a tap outside leave everything as it was
 * (the way of working too) and the disclosure is asked again next time. Main thread.
 */
internal class AccessibilityConsent(private val store: FlagStore) {
    /** What the user was doing when the disclosure was asked for; done once they agree. */
    enum class Then {
        /** They chose direct control (the picker, or a suggestion they accepted). */
        USE_DIRECT_CONTROL,

        /** They tapped "Open accessibility settings". */
        OPEN_ACCESSIBILITY_SETTINGS,

        /** Direct control is already chosen; nothing follows by itself. */
        NOTHING,
    }

    private val _agreed = MutableStateFlow(store.read() == true)
    val agreed: StateFlow<Boolean> = _agreed.asStateFlow()

    private val _asking = MutableStateFlow<Then?>(null)

    /** Non-null while the disclosure is to be shown. */
    val asking: StateFlow<Then?> = _asking.asStateFlow()

    /** True when [then] may happen now; otherwise the disclosure is asked for and false returned. */
    fun request(then: Then): Boolean {
        if (_agreed.value) return true
        _asking.value = then
        return false
    }

    /** "Agree": stored for good; returns what the user was doing, to be done now. */
    fun agree(): Then? {
        val then = _asking.value
        if (!_agreed.value) store.write(true)
        _agreed.value = true
        _asking.value = null
        return then
    }

    /** "Don't agree", Back or outside: nothing is recorded or changed. */
    fun decline() {
        _asking.value = null
    }

    companion object {
        const val KEY = "accessibility_disclosure_agreed"
    }
}
