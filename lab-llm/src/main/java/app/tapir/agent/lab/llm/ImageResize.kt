package app.tapir.agent.lab.llm

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.tapir.agent.llm.core.InputFiles
import java.io.ByteArrayOutputStream

/** Scales an encoded image down before it is sent (lab option "resize"). Call off the main thread. */
object ImageResize {
    /**
     * PNG of [encoded] with its longer edge at most [maxLongEdge] px; the original bytes when it
     * already fits; null when it cannot be decoded.
     */
    fun fitLongEdge(encoded: ByteArray, maxLongEdge: Int): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(encoded, 0, encoded.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val (w, h) = InputFiles.fitLongEdge(bounds.outWidth, bounds.outHeight, maxLongEdge)
        if (w == bounds.outWidth && h == bounds.outHeight) return encoded
        val full = BitmapFactory.decodeByteArray(encoded, 0, encoded.size) ?: return null
        val scaled = Bitmap.createScaledBitmap(full, w, h, true)
        if (scaled !== full) full.recycle()
        return try {
            ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        } finally {
            scaled.recycle()
        }
    }
}
