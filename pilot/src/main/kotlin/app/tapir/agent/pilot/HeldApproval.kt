package app.tapir.agent.pilot

/**
 * An approval the user gave for an action that then did not run for a reason that has nothing to
 * do with the action itself (Tapir's panel still had the user's typing focus, so the device
 * answered [DeviceResult.UserInControl]). It is kept so the retry is not asked about again. Pure
 * (unit-tested); one per task ([TaskRunner]).
 *
 * Deliberately narrow. It answers only:
 * - the next screen action of the same task (any other screen action in between drops it),
 * - when that action is the same thing at the same place ([sameAs]) in the same app,
 * - and needs no approval for a reason the user was not asked about ([ConfirmCause]s a subset),
 * - within [MAX_AGE_MILLIS] of the approval, once.
 * If the user drove the screen meanwhile ([userDrove]: took it over, or direct control paused
 * for their touch), what is behind that place may have changed: it is dropped and asked again.
 */
internal class HeldApproval {
    private class Held(val action: Action.Screen, val app: String?, val causes: Set<ConfirmCause>, val at: Long)

    private var held: Held? = null

    val holding: Boolean get() = held != null

    /** [action] was approved for [causes] in [app] but not run because the user had the panel. */
    fun keep(action: Action.Screen, app: String?, causes: Set<ConfirmCause>, now: Long) {
        held = Held(action, app, causes, now)
    }

    /** The user drove the screen: whatever was approved may now point somewhere else. */
    fun userDrove() {
        held = null
    }

    /**
     * Called for every screen action about to be checked: true if [action] is the held one
     * (then it needs no new approval). Either way the held approval is used up.
     */
    fun take(action: Action.Screen, app: String?, causes: Set<ConfirmCause>, now: Long): Boolean {
        val h = held ?: return false
        held = null
        return h.app == app && h.action.sameAs(action) && h.causes.containsAll(causes) && now - h.at in 0..MAX_AGE_MILLIS
    }

    companion object {
        const val MAX_AGE_MILLIS = 120_000L
    }
}
