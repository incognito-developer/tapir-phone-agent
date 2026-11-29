package app.tapir.agent.brain

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import app.tapir.agent.core.ActionResult
import app.tapir.agent.core.TapirCore
import app.tapir.agent.pilot.LaunchableApp
import app.tapir.agent.pilot.Screenshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * Frames of the agent surface as JPEG (quality [ImageSizing.JPEG_QUALITY]) at the surface's own
 * size, or scaled down just enough for the model's limits. Encoding runs off the main thread.
 */
internal class AndroidFrameGrabber(private val core: TapirCore) : FrameGrabber {
    override suspend fun grab(limits: ImageSizing.Limits?): Grab {
        val (captured, covered) = when (val r = withContext(Dispatchers.Main.immediate) { core.captureFrameForAgent() }) {
            is ActionResult.Done -> r.value
            is ActionResult.NotDone -> return Grab.Problem(r.problem)
        }
        return withContext(Dispatchers.Default) {
            // Pixels are read for the black check; a hardware bitmap has to be copied first.
            val bitmap = if (captured.config == Bitmap.Config.HARDWARE) {
                captured.copy(Bitmap.Config.ARGB_8888, false).also { captured.recycle() }
            } else {
                captured
            }
            try {
                val black = isBlack(bitmap)
                Grab.Frame(encode(bitmap, limits), black, covered)
            } finally {
                bitmap.recycle()
            }
        }
    }

    private fun encode(source: Bitmap, limits: ImageSizing.Limits?): Screenshot {
        var (w, h) = ImageSizing.fit(source.width, source.height, limits)
        while (true) {
            val scaled = if (w == source.width && h == source.height) source else Bitmap.createScaledBitmap(source, w, h, true)
            val bytes = try {
                ByteArrayOutputStream(w * h / 4).also { scaled.compress(Bitmap.CompressFormat.JPEG, ImageSizing.JPEG_QUALITY, it) }.toByteArray()
            } finally {
                if (scaled !== source) scaled.recycle()
            }
            val max = limits?.maxBytes
            if (max == null || bytes.size <= max || w <= MIN_EDGE || h <= MIN_EDGE) return Screenshot(bytes, "image/jpeg", w, h)
            ImageSizing.smaller(w, h).let { w = it.first; h = it.second }
        }
    }

    /** About 32 x 32 samples; a secure window captures as all black. */
    private fun isBlack(b: Bitmap): Boolean {
        val sx = ImageSizing.sampleStep(b.width)
        val sy = ImageSizing.sampleStep(b.height)
        var y = sy / 2
        while (y < b.height) {
            var x = sx / 2
            while (x < b.width) {
                val p = b.getPixel(x, y)
                if ((p shr 16 and 0xff) > BLACK || (p shr 8 and 0xff) > BLACK || (p and 0xff) > BLACK) return false
                x += sx
            }
            y += sy
        }
        return true
    }

    private companion object {
        const val BLACK = 8
        const val MIN_EDGE = 200
    }
}

/** Apps with a launcher entry (visible through the manifest's launcher `<queries>`), cached briefly. */
internal class LauncherApps(context: Context) {
    private val appContext = context.applicationContext
    private var cache: List<LaunchableApp> = emptyList()
    private var cachedAt = 0L

    suspend fun list(): List<LaunchableApp> {
        val now = SystemClock.elapsedRealtime()
        if (cache.isNotEmpty() && now - cachedAt < CACHE_MILLIS) return cache
        val apps = withContext(Dispatchers.IO) {
            val pm = appContext.packageManager
            query(pm).map { LaunchableApp(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase() }
        }
        cache = apps
        cachedAt = now
        return apps
    }

    fun invalidate() {
        cachedAt = 0L
    }

    private fun query(pm: PackageManager) = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).let { intent ->
        if (Build.VERSION.SDK_INT >= 33) pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        else @Suppress("DEPRECATION") pm.queryIntentActivities(intent, 0)
    }

    private companion object {
        const val CACHE_MILLIS = 30_000L
    }
}
