package app.tapir.agent.hand

/**
 * Name of the `:hand` module: the shell-privileged helper process ("hand") that the app starts
 * through `app_process` over its ADB connection. The hand creates the background virtual
 * display and injects input, and talks to the app over the AIDL interface [IHandService].
 */
internal object HandModule {
    const val NAME: String = "hand"
}
