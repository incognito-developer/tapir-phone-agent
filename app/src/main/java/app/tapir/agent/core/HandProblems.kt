package app.tapir.agent.core

import app.tapir.agent.hand.client.HandError
import app.tapir.agent.hand.elements.DenyCategory as HandDenyCategory

/**
 * What a failed virtual-screen call means for the agent, by the hand's typed errors (no message
 * matching; a denial's category is the one structured field the hand puts in its message, and
 * HandError.ScreenDenied parses it). Plain IllegalArgumentExceptions are VirtualScreen's own
 * argument checks, done before anything is sent. Exhaustive: a new HandError fails the build.
 */
internal fun problemForHandFailure(e: Throwable): ActionProblem = when (val h = e as? HandError) {
    is HandError.ScreenReleased, is HandError.HandNotAlive, is HandError.UnknownDisplay -> ActionProblem.ScreenGone
    is HandError.LaunchRefused -> ActionProblem.LaunchRefused(h.visibleOnMain)
    is HandError.PackageNotLaunchable -> ActionProblem.NotLaunchable
    is HandError.UnsupportedText -> ActionProblem.TextNotTypeable
    is HandError.BadArgument -> ActionProblem.InvalidRequest
    // Screen reading and element operations. A denied window is explained like direct control's
    // (same protected areas); it is never worked around or retried another way.
    is HandError.ScreenDenied -> problemForDenial(h.category, h.packageName)
    // Read again: the reading is not the latest, or the screen was acted on since.
    is HandError.StaleReading -> ActionProblem.ScreenChanged
    // Read again: the element is no longer where the reading saw it.
    is HandError.ElementChanged -> ActionProblem.ElementChanged
    is HandError.NoSuchElement -> ActionProblem.NoSuchElement
    is HandError.NoFocusedField -> ActionProblem.NoFocusedField
    is HandError.FieldRejectedText -> ActionProblem.FieldRejectedText
    is HandError.UiAutomationBusy -> ActionProblem.ScreenReadingBusy
    is HandError.UiAutomationUnavailable -> ActionProblem.ScreenReadingUnavailable
    is HandError.CallerNotAllowed, is HandError.PlatformFailure, is HandError.DisplayCreationFailed,
    is HandError.Unknown -> ActionProblem.Failed
    null -> if (e is IllegalArgumentException) ActionProblem.InvalidRequest else ActionProblem.Failed
}

/**
 * [category]: a hand DenyCategory name, or "UNKNOWN_WINDOW" for a window whose app cannot be
 * told. Anything unrecognised fails closed as an unknown screen. [packageName]: the denied
 * window's package, when the hand named it.
 */
internal fun problemForDenial(category: String?, packageName: String? = null): ActionProblem {
    val c = HandDenyCategory.entries.firstOrNull { it.name == category } ?: return ActionProblem.UnknownScreen
    return ActionProblem.ProtectedScreen(areaForHand(c), packageName)
}

/** The hand's deny categories on the same areas as direct control's ([areaFor]). */
internal fun areaForHand(category: HandDenyCategory): ProtectedArea = when (category) {
    HandDenyCategory.PERMISSIONS -> ProtectedArea.PERMISSIONS
    HandDenyCategory.PACKAGE_INSTALLER -> ProtectedArea.INSTALLER
    HandDenyCategory.APP_STORE -> ProtectedArea.APP_STORE
    HandDenyCategory.SETTINGS -> ProtectedArea.SETTINGS
    HandDenyCategory.ACCESSIBILITY -> ProtectedArea.ACCESSIBILITY
    HandDenyCategory.SECURITY -> ProtectedArea.SECURITY
    HandDenyCategory.DEVICE_ADMIN -> ProtectedArea.DEVICE_ADMIN
    HandDenyCategory.ACCOUNTS_CREDENTIALS -> ProtectedArea.ACCOUNTS
    HandDenyCategory.SYSTEM_UI -> ProtectedArea.SYSTEM_UI
    HandDenyCategory.SYSTEM_DIALOG -> ProtectedArea.SYSTEM_DIALOG
    HandDenyCategory.TAPIR_OWN -> ProtectedArea.TAPIR
    HandDenyCategory.SENSITIVE_HANDLER -> ProtectedArea.SENSITIVE
}
