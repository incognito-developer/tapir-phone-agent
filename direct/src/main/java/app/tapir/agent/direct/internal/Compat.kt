package app.tapir.agent.direct.internal

import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import app.tapir.agent.direct.model.IntRect

/** On API 31-32 nodes and windows are pooled and must be recycled; from 33 recycle() is a no-op. */
@Suppress("DEPRECATION")
internal fun AccessibilityNodeInfo?.release() {
    if (this != null && Build.VERSION.SDK_INT < 33) runCatching { recycle() }
}

@Suppress("DEPRECATION")
internal fun AccessibilityWindowInfo?.release() {
    if (this != null && Build.VERSION.SDK_INT < 33) runCatching { recycle() }
}

internal inline fun <T> AccessibilityNodeInfo.use(block: (AccessibilityNodeInfo) -> T): T =
    try { block(this) } finally { release() }

internal fun Rect.toIntRect() = IntRect(left, top, right, bottom)

/**
 * The module's only logger. Callers pass shapes and counts (sizes, kinds, package names, result
 * types) - never screen text, element labels or entered text.
 */
internal object DLog {
    private const val TAG = "TapirDirect"
    fun i(msg: String) = Log.i(TAG, msg)
    fun w(msg: String, t: Throwable? = null) {
        // Throwable messages from the framework can quote arguments; log the type only.
        if (t == null) Log.w(TAG, msg) else Log.w(TAG, "$msg (${t.javaClass.simpleName})")
    }
}
