package app.tapir.agent.hand.screen

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PointF
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import app.tapir.agent.hand.FieldEditWire
import app.tapir.agent.hand.IHandService
import app.tapir.agent.hand.client.HandConnection
import app.tapir.agent.hand.client.HandError
import app.tapir.agent.hand.elements.EditOutcome
import app.tapir.agent.hand.elements.ElementActionPath
import app.tapir.agent.hand.elements.ElementCodec
import app.tapir.agent.hand.elements.FieldEdit
import app.tapir.agent.hand.elements.ScreenElements
import app.tapir.agent.hand.elements.ScrollDirection
import app.tapir.agent.hand.elements.TextMode
import app.tapir.agent.hand.elements.TextOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/** Size of a virtual screen in display pixels. */
data class ScreenSize(val width: Int, val height: Int, val densityDpi: Int)

/**
 * A display's natural size (the size it was created or resized to; its frames have this size)
 * and its [rotation] (Surface.ROTATION_*) now. [logical] is the size apps see, touches use and
 * [VirtualScreen.capture] delivers: the natural size turned ([DisplayTurn]).
 */
data class ScreenTurn(val natural: ScreenSize, val rotation: Int, val turnedAt: Long = 0) {
    val logical: ScreenSize
        get() = DisplayTurn.logical(natural.width, natural.height, rotation).let { (w, h) -> ScreenSize(w, h, natural.densityDpi) }

    /** The same display at [r] (seen at [now]); itself if [r] is no rotation or the current one. */
    fun turnedTo(r: Int, now: Long): ScreenTurn = if (!DisplayTurn.valid(r) || r == rotation) this else copy(rotation = r, turnedAt = now)
}

/** A touch the agent injected, in display pixels (for drawing feedback such as a ripple). */
data class AgentTouch(val action: Int, val pointerId: Int, val x: Float, val y: Float, val uptimeMillis: Long)

/** One finger's path for [VirtualScreen.gesture]; points are spread evenly over the gesture's duration. */
class Stroke(val points: List<PointF>) {
    init {
        require(points.isNotEmpty()) { "a stroke needs at least one point" }
    }

    constructor(vararg points: PointF) : this(points.toList())
}

/**
 * What the platform actually made of a display, read back after creation (the flags the hand
 * requests are not guarantees). Group ids are DisplayInfo.displayGroupId; -1 = could not be read.
 */
data class DisplayIsolation(
    val displayGroupId: Int,
    val mainDisplayGroupId: Int,
    /** Display.FLAG_ALWAYS_UNLOCKED as reported by the display manager. */
    val alwaysUnlocked: Boolean,
    /** Whether [VirtualScreen.Options.alwaysUnlocked] was asked for. */
    val alwaysUnlockedRequested: Boolean,
) {
    /** True only if both groups were read and differ. */
    val ownDisplayGroup: Boolean
        get() = displayGroupId >= 0 && mainDisplayGroupId >= 0 && displayGroupId != mainDisplayGroupId

    /** The request was fully honoured: own group (not locked/turned off with the main display) and always unlocked. */
    val alwaysUnlockedEffective: Boolean get() = ownDisplayGroup && alwaysUnlocked

    companion object {
        fun unknown(requested: Boolean) = DisplayIsolation(-1, -1, alwaysUnlocked = false, alwaysUnlockedRequested = requested)
    }
}

/**
 * A virtual display created through the hand, plus the consumer of its frames.
 *
 * Coordinates are display pixels (0..width, 0..height) of the display as apps see it: when an app
 * turns the display (it turns with its content), [size] turns too, [capture] delivers the picture
 * upright in that size and touches go to those coordinates ([DisplayTurn]). All suspend functions
 * may be called from any thread; input is serialised on one thread per screen so events keep
 * their order.
 *
 * Failures are [HandError]s: [HandError.ScreenReleased] after (or racing) [release] or once the
 * hand died, never a CancellationException the caller did not ask for; otherwise the hand's
 * typed errors ([HandError.UnknownDisplay], [HandError.LaunchRefused], ...). Argument checks done
 * here before anything is sent stay plain IllegalArgumentExceptions.
 */
