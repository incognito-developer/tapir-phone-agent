package app.tapir.agent.direct.core

/** Parses Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES ("pkg/cls:pkg/.Cls:..."). Pure. */
object EnabledServices {
    fun contains(setting: String?, packageName: String, className: String): Boolean {
        if (setting.isNullOrBlank()) return false
        return setting.split(':').any { entry ->
            val slash = entry.indexOf('/')
            if (slash <= 0) return@any false
            val pkg = entry.substring(0, slash).trim()
            var cls = entry.substring(slash + 1).trim()
            if (cls.startsWith('.')) cls = pkg + cls
            pkg == packageName && cls == className
        }
    }
}
