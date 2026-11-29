package app.tapir.agent.core

import android.content.Context
import androidx.annotation.StringRes
import app.tapir.agent.R

/** One sentence for each [ActionProblem], in the user's language. */
internal interface ProblemTexts {
    fun explain(problem: ActionProblem): String
}

/** The string for [problem]; its single argument, if any, is [argumentRes]. Pure (unit-tested). */
@StringRes
internal fun problemTextRes(problem: ActionProblem): Int = when (problem) {
    ActionProblem.NoScreen -> R.string.problem_no_screen
    ActionProblem.ScreenGone -> R.string.problem_screen_gone
    ActionProblem.UserInControl -> R.string.problem_user_in_control
    is ActionProblem.Paused -> R.string.problem_paused
    ActionProblem.ScreenOff -> R.string.problem_screen_off
    ActionProblem.Locked -> R.string.problem_locked
    ActionProblem.ServiceNotRunning -> R.string.problem_service_not_running
    ActionProblem.OverlayNotShown -> R.string.problem_overlay_not_shown
    ActionProblem.SessionConflict -> R.string.problem_session_conflict
    ActionProblem.WaitingForYourTyping -> R.string.problem_waiting_for_typing
    is ActionProblem.ProtectedScreen -> R.string.problem_protected_screen
    ActionProblem.UnknownScreen -> R.string.problem_unknown_screen
    is ActionProblem.ProtectedApp -> R.string.problem_protected_app
    is ActionProblem.ProtectedTarget -> R.string.problem_protected_target
    ActionProblem.NothingThere -> R.string.problem_nothing_there
    ActionProblem.OffScreen -> R.string.problem_off_screen
    ActionProblem.ScreenChanged -> R.string.problem_screen_changed
    ActionProblem.NoSuchElement -> R.string.problem_no_such_element
    ActionProblem.ElementChanged -> R.string.problem_element_changed
    ActionProblem.NoFocusedField -> R.string.problem_no_focused_field
    ActionProblem.NotEditable -> R.string.problem_not_editable
    ActionProblem.FieldRejectedText -> R.string.problem_field_rejected_text
    ActionProblem.PasswordInsertUnsupported -> R.string.problem_password_insert
    ActionProblem.ActionUnsupported -> R.string.problem_action_unsupported
    ActionProblem.TextNotTypeable -> R.string.problem_text_not_typeable
    ActionProblem.ScreenReadingBusy -> R.string.problem_screen_reading_busy
    ActionProblem.ScreenReadingUnavailable -> R.string.problem_screen_reading_unavailable
    ActionProblem.OwnApp -> R.string.problem_own_app
    ActionProblem.NotLaunchable -> R.string.problem_not_launchable
    is ActionProblem.LaunchRefused -> R.string.problem_launch_refused
    ActionProblem.LaunchFailed -> R.string.problem_launch_failed
    ActionProblem.SecureContent -> R.string.problem_secure_content
    ActionProblem.CaptureFailed -> R.string.problem_capture_failed
    ActionProblem.GestureRejected -> R.string.problem_gesture_rejected
    ActionProblem.ActionFailed -> R.string.problem_action_failed
    ActionProblem.InvalidRequest -> R.string.problem_invalid_request
    ActionProblem.NotAvailable -> R.string.problem_not_available
    ActionProblem.Failed -> R.string.problem_failed
}

/** The string filled into [problemTextRes]'s %1$s, or null if it takes none. */
@StringRes
internal fun argumentRes(problem: ActionProblem): Int? = when (problem) {
    is ActionProblem.Paused -> AgentNotification.pauseLabel(problem.cause)
    is ActionProblem.ProtectedScreen -> areaRes(problem.area)
    is ActionProblem.ProtectedApp -> areaRes(problem.area)
    is ActionProblem.ProtectedTarget -> areaRes(problem.area)
    else -> null
}

@StringRes
internal fun areaRes(area: ProtectedArea): Int = when (area) {
    ProtectedArea.PERMISSIONS -> R.string.area_permissions
    ProtectedArea.INSTALLER -> R.string.area_installer
    ProtectedArea.APP_STORE -> R.string.area_app_store
    ProtectedArea.SETTINGS -> R.string.area_settings
    ProtectedArea.ACCESSIBILITY -> R.string.area_accessibility
    ProtectedArea.SECURITY -> R.string.area_security
    ProtectedArea.DEVICE_ADMIN -> R.string.area_device_admin
    ProtectedArea.ACCOUNTS -> R.string.area_accounts
    ProtectedArea.SYSTEM_UI -> R.string.area_system_ui
    ProtectedArea.SYSTEM_DIALOG -> R.string.area_system_dialog
    ProtectedArea.TAPIR -> R.string.area_tapir
    ProtectedArea.SENSITIVE -> R.string.area_sensitive
    ProtectedArea.EXCLUDED -> R.string.area_excluded
}

internal class ResourceProblemTexts(context: Context) : ProblemTexts {
    private val c = context.applicationContext
    override fun explain(problem: ActionProblem): String {
        val arg = argumentRes(problem)
        return if (arg != null) c.getString(problemTextRes(problem), c.getString(arg)) else c.getString(problemTextRes(problem))
    }
}