class VirtualScreen private constructor(
    private val hand: IHandService,
    val displayId: Int,
    @Volatile private var stream: FrameStream,
    initialSize: ScreenSize,
    private val owner: Binder,
    /** Display group / always-unlocked state read back right after creation. */
    val isolation: DisplayIsolation,
) {
    data class Options(
        /** Keep the soft keyboard away from this display (IHandService.OPTION_IME_HIDDEN). */
        val imeHidden: Boolean = false,
        /** Keep apps on it running while the phone is locked (IHandService.OPTION_ALWAYS_UNLOCKED; API 33+). */
        val alwaysUnlocked: Boolean = false,
    ) {
        internal fun toFlags(): Int =
            (if (imeHidden) IHandService.OPTION_IME_HIDDEN else 0) or
                (if (alwaysUnlocked) IHandService.OPTION_ALWAYS_UNLOCKED else 0)
    }

    private val inputExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "tapir-input-$displayId") }
    private val inputDispatcher = inputExecutor.asCoroutineDispatcher()
    private val frameListeners = CopyOnWriteArrayList<() -> Unit>()
    private val agentTouchListeners = CopyOnWriteArrayList<(AgentTouch) -> Unit>()
    @Volatile private var turnState = ScreenTurn(initialSize, rotation = 0)
    private val turnLock = Any()
    private val _size = MutableStateFlow(initialSize)
    private val turnExecutor = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "tapir-turn-$displayId") }
    private val pollScheduled = AtomicBoolean(false)
    @Volatile private var lastPollUptime = 0L
    @Volatile private var rotationUnreadable = false
    @Volatile private var lastDelivered: Pair<ScreenSize, Int>? = null
    private val _agentTouches = MutableSharedFlow<AgentTouch>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    @Volatile private var released = false
    @Volatile private var lostToHandDeath = false
    private val _alive = MutableStateFlow(true)
    private val handDeath = IBinder.DeathRecipient { onLost("hand process died") }

    /** The display as apps see it now (its logical size): turned while an app holds it turned. */
    val size: StateFlow<ScreenSize> = _size.asStateFlow()

    /** Natural size and rotation now (what the live view draws the frames with). */
    val turn: ScreenTurn get() = turnState

    /** Every touch the agent injects through this object (not the user's forwarded touches). */
    val agentTouches: SharedFlow<AgentTouch> = _agentTouches.asSharedFlow()

    val isReleased: Boolean get() = released

    /**
     * False once the screen is released or the hand died. When the hand dies the platform removes
     * the display; any task the window manager keeps for it is removed by the next hand
     * (HandConnection runs removeStrandedTasks on attach). A dead screen cannot be revived:
     * create a new one after the hand reconnects.
     */
    val alive: StateFlow<Boolean> = _alive.asStateFlow()

    init {
        try {
            hand.asBinder().linkToDeath(handDeath, 0)
        } catch (_: android.os.RemoteException) {
            onLost("hand already dead")
        }
    }

    /** Number of frames received so far, and when the last one arrived (SystemClock.uptimeMillis). */
    val frameCount: Long get() = stream.frameCount
    val lastFrameUptimeMillis: Long get() = stream.lastFrameUptimeMillis

    companion object {
        private const val FRAME_MILLIS = 16L
        private const val TAG = "TapirScreen"

        /** How often the rotation is read while frames come (and once after the last one). */
        private const val POLL_MILLIS = 100L

        /** Frames composed just before a turn can arrive this long after it is seen. */
        private const val SETTLE_MILLIS = 150L

        /** How long a capture waits for a frame after the turn before it takes the newest. */
        private const val SETTLE_WAIT_MILLIS = 1_000L

        /** Captures that saw the display turn while they ran, before one is delivered anyway. */
        private const val MAX_TURN_RETRIES = 3

        /**
         * Creates a display of the given size on the connected hand. Fails with
         * [HandError.DisplayCreationFailed], [HandError.BadArgument], [HandError.HandNotAlive]...
         * If the caller is cancelled after the display was created, the display is released.
         */
        suspend fun create(
            width: Int,
            height: Int,
            densityDpi: Int,
            name: String = "screen",
            options: Options = Options(),
            hand: IHandService = HandConnection.requireService(),
        ): VirtualScreen {
            var made: VirtualScreen? = null
            try {
                return withContext(Dispatchers.IO) {
                    var screen: VirtualScreen? = null
                    val stream = FrameStream(width, height) { screen?.dispatchFrame() }
                    val owner = Binder()
                    val id = try {
                        hand.createDisplay(name, width, height, densityDpi, stream.surface, options.toFlags(), owner)
                    } catch (e: Exception) {
                        stream.close()
                        throw HandError.wrap(e)
                    }
                    HandConnection.ledger?.add(id)
                    val isolation = readIsolation(hand, id, options.alwaysUnlocked)
                    VirtualScreen(hand, id, stream, ScreenSize(width, height, densityDpi), owner, isolation)
                        .also { screen = it; made = it }
                }
            } catch (e: CancellationException) {
                made?.release()
                throw e
            }
        }

        private fun readIsolation(hand: IHandService, id: Int, requested: Boolean): DisplayIsolation = try {
            DisplayIsolation(
                displayGroupId = hand.getDisplayGroupId(id),
                mainDisplayGroupId = hand.getDisplayGroupId(Display.DEFAULT_DISPLAY),
                alwaysUnlocked = hand.isDisplayAlwaysUnlocked(id),
                alwaysUnlockedRequested = requested,
            )
        } catch (e: Exception) {
            android.util.Log.w("TapirScreen", "display $id: isolation readback failed: $e")
            DisplayIsolation.unknown(requested)
        }
    }

    // ---- apps -------------------------------------------------------------------------------

    /** Starts the package's launcher activity in a new task on this display. */
    suspend fun launchApp(packageName: String) = call { hand.launchApp(displayId, packageName) }

    /** Starts one of this app's own exported activities in a new task on this display. */
    suspend fun launchOwnActivity(activity: Class<out android.app.Activity>) =
        call { hand.launchHostActivity(displayId, activity.name) }

    /**
     * Package of the app in front on this display (top activity of the topmost visible task), or
     * null when the display shows nothing. Task list only; does not count as input on the display.
     */
    suspend fun topPackage(): String? = call { hand.getTopPackage(displayId) }

    /**
     * Closes [packageName]'s tasks on the phone's main display, like swiping them away in Recents
     * (not a force-stop), so a launch here no longer pulls the user's task over. Only after the
     * user agreed. Returns how many tasks were removed. Throws [HandError.BadArgument] for Tapir's
     * own package, [HandError.PlatformFailure] when they could not be removed.
     */
    suspend fun closeOnMainDisplay(packageName: String): Int = call { hand.removeTasksOnMainDisplay(packageName) }

    /** Flags, IME policy and any warnings the hand recorded for this display. */
    suspend fun diagnostics(): String = call { hand.getDisplayDiagnostics(displayId) }

    // ---- touch ------------------------------------------------------------------------------

    suspend fun tap(x: Float, y: Float, holdMillis: Long = 60) = gesture(listOf(Stroke(PointF(x, y))), holdMillis)

    suspend fun longPress(x: Float, y: Float, holdMillis: Long = 800) = tap(x, y, holdMillis)

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long = 300) =
        gesture(listOf(Stroke(PointF(x1, y1), PointF(x2, y2))), durationMillis)

    /** Two-finger pinch around (cx, cy), the fingers' distance going from [fromSpan] to [toSpan]. */
    suspend fun pinch(cx: Float, cy: Float, fromSpan: Float, toSpan: Float, durationMillis: Long = 400) =
        gesture(
            listOf(
                Stroke(PointF(cx - fromSpan / 2, cy), PointF(cx - toSpan / 2, cy)),
                Stroke(PointF(cx + fromSpan / 2, cy), PointF(cx + toSpan / 2, cy)),
            ),
            durationMillis,
        )

    /**
     * Multi-touch gesture: all strokes go down together, move along their points over
     * [durationMillis] (linearly interpolated, about 60 events per second), and lift together.
     */
    suspend fun gesture(strokes: List<Stroke>, durationMillis: Long) {
        require(strokes.isNotEmpty() && strokes.size <= 10) { "1..10 strokes" }
        require(durationMillis >= 0)
        onInput {
            val n = strokes.size
            val ids = IntArray(n) { it }
            val downTime = SystemClock.uptimeMillis()
            fun coordsAt(t: Float) = FloatArray(n * 2).also { out ->
                strokes.forEachIndexed { i, s -> val p = pointOn(s.points, t); out[2 * i] = p.x; out[2 * i + 1] = p.y }
            }
            // Fingers go down one after another, as on a real screen.
            for (k in 0 until n) {
                val action = if (k == 0) MotionEvent.ACTION_DOWN
                else MotionEvent.ACTION_POINTER_DOWN or (k shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                send(action, downTime, ids.copyOf(k + 1), coordsAt(0f).copyOf(2 * (k + 1)), agent = true)
            }
            val steps = max(1, (durationMillis / FRAME_MILLIS).toInt())
            val moving = strokes.any { it.points.size > 1 }
            for (step in 1..steps) {
                delay(durationMillis / steps)
                if (moving) send(MotionEvent.ACTION_MOVE, downTime, ids, coordsAt(step / steps.toFloat()), agent = true)
            }
            for (k in n - 1 downTo 0) {
                val action = if (k == 0) MotionEvent.ACTION_UP
                else MotionEvent.ACTION_POINTER_UP or (k shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                send(action, downTime, ids.copyOf(k + 1), coordsAt(1f).copyOf(2 * (k + 1)), agent = true)
            }
        }
    }

    // ---- keys and text ----------------------------------------------------------------------

    /** Presses and releases a key (e.g. KeyEvent.KEYCODE_BACK, KEYCODE_ENTER) on this display. */
    suspend fun key(keyCode: Int, metaState: Int = 0) = call {
        hand.injectKey(displayId, KeyEvent.ACTION_DOWN, keyCode, 0, metaState)
        hand.injectKey(displayId, KeyEvent.ACTION_UP, keyCode, 0, metaState)
    }

    suspend fun back() = key(KeyEvent.KEYCODE_BACK)

    /**
     * Enter on this display (a keyboard key press, as a hardware keyboard sends it): the focused
     * field runs its editor action (TextView does for KEYCODE_ENTER), e.g. a search or Chrome's
     * omnibox going to the address. False: the hand did not inject it.
     */
    suspend fun enter() = key(KeyEvent.KEYCODE_ENTER)

    /** Types text into the focused field (virtual-keyboard characters only; see IHandService.injectText). */
    suspend fun text(text: String) = call { hand.injectText(displayId, text) }

    // ---- screen elements (UiAutomation in the hand; this display only) ---------------------

    /**
     * The numbered elements on this display now. Element operations take the returned reading and
     * are refused with [HandError.StaleReading] once anything was done on the display since (any
     * input, including the user's forwarded touches, a launch, resize or another element
     * operation) or a newer reading exists. Password fields never carry their text.
     * Fails with [HandError.ScreenDenied] while a denied window or task is on the display, and
     * [HandError.UiAutomationUnavailable] / [HandError.UiAutomationBusy] if accessibility cannot be used.
     * The result holds screen text: never log it (its toString() prints shapes only).
     */
    suspend fun readElements(): ScreenElements = onInput {
        val encoded = hand.readScreenElements(displayId)
        try {
            ElementCodec.decode(encoded)
        } catch (e: IllegalArgumentException) {
            throw HandError.PlatformFailure("element list could not be decoded", e)
        }
    }

    /** Clicks (or long-clicks) element [number] of [reading]: node action, else a tap on this display. */
    suspend fun tapElement(reading: ScreenElements, number: Int, long: Boolean = false): ElementActionPath {
        checkReading(reading)
        val path = onInput { hand.tapElement(displayId, reading.readingId, number, long) }
        reading[number]?.let { e -> agentFeedback(e.bounds.centerX.toFloat(), e.bounds.centerY.toFloat()) }
        return pathOf(path)
    }

    /** Scrolls element [number] of [reading] towards [direction] (DOWN = later content). */
    suspend fun scrollElement(reading: ScreenElements, number: Int, direction: ScrollDirection): ElementActionPath {
        checkReading(reading)
        val dir = when (direction) {
            ScrollDirection.UP -> IHandService.SCROLL_UP
            ScrollDirection.DOWN -> IHandService.SCROLL_DOWN
            ScrollDirection.LEFT -> IHandService.SCROLL_LEFT
            ScrollDirection.RIGHT -> IHandService.SCROLL_RIGHT
        }
        return pathOf(onInput { hand.scrollElement(displayId, reading.readingId, number, dir) })
    }

    /**
     * Sets text in element [number] of [reading]; any Unicode (Korean, emoji). [TextMode.INSERT]
     * puts it at the cursor (replacing a selection). Fails with [HandError.FieldRejectedText].
     * Never log [text].
     */
    suspend fun setElementText(reading: ScreenElements, number: Int, text: String, mode: TextMode = TextMode.INSERT): TextOutcome {
        checkReading(reading)
        return outcomeOf(onInput { hand.setElementText(displayId, reading.readingId, number, text, modeOf(mode)) })
    }

    /** As [setElementText], into the input-focused field; [HandError.NoFocusedField] if there is none. */
    suspend fun setFocusedText(text: String, mode: TextMode = TextMode.INSERT): TextOutcome =
        outcomeOf(onInput { hand.setFocusedText(displayId, text, modeOf(mode)) })

    /**
     * Edits the input-focused field's text where it is, in the hand ([FieldEdit]); nothing of the
     * field's text comes back. [HandError.NoFocusedField] if there is none. Never log [edit]'s text.
     */
    suspend fun editFocusedText(edit: FieldEdit): EditOutcome {
        val a = FieldEditWire.encode(edit)
        val wire = onInput { hand.editFocusedText(displayId, a.op, a.find, a.replacement, a.number) }
        return FieldEditWire.decode(wire) ?: throw HandError.Unknown(IHandService.ERROR_UNKNOWN, "unexpected edit result from the hand")
    }

    private fun checkReading(reading: ScreenElements) {
        if (reading.displayId != displayId || reading.readingId <= 0) {
            throw HandError.StaleReading("reading ${reading.readingId} is not a reading of display $displayId")
        }
    }

    private fun modeOf(m: TextMode) = if (m == TextMode.REPLACE) IHandService.TEXT_MODE_REPLACE else IHandService.TEXT_MODE_INSERT

    private fun pathOf(p: Int) = if (p == IHandService.ACTION_PATH_NODE) ElementActionPath.NODE_ACTION else ElementActionPath.COORDINATES

    private fun outcomeOf(o: Int) = when (o) {
        IHandService.TEXT_APPLIED -> TextOutcome.APPLIED
        IHandService.TEXT_APPLIED_UNVERIFIED -> TextOutcome.APPLIED_UNVERIFIED
        else -> TextOutcome.CHANGED_BY_FIELD
    }

    /** A down/up pair on [agentTouches] where an element operation acted, for the live view's feedback. */
    private fun agentFeedback(x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        for (a in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val touch = AgentTouch(a, 0, x, y, now)
            _agentTouches.tryEmit(touch)
            agentTouchListeners.forEach { it(touch) }
        }
    }

    // ---- frames -----------------------------------------------------------------------------

    /**
     * The newest frame as a software ARGB_8888 Bitmap (caller owns it). Works with no view attached.
     * It is upright and has the display's size as apps see it ([size]): turned back while an app
     * holds the display turned. Right after a turn, a frame from after it is waited for (up to a
     * second); a turn during the capture takes it again (a few times at most).
     * A capture racing [resize] is retried on the new frame stream; one racing [release] fails with
     * [HandError.ScreenReleased]. No frame within [timeoutMillis]: IllegalStateException.
     */
    suspend fun capture(timeoutMillis: Long = 3_000): Bitmap {
        var turns = 0
        while (true) {
            checkAlive()
            val current = stream
            try {
                val before = withContext(Dispatchers.IO) { refreshTurn() }
                val shot = current.capture(timeoutMillis, notBefore = before.turnedAt + SETTLE_MILLIS, settleMillis = SETTLE_WAIT_MILLIS)
                val after = withContext(Dispatchers.IO) { refreshTurn() }
                if (after.rotation != before.rotation && ++turns < MAX_TURN_RETRIES) {
                    shot.bitmap.recycle()
                    android.util.Log.i(TAG, "display $displayId capture: turned during the capture, again")
                    continue
                }
                if (!shot.settled) {
                    android.util.Log.i(TAG, "display $displayId capture: no frame after the turn within $SETTLE_WAIT_MILLIS ms; the newest is used")
                }
                return upright(shot.bitmap, after)
            } catch (e: FrameStream.ClosedException) {
                // Closed under us: by release (fail typed) or by resize (retry on the new stream).
                if (released || stream === current) throw releasedError(e)
            }
        }
    }

    /** The frame turned upright for [t] (the caller owns the result; [frame] is used up). */
    private fun upright(frame: Bitmap, t: ScreenTurn): Bitmap {
        val out = if (t.rotation == 0) frame else {
            val m = Matrix().apply { setRotate(DisplayTurn.uprightDegrees(t.rotation)) }
            Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, m, false).also { if (it !== frame) frame.recycle() }
        }
        val delivered = ScreenSize(out.width, out.height, t.natural.densityDpi) to t.rotation
        if (delivered != lastDelivered) {
            lastDelivered = delivered
            android.util.Log.i(TAG, "display $displayId frame ${out.width}x${out.height} rotation ${t.rotation}")
        }
        return out
    }

    // ---- turning (VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT) ----------------------------------

    /**
     * Reads the display's rotation from the hand and takes it on. Never throws: a rotation that
     * cannot be read keeps the last one (portrait until one was read), logged once.
     */
    private fun refreshTurn(): ScreenTurn {
        val r = try {
            if (released) null else hand.getDisplayRotation(displayId)
        } catch (e: Exception) {
            if (!released && !rotationUnreadable) {
                rotationUnreadable = true
                android.util.Log.w(TAG, "display $displayId rotation not readable; kept ${turnState.rotation}")
            }
            null
        }
        if (r == null) return turnState
        if (!DisplayTurn.valid(r)) {
            android.util.Log.w(TAG, "display $displayId rotation $r is no rotation; kept ${turnState.rotation}")
            return turnState
        }
        val changed: ScreenTurn
        val was: Int
        synchronized(turnLock) {
            val old = turnState
            changed = old.turnedTo(r, SystemClock.uptimeMillis())
            if (changed === old) return old
            was = old.rotation
            turnState = changed
            _size.value = changed.logical
        }
        val l = changed.logical
        android.util.Log.i(TAG, "display $displayId rotation $was -> $r logical ${l.width}x${l.height}")
        frameListeners.forEach { it() } // views draw the frames the new way round
        return changed
    }

    /** At most every [POLL_MILLIS] while frames come, and once after the last one. */
    private fun pollSoon() {
        if (released || !pollScheduled.compareAndSet(false, true)) return
        val wait = (lastPollUptime + POLL_MILLIS - SystemClock.uptimeMillis()).coerceAtLeast(0)
        try {
            turnExecutor.schedule({
                pollScheduled.set(false)
                lastPollUptime = SystemClock.uptimeMillis()
                refreshTurn()
            }, wait, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            pollScheduled.set(false)
        }
    }

    /** Resizes the display; frames of the new size follow shortly. */
    suspend fun resize(width: Int, height: Int, densityDpi: Int) {
        onInput {
            val old = stream
            val next = FrameStream(width, height) { dispatchFrame() }
            try {
                hand.resizeDisplay(displayId, width, height, densityDpi, next.surface)
            } catch (e: Exception) {
                next.close()
                throw e
            }
            stream = next
            synchronized(turnLock) {
                turnState = turnState.copy(natural = ScreenSize(width, height, densityDpi))
                _size.value = turnState.logical
            }
            val l = turnState.logical
            android.util.Log.i(TAG, "display $displayId resized to ${width}x$height@$densityDpi rotation ${turnState.rotation} logical ${l.width}x${l.height}")
            old.close()
        }
    }

    /** Releases the display (its activities are destroyed) and the frame consumer. Idempotent. */
    fun release() {
        if (released) return
        released = true
        _alive.value = false
        runCatching { hand.asBinder().unlinkToDeath(handDeath, 0) }
        inputExecutor.execute {
            try {
                hand.releaseDisplay(displayId)
                HandConnection.ledger?.remove(listOf(displayId))
            } catch (_: Exception) {
                // Hand gone: the platform removed the display; the id stays in the ledger so the
                // next hand can remove any task the window manager kept for it.
            }
            stream.close()
            dispatchFrame() // lets views redraw without the (now gone) picture
            frameListeners.clear()
            agentTouchListeners.clear()
        }
        inputExecutor.shutdown()
        turnExecutor.shutdownNow()
    }

    // ---- internal hooks for VirtualScreenView -----------------------------------------------

    internal val latestFrame: Bitmap? get() = if (released) null else stream.latestBitmap

    internal fun addFrameListener(l: () -> Unit) = frameListeners.add(l)
    internal fun removeFrameListener(l: () -> Unit) = frameListeners.remove(l)
    internal fun addAgentTouchListener(l: (AgentTouch) -> Unit) = agentTouchListeners.add(l)
    internal fun removeAgentTouchListener(l: (AgentTouch) -> Unit) = agentTouchListeners.remove(l)

    /** Forwards one (already mapped) user touch event; fire-and-forget, ordered. */
    internal fun forwardUserMotion(action: Int, downTime: Long, ids: IntArray, coords: FloatArray) {
        if (released) return
        try {
            inputExecutor.execute {
                try {
                    send(action, downTime, ids, coords, agent = false)
                } catch (_: Exception) {
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    private fun dispatchFrame() {
        pollSoon()
        frameListeners.forEach { it() }
    }

    private fun onLost(reason: String) {
        android.util.Log.w("TapirScreen", "display $displayId lost: $reason")
        if (!released) lostToHandDeath = true
        release()
    }

    private fun send(action: Int, downTime: Long, ids: IntArray, coords: FloatArray, agent: Boolean) {
        hand.injectMotion(displayId, action, downTime, ids, coords)
        if (agent) {
            val masked = action and MotionEvent.ACTION_MASK
            val index = if (masked == MotionEvent.ACTION_POINTER_DOWN || masked == MotionEvent.ACTION_POINTER_UP)
                (action and MotionEvent.ACTION_POINTER_INDEX_MASK) shr MotionEvent.ACTION_POINTER_INDEX_SHIFT else 0
            val now = SystemClock.uptimeMillis()
            val touch = AgentTouch(masked, ids[index], coords[2 * index], coords[2 * index + 1], now)
            _agentTouches.tryEmit(touch)
            agentTouchListeners.forEach { it(touch) }
        }
    }

    private suspend fun <T> call(block: () -> T): T = onInput { block() }

    /**
     * Runs [block] on the input thread, with typed failures. Calls racing [release] fail with
     * [HandError.ScreenReleased] in every interleaving: rejected before dispatch (checkAlive),
     * cancelled because release() shut the input executor down while the call was queued or
     * suspended in delay() (kotlinx turns the rejected dispatch into a cancellation of the inner
     * block only), or failing in the hand because the display is already gone. A cancellation of
     * the caller itself is passed through unchanged.
     */
    private suspend fun <T> onInput(block: suspend CoroutineScope.() -> T): T {
        checkAlive()
        try {
            return withContext(inputDispatcher) {
                checkAlive()
                block()
            }
        } catch (e: CancellationException) {
            if (released && currentCoroutineContext().isActive) throw releasedError(e)
            throw e
        } catch (e: HandError.ScreenReleased) {
            throw e
        } catch (e: Throwable) {
            if (released) throw releasedError(e)
            throw HandError.wrap(e)
        }
    }

    private fun releasedError(cause: Throwable? = null) = HandError.ScreenReleased(displayId, lostToHandDeath, cause)

    private fun checkAlive() {
        if (released) throw releasedError()
    }

    private fun pointOn(points: List<PointF>, t: Float): PointF {
        if (points.size == 1) return points[0]
        val pos = t.coerceIn(0f, 1f) * (points.size - 1)
        val i = pos.toInt().coerceAtMost(points.size - 2)
        val f = pos - i
        val a = points[i]
        val b = points[i + 1]
        return PointF(a.x + (b.x - a.x) * f, a.y + (b.y - a.y) * f)
    }

}
