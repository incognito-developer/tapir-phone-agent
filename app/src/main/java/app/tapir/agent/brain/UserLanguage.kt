package app.tapir.agent.brain

import java.util.Locale

/** The language the model writes for the user in ([app.tapir.agent.pilot.Pilot]'s language). Pure. */
internal object UserLanguage {
    /**
     * [locale] (the app's current locale: the language Tapir's own UI is shown in, which is the
     * phone's unless a per-app language is set) as an English name with its region, e.g.
     * "Korean (South Korea)"; null when there is no language to name, and the model then follows
     * the language of the request.
     */
    fun name(locale: Locale?): String? {
        if (locale == null || locale.language.isEmpty()) return null
        return locale.getDisplayName(Locale.ENGLISH).trim().takeIf { it.isNotEmpty() }
    }
}
