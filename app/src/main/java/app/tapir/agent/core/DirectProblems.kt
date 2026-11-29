package app.tapir.agent.core

import app.tapir.agent.direct.core.DenyCategory
import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.core.Failure
import app.tapir.agent.direct.core.PauseReason
import app.tapir.agent.direct.core.Refusal

// Pure mapping of the direct module's typed outcomes onto what the agent and the chat explain.
// Exhaustive `when`s: a new Refusal or Failure in :direct fails the build here.

internal fun problemFor(refusal: Refusal): ActionProblem = when (refusal) {
    Refusal.NoSession -> ActionProblem.ScreenGone
    Refusal.SessionAlreadyOpen -> ActionProblem.SessionConflict
    Refusal.ServiceNotConnected -> ActionProblem.ServiceNotRunning
    Refusal.ScreenOff -> ActionProblem.ScreenOff
    Refusal.Locked -> ActionProblem.Locked
    is Refusal.SessionPaused -> when (refusal.reason) {
        PauseReason.SCREEN_OFF -> ActionProblem.ScreenOff
        PauseReason.KEYGUARD -> ActionProblem.Locked
        else -> ActionProblem.Paused(pauseCauseFor(refusal.reason))
    }
    Refusal.OverlayNotShown -> ActionProblem.OverlayNotShown
    is Refusal.DeniedWindow -> ActionProblem.ProtectedScreen(areaFor(refusal.category), refusal.packageName, refusal.coverable)
    Refusal.UnknownWindow -> ActionProblem.UnknownScreen
    is Refusal.DeniedPackage -> ActionProblem.ProtectedApp(areaFor(refusal.category))
    is Refusal.TargetDenied -> ActionProblem.ProtectedTarget(areaFor(refusal.category))
    Refusal.NoWindowAtPoint -> ActionProblem.NothingThere
    Refusal.PanelHasInputFocus -> ActionProblem.WaitingForYourTyping
    Refusal.OutOfBounds -> ActionProblem.OffScreen
    Refusal.StaleSnapshot -> ActionProblem.ScreenChanged
    is Refusal.NoSuchElement -> ActionProblem.NoSuchElement
    Refusal.ElementChanged -> ActionProblem.ElementChanged
    Refusal.NoFocusedField -> ActionProblem.NoFocusedField
    Refusal.NotEditable -> ActionProblem.NotEditable
    Refusal.FieldRejectedText -> ActionProblem.FieldRejectedText
    Refusal.PasswordInsertUnsupported -> ActionProblem.PasswordInsertUnsupported
    Refusal.ActionUnsupported -> ActionProblem.ActionUnsupported
}

internal fun problemFor(failure: Failure): ActionProblem = when (failure) {
    Failure.INVALID_ARGUMENT -> ActionProblem.InvalidRequest
    Failure.GESTURE_REJECTED -> ActionProblem.GestureRejected
    Failure.NODE_ACTION_FAILED, Failure.GLOBAL_ACTION_FAILED -> ActionProblem.ActionFailed
    Failure.APP_NOT_FOUND -> ActionProblem.NotLaunchable
    Failure.LAUNCH_FAILED -> ActionProblem.LaunchFailed
    Failure.CAPTURE_FAILED -> ActionProblem.CaptureFailed
    Failure.CAPTURE_SECURE_CONTENT -> ActionProblem.SecureContent
    Failure.OVERLAY_FAILED -> ActionProblem.OverlayNotShown
    Failure.INTERNAL -> ActionProblem.Failed
}

internal fun pauseCauseFor(reason: PauseReason): PauseCause = when (reason) {
    PauseReason.USER_TOUCH -> PauseCause.YOUR_TOUCH
    PauseReason.OTHER_INPUT -> PauseCause.OTHER_INPUT
    PauseReason.GESTURE_INTERRUPTED -> PauseCause.INTERRUPTED
    PauseReason.SCREEN_OFF -> PauseCause.SCREEN_OFF
    PauseReason.KEYGUARD -> PauseCause.LOCKED
    PauseReason.SERVICE_INTERRUPTED -> PauseCause.SERVICE_INTERRUPTED
    PauseReason.REQUESTED -> PauseCause.REQUESTED
}

internal fun areaFor(category: DenyCategory): ProtectedArea = when (category) {
    DenyCategory.PERMISSIONS -> ProtectedArea.PERMISSIONS
    DenyCategory.PACKAGE_INSTALLER -> ProtectedArea.INSTALLER
    DenyCategory.APP_STORE -> ProtectedArea.APP_STORE
    DenyCategory.SETTINGS -> ProtectedArea.SETTINGS
    DenyCategory.ACCESSIBILITY -> ProtectedArea.ACCESSIBILITY
    DenyCategory.SECURITY -> ProtectedArea.SECURITY
    DenyCategory.DEVICE_ADMIN -> ProtectedArea.DEVICE_ADMIN
    DenyCategory.ACCOUNTS_CREDENTIALS -> ProtectedArea.ACCOUNTS
    DenyCategory.SYSTEM_UI -> ProtectedArea.SYSTEM_UI
    DenyCategory.SYSTEM_DIALOG -> ProtectedArea.SYSTEM_DIALOG
    DenyCategory.TAPIR_OWN -> ProtectedArea.TAPIR
    DenyCategory.SENSITIVE_HANDLER -> ProtectedArea.SENSITIVE
    DenyCategory.HOST_EXTRA -> ProtectedArea.EXCLUDED
}

/** Any direct result as an [ActionResult], transforming the value with [value]. */
internal inline fun <T, R> DirectResult<T>.toAction(value: (T) -> R): ActionResult<R> = when (this) {
    is DirectResult.Ok -> ActionResult.Done(value(this.value))
    is DirectResult.Refused -> ActionResult.NotDone(problemFor(refusal))
    is DirectResult.Failed -> ActionResult.NotDone(problemFor(failure))
}

internal fun DirectResult<*>.toUnitAction(): ActionResult<Unit> = toAction { }

/** For logs: the kind of outcome, never content. */
internal fun DirectResult<*>.shape(): String = when (this) {
    is DirectResult.Ok -> "ok"
    is DirectResult.Refused -> "refused(${refusal.javaClass.simpleName})"
    is DirectResult.Failed -> "failed($failure)"
}
