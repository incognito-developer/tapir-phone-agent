package app.tapir.agent.hand.screen

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Consumer end of the virtual display's single Surface.
 *
 * The display renders into an ImageReader whose buffers are both GPU-sampleable and CPU-readable.
 * Every frame is published as a *hardware* Bitmap that wraps the frame's buffer without copying
 * (cheap enough for the live view at display rate), and the newest Image stays acquired so
 * [capture] can copy the latest frame to a normal Bitmap at any time, with or without a view.
 *
 * Images are only touched on the stream's own thread. The two newest images stay acquired so the
 * buffer a view may still be drawing is not handed back to the producer underneath it.
 */
internal class FrameStream(val width: Int, val height: Int, private val onFrame: () -> Unit) {
    private val thread = HandlerThread("tapir-frames").apply { start() }
    private val handler = Handler(thread.looper)
    private val reader = ImageReader.newInstance(
        width, height, PixelFormat.RGBA_8888, MAX_IMAGES,
        HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_CPU_READ_OFTEN,
    )
    private class Held(val image: Image, val arrivedAt: Long)

    private val held = ArrayDeque<Held>()
    private val waiters = ArrayList<() -> Unit>()
    private var closed = false

    val surface: Surface get() = reader.surface

    @Volatile var latestBitmap: Bitmap? = null
        private set
    @Volatile var frameCount = 0L
        private set
    @Volatile var lastFrameUptimeMillis = 0L
        private set

    init {
        reader.setOnImageAvailableListener({ onImageAvailable() }, handler)
    }

    private fun onImageAvailable() {
        if (closed) return
        val image = try {
            reader.acquireLatestImage()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "acquireLatestImage: $e")
            null
        } ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Wait for the producer's GPU work so the view never samples a half-rendered buffer.
            try {
                val fence = image.fence
                if (fence.isValid) fence.awaitForever()
                fence.close()
            } catch (_: Exception) {
            }
        }
        val bitmap = image.hardwareBuffer?.let { hb ->
            try {
                Bitmap.wrapHardwareBuffer(hb, SRGB)
            } finally {
                hb.close()
            }
        }
        val now = SystemClock.uptimeMillis()
        held.addLast(Held(image, now))
        while (held.size > HELD_IMAGES) held.removeFirst().image.close()
        if (bitmap != null) latestBitmap = bitmap
        frameCount++
        lastFrameUptimeMillis = now
        if (waiters.isNotEmpty()) {
            val w = waiters.toList()
            waiters.clear()
            w.forEach { it() }
        }
        onFrame()
    }

    /** Thrown by [capture] when the stream is (or gets) closed. */
    class ClosedException : IllegalStateException("frame stream closed")

    /** A copied frame; [settled]: it arrived at or after the time [capture] asked for. */
    class Captured(val bitmap: Bitmap, val arrivedAt: Long, val settled: Boolean)

    /**
     * Copies the newest frame into a software ARGB_8888 Bitmap, waiting up to [timeoutMillis] for a
     * first frame. A frame that arrived before [notBefore] (SystemClock.uptimeMillis) is only taken
     * once no newer one came within [settleMillis] (then not [Captured.settled]). Fails with
     * [ClosedException] if the stream is closed before or while waiting.
     */
    suspend fun capture(timeoutMillis: Long, notBefore: Long = 0, settleMillis: Long = 0): Captured = suspendCancellableCoroutine { cont ->
        val timeout = Runnable {
            if (cont.isActive) cont.resumeWithException(IllegalStateException("no frame from the virtual display within $timeoutMillis ms"))
        }
        var settleOver = false
        lateinit var attempt: () -> Unit
        val settle = Runnable {
            settleOver = true
            waiters.remove(attempt)
            attempt()
        }
        attempt = {
            if (cont.isActive) {
                if (closed) {
                    handler.removeCallbacks(timeout)
                    handler.removeCallbacks(settle)
                    cont.resumeWithException(ClosedException())
                } else {
                    val newest = held.lastOrNull()
                    if (newest == null || (newest.arrivedAt < notBefore && !settleOver)) {
                        if (attempt !in waiters) waiters += attempt
                    } else {
                        handler.removeCallbacks(timeout)
                        handler.removeCallbacks(settle)
                        try {
                            cont.resume(Captured(copy(newest.image), newest.arrivedAt, newest.arrivedAt >= notBefore))
                        } catch (e: Exception) {
                            cont.resumeWithException(e)
                        }
                    }
                }
            }
        }
        // After close() the thread has quit and posting fails: report closed instead of hanging.
        if (!handler.postDelayed(timeout, timeoutMillis) || !handler.postDelayed(settle, settleMillis) || !handler.post(attempt)) {
            handler.removeCallbacks(timeout)
            handler.removeCallbacks(settle)
            cont.resumeWithException(ClosedException())
        } else {
            cont.invokeOnCancellation {
                handler.removeCallbacks(timeout)
                handler.removeCallbacks(settle)
            }
        }
    }

    private fun copy(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val rowPixels = plane.rowStride / plane.pixelStride
        val padded = Bitmap.createBitmap(rowPixels, image.height, Bitmap.Config.ARGB_8888)
        buffer.rewind()
        padded.copyPixelsFromBuffer(buffer)
        if (rowPixels == image.width) return padded
        val exact = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
        padded.recycle()
        return exact
    }

    fun close() {
        handler.post {
            closed = true
            reader.setOnImageAvailableListener(null, null)
            waiters.toList().forEach { it() }
            waiters.clear()
            held.forEach { it.image.close() }
            held.clear()
            reader.close()
            thread.quitSafely()
        }
    }

    private companion object {
        const val TAG = "TapirFrames"
        const val MAX_IMAGES = 5
        const val HELD_IMAGES = 2
        val SRGB: ColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
    }
}
