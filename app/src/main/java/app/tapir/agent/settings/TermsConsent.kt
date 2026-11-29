package app.tapir.agent.settings

import android.annotation.SuppressLint
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One stored whole number (null: never written). */
internal interface VersionStore {
    fun read(): Int?
    fun write(value: Int)
}

internal class MemoryVersionStore(var value: Int? = null) : VersionStore {
    override fun read() = value
    override fun write(value: Int) {
        this.value = value
    }
}

/** App-private preferences, the same file as the other settings (excluded from backup and device transfer). */
internal class PrefsVersionStore(context: Context, private val key: String) : VersionStore {
    private val prefs = context.applicationContext.getSharedPreferences("tapir_settings", Context.MODE_PRIVATE)
    override fun read(): Int? = if (prefs.contains(key)) prefs.getInt(key, 0) else null

    @SuppressLint("ApplySharedPref")
    override fun write(value: Int) {
        // At once: the agreement is formed by this tap, and the app may be closed right after it.
        prefs.edit().putInt(key, value).commit()
    }
}

/**
 * The user's agreement to the terms of use, asked for at the first launch and again at the
 * first launch of a version whose terms changed ([TERMS_VERSION] raised). It is the first thing
 * the app shows (before setup, the data notice and the chat). Only its agree button records it:
 * the version agreed to. Declining, Back or leaving records nothing, so it is asked again next
 * time; without it the app cannot be used: no task starts or continues (the chat checks
 * [accepted] before sending or continuing) and no AI service is contacted.
 *
 * The stored value is the version agreed to; never agreed (nothing stored) counts as 0.
 */
internal class TermsConsent(private val store: VersionStore, private val current: Int = TERMS_VERSION) {
    /** The version the user agreed to; 0: never. */
    val agreedVersion: Int get() = store.read()?.coerceAtLeast(0) ?: 0

    private val _accepted = MutableStateFlow(!needsConsent(agreedVersion, current))

    /** True once the user agreed to the terms of this version (or a later one). */
    val accepted: StateFlow<Boolean> = _accepted.asStateFlow()

    /** What the consent screen leads with: the first time, or because the terms changed. */
    val lead: Lead get() = leadFor(agreedVersion)

    /** The agree button: the current version is recorded. */
    fun accept() {
        if (agreedVersion < current) store.write(current)
        _accepted.value = true
    }

    enum class Lead { FIRST_TIME, CHANGED }

    companion object {
        /**
         * The version of the terms of use this build asks the user to agree to. Raise it only
         * when the text of the terms changes (then every user is asked again at the next launch);
         * an app update that leaves the terms as they are keeps it, and nobody is asked again.
         */
        const val TERMS_VERSION = 1

        const val KEY = "terms_agreed_version"

        /** The consent screen is due: what was agreed to ([agreed]; 0: never) is older than [current]. */
        fun needsConsent(agreed: Int, current: Int = TERMS_VERSION): Boolean = agreed < current

        fun leadFor(agreed: Int): Lead = if (agreed > 0) Lead.CHANGED else Lead.FIRST_TIME
    }
}
