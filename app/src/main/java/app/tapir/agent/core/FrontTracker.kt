package app.tapir.agent.core

/**
 * Whether one of Tapir's screens is in front, from the activity lifecycle (started to stopped),
 * whatever brought it there: Tapir's button, a notification, Recents, the launcher. Pure
 * (unit-tested); TapirApp feeds it every activity's start and stop.
 *
 * - A stop for a re-creation (a configuration change the activity does not handle itself:
 *   [stopped] with `changingConfigurations`) is no change: the new instance's start that follows
 *   is absorbed. Rotation does not even get here (the chat handles orientation itself).
 * - Several of Tapir's activities may be started at once (one over another): in front while any is.
 * - Dialogs (Compose dialogs, system dialogs over Tapir) do not stop the activity: still in front.
 * - Multi-window: a started activity is visible, so it counts as in front.
 */
internal class FrontTracker {
    private var started = 0
    private var recreating = 0

    val inFront: Boolean get() = started > 0

    /** An activity started. Returns [inFront]. */
    fun started(): Boolean {
        if (recreating > 0) recreating-- else started++
        return inFront
    }

    /** An activity stopped; [changingConfigurations]: it is being re-created at once. Returns [inFront]. */
    fun stopped(changingConfigurations: Boolean): Boolean {
        if (started == 0) return false
        if (changingConfigurations) recreating++ else started--
        return inFront
    }
}
