package app.tapir.agent.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import app.tapir.agent.pilot.Region
import app.tapir.agent.pilot.Screenshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Pixel rectangle; right/bottom exclusive. */
internal data class CropRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/**
 * The piece of the screenshot an approval card shows: the action's region with a margin around
 * it, so the user sees the target in its context. Pure (unit-tested).
 */
internal object ConfirmCrop {
    /** Margin on each side, as a share of the region's own size. */
    const val MARGIN = 0.5f

    /** The crop is at least this share of the image's shorter edge, both ways. */
    const val MIN_SHARE = 0.3f

    fun rect(focus: Region, imageWidth: Int, imageHeight: Int): CropRect {
        require(imageWidth > 0 && imageHeight > 0)
        val l = focus.left.coerceIn(0f, 1f) * imageWidth
        val t = focus.top.coerceIn(0f, 1f) * imageHeight
        val r = focus.right.coerceIn(0f, 1f) * imageWidth
        val b = focus.bottom.coerceIn(0f, 1f) * imageHeight
        val minSide = MIN_SHARE * min(imageWidth, imageHeight)
        val w = max((r - l) * (1 + 2 * MARGIN), minSide).coerceAtMost(imageWidth.toFloat())
        val h = max((b - t) * (1 + 2 * MARGIN), minSide).coerceAtMost(imageHeight.toFloat())
        // Centred on the target point, moved back inside the image where needed.
        val cx = focus.targetX.coerceIn(0f, 1f) * imageWidth
        val cy = focus.targetY.coerceIn(0f, 1f) * imageHeight
        val left = (cx - w / 2).coerceIn(0f, imageWidth - w)
        val top = (cy - h / 2).coerceIn(0f, imageHeight - h)
        val out = CropRect(left.roundToInt(), top.roundToInt(), (left + w).roundToInt(), (top + h).roundToInt())
        return CropRect(
            out.left.coerceIn(0, imageWidth - 1),
            out.top.coerceIn(0, imageHeight - 1),
            out.right.coerceIn(out.left + 1, imageWidth),
            out.bottom.coerceIn(out.top + 1, imageHeight),
        )
    }
}

/** Decodes the JPEG off the main thread and cuts [ConfirmCrop.rect] out of it. */
internal object AndroidTargetCropper : TargetCropper {
    override suspend fun crop(shot: Screenshot, focus: Region): ImageBitmap? = withContext(Dispatchers.Default) {
        val full = BitmapFactory.decodeByteArray(shot.bytes, 0, shot.bytes.size) ?: return@withContext null
        val c = ConfirmCrop.rect(focus, full.width, full.height)
        val part = Bitmap.createBitmap(full, c.left, c.top, c.width, c.height)
        // createBitmap returns the source itself when the crop is the whole image.
        if (part !== full) full.recycle()
        part.asImageBitmap()
    }
}
