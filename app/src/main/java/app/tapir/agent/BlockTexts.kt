package app.tapir.agent

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.tapir.agent.core.BlockReason

/** A string and its one argument (an app's name), before it is put into words. */
internal data class BlockLine(@param:StringRes val res: Int, val arg: String? = null)

/**
 * The one-line status for a blocked screen: the floating chat's capsule and panel, the ongoing
 * notification and the agent screen. Names the app (its label, else its package). Pure.
 */
internal fun statusLine(reason: BlockReason): BlockLine = when (reason) {
    is BlockReason.ForbiddenApp -> (reason.label ?: reason.packageName)?.let { BlockLine(R.string.blocked_forbidden_app, it) }
        ?: BlockLine(R.string.blocked_forbidden_any)
    BlockReason.UnknownWindow -> BlockLine(R.string.blocked_unknown_window)
    BlockReason.ProtectedScreen -> BlockLine(R.string.blocked_protected)
}

/** The chat's sentence for a blocked screen (said once per block). Pure. */
internal fun chatLine(reason: BlockReason): BlockLine = when (reason) {
    is BlockReason.ForbiddenApp -> (reason.label ?: reason.packageName)?.let { BlockLine(R.string.chat_blocked_forbidden_app, it) }
        ?: BlockLine(R.string.chat_blocked_forbidden_any)
    BlockReason.UnknownWindow -> BlockLine(R.string.chat_blocked_unknown_window)
    BlockReason.ProtectedScreen -> BlockLine(R.string.chat_blocked_protected)
}

/** Only a small window blocks, and the option that would cover it is off: point at it. */
internal val BlockReason.pointsAtSmallWindowsOption: Boolean get() = (this as? BlockReason.ForbiddenApp)?.smallWindow == true

internal fun Context.text(line: BlockLine): String = if (line.arg != null) getString(line.res, line.arg) else getString(line.res)

@Composable
internal fun text(line: BlockLine): String = if (line.arg != null) stringResource(line.res, line.arg) else stringResource(line.res)
