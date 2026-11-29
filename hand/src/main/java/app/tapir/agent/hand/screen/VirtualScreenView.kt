package app.tapir.agent.hand.screen

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.min

/**
 * Shows a [VirtualScreen] live and, when [isTouchForwardingEnabled], sends the user's touches to it.
 *
 * Plain View without chrome: it draws only the frames, upright (turned back while an app holds the
 * display turned, see [DisplayTurn]), scaled to fit and centred (letterboxed areas are left
 * transparent). Frames are hardware Bitmaps, so the view must be in a
 * hardware-accelerated window (the default); in a software layer nothing is drawn.
 */
class VirtualScreenView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    /** Called for every touch event the user makes on this view (whether or not it is forwarded). */
    fun interface OnUserTouchListener {
        fun onUserTouch(event: MotionEvent, forwarded: Boolean)
    }

    /** Called on the main thread for every touch the agent injects, in this view's coordinates. */
    fun interface OnAgentTouchListener {
        /** [action] is MotionEvent.ACTION_DOWN / ACTION_POINTER_DOWN / ACTION_MOVE / ACTION_UP / ACTION_POINTER_UP. */
        fun onAgentTouch(action: Int, pointerId: Int, x: Float, y: Float)
    }

    var screen: VirtualScreen? = null
        set(value) {
            if (field === value) return
            if (isAttachedToWindow) field?.let { detachFrom(it) }
            field = value
            if (isAttachedToWindow) value?.let { attachTo(it) }
            invalidate()
        }

    /** When true, the user's touches on the picture are injected into the virtual display. */
    var isTouchForwardingEnabled: Boolean = false

    var onUserTouchListener: OnUserTouchListener? = null
    var onAgentTouchListener: OnAgentTouchListener? = null

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val drawMatrix = Matrix()
    private val content = RectF()
    private var forwardingGesture = false
    private val frameListener: () -> Unit = { postInvalidateOnAnimation() }
    private val agentListener: (AgentTouch) -> Unit = { t ->
        post {
            val l = onAgentTouchListener ?: return@post
            val p = displayToView(t.x, t.y) ?: return@post
            l.onAgentTouch(t.action, t.pointerId, p.x, p.y)
        }
    }

    /** Where the display's picture is drawn, in view coordinates (empty without a screen). */
    val contentRect: RectF get() = RectF(computeContent())

    /** Maps a display-pixel position (as apps see the display) to view coordinates, or null without a screen. */
    fun displayToView(x: Float, y: Float): PointF? {
        val s = screen?.turn?.logical ?: return null
        val r = computeContent()
        if (r.isEmpty) return null
        return PointF(r.left + x * r.width() / s.width, r.top + y * r.height() / s.height)
    }

    /** Maps a view position to display pixels (clamped to the display), or null without a screen. */
    fun viewToDisplay(x: Float, y: Float): PointF? {
        val s = screen?.turn?.logical ?: return null
        val r = computeContent()
        if (r.isEmpty) return null
        val dx = ((x - r.left) * s.width / r.width()).coerceIn(0f, s.width - 1f)
        val dy = ((y - r.top) * s.height / r.height()).coerceIn(0f, s.height - 1f)
        return PointF(dx, dy)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        screen?.let { attachTo(it) }
    }

    override fun onDetachedFromWindow() {
        screen?.let { detachFrom(it) }
        super.onDetachedFromWindow()
    }

    private fun attachTo(s: VirtualScreen) {
        s.addFrameListener(frameListener)
        s.addAgentTouchListener(agentListener)
    }

    private fun detachFrom(s: VirtualScreen) {
        s.removeFrameListener(frameListener)
        s.removeAgentTouchListener(agentListener)
    }

    private fun computeContent(): RectF {
        val s = screen?.turn?.logical
        val w = width - paddingLeft - paddingRight
        val h = height - paddingTop - paddingBottom
        if (s == null || w <= 0 || h <= 0) {
            content.setEmpty()
            return content
        }
        val scale = min(w.toFloat() / s.width, h.toFloat() / s.height)
        val cw = s.width * scale
        val ch = s.height * scale
        val left = paddingLeft + (w - cw) / 2f
        val top = paddingTop + (h - ch) / 2f
        content.set(left, top, left + cw, top + ch)
        return content
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val s = screen ?: return
        val bitmap = s.latestFrame ?: return
        if (!canvas.isHardwareAccelerated) return
        val rotation = s.turn.rotation
        val r = computeContent()
        if (r.isEmpty) return
        if (rotation == 0) {
            canvas.drawBitmap(bitmap, null, r, paint)
        } else {
            drawMatrix.setValues(DisplayTurn.uprightMatrix(bitmap.width, bitmap.height, rotation, r.left, r.top, r.width(), r.height()))
            canvas.drawBitmap(bitmap, drawMatrix, paint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val s = screen
        val masked = event.actionMasked
        if (masked == MotionEvent.ACTION_DOWN) {
            forwardingGesture = isTouchForwardingEnabled && s != null
            if (forwardingGesture) parent?.requestDisallowInterceptTouchEvent(true)
        }
        val forward = forwardingGesture && s != null
        onUserTouchListener?.onUserTouch(event, forward)
        if (forward) {
            val n = event.pointerCount
            val ids = IntArray(n)
            val coords = FloatArray(n * 2)
            for (i in 0 until n) {
                ids[i] = event.getPointerId(i)
                val p = viewToDisplay(event.getX(i), event.getY(i)) ?: return true
                coords[2 * i] = p.x
                coords[2 * i + 1] = p.y
            }
            s.forwardUserMotion(event.action, event.downTime, ids, coords)
            if (masked == MotionEvent.ACTION_UP) performClick()
        }
        if (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) forwardingGesture = false
        return forward || onUserTouchListener != null
    }

    override fun performClick(): Boolean = super.performClick()
}
