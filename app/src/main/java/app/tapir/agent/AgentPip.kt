package app.tapir.agent

import android.app.AppOpsManager
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.util.Rational
import app.tapir.agent.core.AgentActionReceiver
import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.CoreState
import app.tapir.agent.core.Driver
import app.tapir.agent.core.TapirCore
import app.tapir.agent.core.VirtualScreenSurface

/** Picture-in-picture helpers shared by the full agent screen, the PiP-only view and the host. */

/**
 * Whether Tapir can show a PiP window at all: the device supports it and the user has not turned
 * "Picture-in-picture" off for Tapir. Read-only; Tapir never changes that setting.
 */
internal fun pipAllowed(context: Context): Boolean {
    if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return false
    val ops = context.getSystemService(AppOpsManager::class.java) ?: return true
    val mode = ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_PICTURE_IN_PICTURE, context.applicationInfo.uid, context.packageName)
    return mode == AppOpsManager.MODE_ALLOWED || mode == AppOpsManager.MODE_DEFAULT
}

/** The running virtual-screen session, if any (direct control has no agent screen to show). */
internal fun TapirCore.virtualScreen(): CoreState.ScreenActive? =
    (state.value as? CoreState.ScreenActive)?.takeIf { it.mode == AgentMode.VIRTUAL_SCREEN }

/** The current entry decision for this device and moment. */
internal fun agentScreenEntryNow(context: Context): AgentScreenEntry {
    val app = TapirApp.from(context)
    return agentScreenEntry(
        sdkInt = android.os.Build.VERSION.SDK_INT,
        virtualScreenActive = app.core.virtualScreen() != null,
        view = app.views.view.value,
        pipAllowed = pipAllowed(context),
    )
}

/**
 * Width / height of the agent screen's frame for a virtual display of [width]x[height] as apps see
 * it now (landscape while an app holds it turned); a phone's portrait shape before it is known.
 * Pure (unit-tested).
 */
internal fun screenAspect(width: Int?, height: Int?): Float =
    if (width != null && height != null && width > 0 && height > 0) width.toFloat() / height else DEFAULT_SCREEN_ASPECT

internal const val DEFAULT_SCREEN_ASPECT = 9f / 19.5f

/** PiP accepts aspect ratios between 1:2.39 and 2.39:1. */
internal fun pipRatio(width: Int?, height: Int?): Rational {
    if (width == null || height == null || width <= 0 || height <= 0) return Rational(9, 19)
    val r = width.toFloat() / height
    return when {
        r < 0.42f -> Rational(42, 100)
        r > 2.39f -> Rational(239, 100)
        else -> Rational(width, height)
    }
}

/**
 * Take over (while the agent drives) and Stop, the actions on every agent-screen PiP window.
 * [takeOver]: where Take over goes (the chat's own PiP window expands through the chat).
 */
internal fun agentPipActions(context: Context, driver: Driver?, takeOver: PendingIntent? = null): List<RemoteAction> {
    if (driver == null) return emptyList()
    val actions = ArrayList<RemoteAction>()
    if (driver == Driver.AGENT) {
        val label = context.getString(R.string.action_take_over)
        actions += RemoteAction(
            Icon.createWithResource(context, R.drawable.ic_action_touch), label, label,
            takeOver ?: AgentScreenActivity.takeOverPendingIntent(context),
        )
    }
    val stop = context.getString(R.string.action_stop)
    actions += RemoteAction(Icon.createWithResource(context, R.drawable.ic_action_stop), stop, stop, AgentActionReceiver.stopIntent(context))
    return actions
}

/** Current params from the core alone (usable before anything is composed). */
internal fun agentPipParams(
    context: Context,
    core: TapirCore,
    autoEnter: Boolean,
    sourceRectHint: Rect? = null,
    takeOver: PendingIntent? = null,
): PictureInPictureParams {
    val active = core.virtualScreen()
    val size = (core.surface.value as? VirtualScreenSurface)?.screen?.size?.value
    return agentPipParams(context, active?.driver, size?.width, size?.height, autoEnter = autoEnter && active != null, sourceRectHint, takeOver)
}

internal fun agentPipParams(
    context: Context,
    driver: Driver?,
    width: Int?,
    height: Int?,
    autoEnter: Boolean,
    sourceRectHint: Rect? = null,
    takeOver: PendingIntent? = null,
): PictureInPictureParams {
    val b = PictureInPictureParams.Builder()
        .setAutoEnterEnabled(autoEnter)
        .setAspectRatio(pipRatio(width, height))
        .setActions(agentPipActions(context, driver, takeOver))
        // Live screen content, not video: cross-fade instead of stretching while resizing.
        .setSeamlessResizeEnabled(false)
    if (sourceRectHint != null) b.setSourceRectHint(sourceRectHint)
    return b.build()
}
