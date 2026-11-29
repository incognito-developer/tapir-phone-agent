package app.tapir.agent.direct.internal

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.view.Display
import androidx.annotation.RequiresApi
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/** Accessibility screenshots, converted to software ARGB_8888 bitmaps off the main thread. */
internal object Capture {
    sealed interface Shot {
        class Ok(val bitmap: Bitmap) : Shot
        /** AccessibilityService.ERROR_TAKE_SCREENSHOT_* */
        class Error(val code: Int) : Shot
    }

    const val ERROR_INTERVAL_TOO_SHORT = AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
    const val ERROR_SECURE_WINDOW = 6 // AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW (API 34)

    /** The platform rejects display screenshots closer together than about 333 ms. */
    const val MIN_DISPLAY_INTERVAL_MILLIS = 350L

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "tapir-direct-shot").apply { isDaemon = true } }

    suspend fun display(service: AccessibilityService): Shot = suspendCancellableCoroutine { c ->
        try {
            service.takeScreenshot(Display.DEFAULT_DISPLAY, executor, callback { if (c.isActive) c.resume(it) else (it as? Shot.Ok)?.bitmap?.recycle() })
        } catch (e: RuntimeException) {
            DLog.w("takeScreenshot threw", e)
            if (c.isActive) c.resume(Shot.Error(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR))
        }
    }

    @RequiresApi(34)
    suspend fun window(service: AccessibilityService, windowId: Int): Shot = suspendCancellableCoroutine { c ->
        try {
            service.takeScreenshotOfWindow(windowId, executor, callback { if (c.isActive) c.resume(it) else (it as? Shot.Ok)?.bitmap?.recycle() })
        } catch (e: RuntimeException) {
            DLog.w("takeScreenshotOfWindow threw", e)
            if (c.isActive) c.resume(Shot.Error(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR))
        }
    }

    private fun callback(deliver: (Shot) -> Unit) = object : AccessibilityService.TakeScreenshotCallback {
        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
            val hb = result.hardwareBuffer
            val shot = try {
                val hw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                val sw = hw?.copy(Bitmap.Config.ARGB_8888, false)
                hw?.recycle()
                if (sw != null) Shot.Ok(sw) else Shot.Error(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
            } catch (e: RuntimeException) {
                DLog.w("screenshot conversion failed", e)
                Shot.Error(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
            } finally {
                hb.close()
            }
            deliver(shot)
        }

        override fun onFailure(errorCode: Int) = deliver(Shot.Error(errorCode))
    }
}
