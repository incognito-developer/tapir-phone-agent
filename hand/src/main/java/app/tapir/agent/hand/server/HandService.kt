package app.tapir.agent.hand.server

import android.app.ActivityOptions
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.view.Display
import android.hardware.display.VirtualDisplay
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.content.pm.ApplicationInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import app.tapir.agent.hand.FieldEditWire
import app.tapir.agent.hand.HandProtocol
import app.tapir.agent.hand.IHandService
import app.tapir.agent.hand.elements.DenyList
import app.tapir.agent.hand.elements.ElementCodec
import app.tapir.agent.hand.elements.ElementTreeBuilder
import app.tapir.agent.hand.elements.ScreenDenial
import app.tapir.agent.hand.elements.ScreenPolicy
import app.tapir.agent.hand.elements.TextMode
import app.tapir.agent.hand.elements.TextOutcome
import app.tapir.agent.hand.elements.WindowKind
import app.tapir.agent.hand.screen.DisplayTurn
import app.tapir.agent.hand.server.HandFailure.requireArg
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The hand's binder. Runs in the shell process; binder calls arrive on binder threads.
 *
 * Every transaction is checked against [hostUid] in [onTransact] before it is dispatched, and
 * every display-scoped call is restricted to displays this service created. After that check the
 * calling identity is cleared for the whole dispatch: everything the hand does for a call (window
 * queries, node actions, task lookups, UiAutomation lifecycle, input) runs as the hand itself, so
 * no in-process framework object can record the host's uid (see [HandIdentity]). Failures leave
 * carrying an IHandService.ERROR_* code (see [HandFailure]).
 *
 * Idle shutdown: [onIdle] is called on the main thread once there has been no display and no
 * call for the idle timeout (see [IdlePolicy]); [startIdleWatch] arms it.
 */
internal class HandService(
    private val context: Context,
    private val hostPackage: String,
    private val hostUid: Int,
    private val hostUserId: Int,
    private val mainHandler: Handler,
    initialIdleTimeoutMillis: Long,
    private val onIdle: (timeoutMillis: Long) -> Unit,
    private val onShutdown: () -> Unit,
) : IHandService.Stub() {

    private class HandDisplay(
        val id: Int,
        val display: VirtualDisplay,
        val owner: IBinder,
        val death: IBinder.DeathRecipient,
        val flags: Int,
        val notes: List<String>,
        /** Natural size (as created or resized): the frames' size. */
        @Volatile var width: Int,
        @Volatile var height: Int,
    ) {
        /** The rotation last seen (Surface.ROTATION_*), for the log of its changes. */
        @Volatile var rotation: Int = 0
        @Volatile var rotationUnreadable = false
    }

    private val lock = Any()
    private val displays = HashMap<Int, HandDisplay>()
    private val factory = VirtualDisplayFactory(context)
    private val keyMap: KeyCharacterMap by lazy { KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD) }

    private val lastActivity = AtomicLong(SystemClock.uptimeMillis())
    private val callsInFlight = AtomicInteger()
    @Volatile private var idleTimeoutMillis = initialIdleTimeoutMillis
    private val idleCheck = Runnable { checkIdle() }

    // ---- screen reading (protocol 4) ----
    private val uia = UiAutomationHost(context)
    private val readings = ReadingLedger()
    @Volatile private var testWindowTitles: Set<String> = emptySet()
    @Volatile private var lastReadSummary = "none"
    @Volatile private var lastRelease = "none"
    private val hostDebuggable: Boolean by lazy {
        try {
            HandMain.packageManagerForUser(context, hostUserId).getApplicationInfo(hostPackage, 0).flags and
                ApplicationInfo.FLAG_DEBUGGABLE != 0
        } catch (e: Exception) {
            false
        }
    }
    // Tapir's own packages only; every other app follows the user's level in the app.
    private val denyList: DenyList by lazy { DenyList.standard(hostPackage) }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        val caller = Binder.getCallingUid()
        if (caller != hostUid) {
            Log.w(TAG, "rejected transaction $code from uid $caller (only uid $hostUid is allowed)")
            // IHandService.ERROR_CALLER_NOT_ALLOWED: the one failure sent as SecurityException.
            throw SecurityException("Caller uid $caller is not allowed to use the Tapir hand")
        }
        lastActivity.set(SystemClock.uptimeMillis())
        callsInFlight.incrementAndGet()
        val identity = Binder.clearCallingIdentity()
        try {
            return super.onTransact(code, data, reply, flags)
        } catch (e: RuntimeException) {
            val wire = HandFailure.toWire(e)
            if (wire !== e) Log.w(TAG, "transaction $code failed", e)
            throw wire
        } finally {
            Binder.restoreCallingIdentity(identity)
            lastActivity.set(SystemClock.uptimeMillis())
            callsInFlight.decrementAndGet()
        }
    }

    override fun getProtocolVersion(): Int = IHandService.PROTOCOL_VERSION
    override fun getPid(): Int = Process.myPid()
    override fun getSdkInt(): Int = Build.VERSION.SDK_INT

    override fun createDisplay(
        name: String?, width: Int, height: Int, densityDpi: Int, surface: Surface?, options: Int, owner: IBinder?,
    ): Int {
        requireSize(width, height, densityDpi)
        val target = surface ?: throw HandFailure.badArgument("surface is null")
        val ownerToken = owner ?: throw HandFailure.badArgument("owner token is null")
        val safeName = "tapir:" + (name ?: "screen").filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(40)
        val created = try {
            val turning = factory.create(safeName, width, height, densityDpi, target, options, mainHandler)
            // Fail safe: a display that may turn is only kept if its rotation can be read (else
            // frames, touches and bounds could disagree); otherwise one that never turns, as before.
            if (!turning.rotates || readRotation(turning.display) != null) turning else {
                Log.w(TAG, "display rotation not readable; created again without rotatesWithContent")
                turning.display.release()
                factory.create(safeName, width, height, densityDpi, target, options, mainHandler, rotates = false)
            }
        } catch (e: Exception) {
            Log.e(TAG, "virtual display creation failed", e)
            throw HandFailure.of(IHandService.ERROR_DISPLAY_CREATION_FAILED, "virtual display not created: ${HandFailure.describe(e)}")
        }
        val id = created.display.display.displayId
        val notes = created.notes.toMutableList()
        // Fail closed: nothing may ever be launched on a display whose content could be moved
        // onto the user's main display when it goes away (release, or this process being killed).
        try {
            WindowManagerApi.requireDestroyContentOnRemoval(id)
            notes += "removeContent=DESTROY"
        } catch (e: Throwable) {
            Log.e(TAG, "cannot make display $id destroy its content on removal; releasing it", e)
            created.display.release()
            throw HandFailure.of(IHandService.ERROR_DISPLAY_CREATION_FAILED,
                "display could not be made safe (remove-content mode DESTROY not confirmed): ${HandFailure.describe(e)}")
        }
        try {
            notes += WindowManagerApi.setImeOnDisplay(id, show = options and IHandService.OPTION_IME_HIDDEN == 0)
        } catch (e: Exception) {
            notes += "WARNING: IME policy not applied: $e"
            Log.w(TAG, "IME policy for display $id failed", e)
        }
        val death = IBinder.DeathRecipient {
            Log.i(TAG, "owner of display $id died; releasing it")
            releaseInternal(id)
        }
        // What the platform made of OPTION_ALWAYS_UNLOCKED (requests are not guarantees).
        notes += DisplayInfoApi.describe(id)
        try {
            ownerToken.linkToDeath(death, 0)
        } catch (e: Exception) {
            created.display.release()
            throw HandFailure.of(IHandService.ERROR_DISPLAY_CREATION_FAILED, "caller died while creating display")
        }
        synchronized(lock) {
            displays[id] = HandDisplay(id, created.display, ownerToken, death, created.flags, notes, width, height)
        }
        Log.i(TAG, "created display $id ${width}x$height@$densityDpi flags=0x${created.flags.toString(16)} $notes")
        return id
    }

    override fun resizeDisplay(displayId: Int, width: Int, height: Int, densityDpi: Int, surface: Surface?) {
        requireSize(width, height, densityDpi)
        val d = owned(displayId)
        readings.recordAction(displayId)
        if (surface != null) d.display.surface = surface
        d.display.resize(width, height, densityDpi)
        d.width = width
        d.height = height
        val (lw, lh) = logical(d)
        Log.i(TAG, "display $displayId resized to ${width}x$height@$densityDpi rotation ${d.rotation} logical ${lw}x$lh")
    }

    override fun getDisplayRotation(displayId: Int): Int {
        val d = owned(displayId)
        logical(d)
        return d.rotation
    }

    /** The display's rotation now, or null when the display manager cannot tell. */
    private fun readRotation(display: VirtualDisplay): Int? = try {
        display.display?.rotation?.takeIf(DisplayTurn::valid)
    } catch (e: Exception) {
        null
    }

    /**
     * The display's logical size now (as apps see it: turned while an app holds it turned), with
     * its rotation noted and each change logged. A rotation that cannot be read keeps the last one.
     */
    private fun logical(d: HandDisplay): Pair<Int, Int> {
        val r = readRotation(d.display)
        if (r == null) {
            if (!d.rotationUnreadable) {
                d.rotationUnreadable = true
                Log.w(TAG, "display ${d.id} rotation not readable; kept ${d.rotation}")
            }
        } else if (r != d.rotation) {
            val (lw, lh) = DisplayTurn.logical(d.width, d.height, r)
            Log.i(TAG, "display ${d.id} rotation ${d.rotation} -> $r logical ${lw}x$lh")
            d.rotation = r
        }
        return DisplayTurn.logical(d.width, d.height, d.rotation)
    }

    override fun releaseDisplay(displayId: Int) {
        owned(displayId)
        releaseInternal(displayId)
    }

    override fun removeStrandedTasks(displayIds: IntArray?): IntArray {
        val clean = ArrayList<Int>()
        val dm = context.getSystemService(android.hardware.display.DisplayManager::class.java)
        for (id in displayIds ?: IntArray(0)) {
            if (id == Display.DEFAULT_DISPLAY || id < 0) continue
            if (synchronized(lock) { displays.containsKey(id) }) continue
            if (dm?.getDisplay(id) != null) continue // a live display: not ours to clean
            val tasks = try {
                ActivityTaskApi.taskIdsOnDisplay(id)
            } catch (e: Exception) {
                Log.w(TAG, "listing tasks on dead display $id failed: $e")
                continue
            }
            if (tasks.isNotEmpty()) {
                Log.i(TAG, "removing tasks $tasks stranded on dead display $id")
                if (!ActivityTaskApi.removeAllTasksOnDisplay(id).emptied) continue
            }
            clean += id
        }
        return clean.toIntArray()
    }

    override fun getDisplayDiagnostics(displayId: Int): String {
        val d = owned(displayId)
        val (lw, lh) = logical(d)
        return "display ${d.id} flags=0x${d.flags.toString(16)} sdk=${Build.VERSION.SDK_INT} " +
            d.notes.joinToString(", ") + "; now: " + DisplayInfoApi.describe(d.id) +
            " rotation=${d.rotation} natural=${d.width}x${d.height} logical=${lw}x$lh"
    }

    override fun getDisplayGroupId(displayId: Int): Int {
        if (displayId != Display.DEFAULT_DISPLAY) owned(displayId)
        return DisplayInfoApi.groupId(displayId)
    }

    override fun isDisplayAlwaysUnlocked(displayId: Int): Boolean {
        owned(displayId)
        return DisplayInfoApi.isAlwaysUnlocked(displayId) == true
    }

    override fun setIdleTimeoutMillis(millis: Long) {
        requireArg(HandProtocol.isValidIdleTimeout(millis)) {
            "idle timeout must be 0 or ${HandProtocol.MIN_IDLE_TIMEOUT_MILLIS}..${HandProtocol.MAX_IDLE_TIMEOUT_MILLIS} ms, not $millis"
        }
        idleTimeoutMillis = millis
        Log.i(TAG, if (millis == 0L) "idle shutdown disabled" else "idle timeout set to $millis ms")
        startIdleWatch()
    }

    override fun getIdleTimeoutMillis(): Long = idleTimeoutMillis

    override fun getTopPackage(displayId: Int): String? {
        owned(displayId)
        return try {
            ActivityTaskApi.topPackageOnDisplay(displayId)
        } catch (e: Exception) {
            throw HandFailure.of(IHandService.ERROR_PLATFORM_FAILURE, "cannot read tasks on display $displayId: ${HandFailure.describe(e)}")
        }
    }

    override fun removeTasksOnMainDisplay(packageName: String?): Int {
        requireArg(!packageName.isNullOrBlank() && packageName.matches(Regex("[A-Za-z0-9_.]+"))) { "bad package name" }
        val pkg = packageName!!
        // Never the host itself (nor any Tapir build): the user's own Tapir task stays.
        requireArg(pkg != hostPackage && pkg != DenyList.TAPIR_PREFIX && !pkg.startsWith(DenyList.TAPIR_PREFIX + ".")) {
            "refusing to remove Tapir's own tasks"
        }
        val token = Binder.clearCallingIdentity()
        try {
            val r = try {
                ActivityTaskApi.removePackageTasksOnDisplay(Display.DEFAULT_DISPLAY, pkg)
            } catch (e: Exception) {
                throw HandFailure.of(IHandService.ERROR_PLATFORM_FAILURE, "cannot read or remove tasks on the main display: ${HandFailure.describe(e)}")
            }
            Log.i(TAG, "removed tasks of a package on the main display: $r")
            if (!r.gone) throw HandFailure.of(IHandService.ERROR_PLATFORM_FAILURE, "tasks still on the main display after removal ($r)")
            return r.removed
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    override fun launchApp(displayId: Int, packageName: String?) {
        owned(displayId)
        requireArg(!packageName.isNullOrBlank()) { "packageName is empty" }
        val pm = HandMain.packageManagerForUser(context, hostUserId)
        val intent = pm.getLaunchIntentForPackage(packageName!!)
            ?: throw HandFailure.of(IHandService.ERROR_PACKAGE_NOT_LAUNCHABLE,
                "$packageName is not installed for user $hostUserId or has no launcher activity")
        start(displayId, intent)
    }

    override fun launchHostActivity(displayId: Int, className: String?) {
        owned(displayId)
        requireArg(!className.isNullOrBlank() && className.matches(Regex("[A-Za-z0-9_.$]+"))) { "bad class name" }
        // Only the host's own activities: this is not a general "start any component as shell".
        val component = ComponentName(hostPackage, className!!)
        val info = try {
            HandMain.packageManagerForUser(context, hostUserId).getActivityInfo(component, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            throw HandFailure.of(IHandService.ERROR_PACKAGE_NOT_LAUNCHABLE, "$className is not an activity of $hostPackage")
        }
        if (!info.exported) {
            throw HandFailure.of(IHandService.ERROR_PACKAGE_NOT_LAUNCHABLE,
                "$className must be exported to be started on a virtual display")
        }
        start(displayId, Intent(Intent.ACTION_MAIN).setComponent(component))
    }

    private fun start(displayId: Int, intent: Intent) {
        val component = intent.component
            ?: throw HandFailure.of(IHandService.ERROR_PACKAGE_NOT_LAUNCHABLE, "launch intent has no component")
        val pkg = component.packageName
        val pm = HandMain.packageManagerForUser(context, hostUserId)
        val launchMode = try {
            pm.getActivityInfo(component, 0).launchMode
        } catch (e: PackageManager.NameNotFoundException) {
            throw HandFailure.of(IHandService.ERROR_PACKAGE_NOT_LAUNCHABLE, "${component.flattenToShortString()} not found")
        }
        // singleTask/singleInstance activities reuse their existing task wherever it is; launching
        // one that is open on the main display would pull the user's task onto this display.
        if (launchMode != ActivityInfo.LAUNCH_MULTIPLE && launchMode != ActivityInfo.LAUNCH_SINGLE_TOP &&
            ActivityTaskApi.displayHasTaskOf(Display.DEFAULT_DISPLAY, pkg)
        ) {
            // Whether the user is looking at it right now (for the host's question; not stable text otherwise).
            val visible = runCatching { pkg in ActivityTaskApi.visiblePackagesOnDisplay(Display.DEFAULT_DISPLAY) }.getOrNull()
            throw HandFailure.of(IHandService.ERROR_LAUNCH_REFUSED_TASK_ON_DEFAULT_DISPLAY,
                "$pkg is open on the main display and launches in an existing task; refusing" +
                    if (visible == null) "" else " visible=$visible")
        }
        // MULTIPLE_TASK: always a new task on this display, never an existing one from elsewhere.
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
        readings.recordAction(displayId)
        val token = Binder.clearCallingIdentity()
        try {
            val result = ActivityManagerApi.startActivity(intent, options, hostUserId)
            if (result < 0) {
                throw HandFailure.of(IHandService.ERROR_PLATFORM_FAILURE,
                    "start of ${component.flattenToShortString()} on display $displayId failed with code $result")
            }
            Log.i(TAG, "started ${component.flattenToShortString()} on display $displayId (result $result)")
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    override fun injectMotion(displayId: Int, action: Int, downTime: Long, pointerIds: IntArray?, coords: FloatArray?): Boolean {
        owned(displayId)
        val ids = pointerIds ?: throw HandFailure.badArgument("pointerIds is null")
        val xy = coords ?: throw HandFailure.badArgument("coords is null")
        requireArg(ids.isNotEmpty() && ids.size <= MAX_POINTERS) { "need 1..$MAX_POINTERS pointers" }
        requireArg(xy.size == ids.size * 2) { "coords must hold x,y per pointer" }
        val props = Array(ids.size) { i ->
            MotionEvent.PointerProperties().apply { id = ids[i]; toolType = MotionEvent.TOOL_TYPE_FINGER }
        }
        val pc = Array(ids.size) { i ->
            MotionEvent.PointerCoords().apply { x = xy[2 * i]; y = xy[2 * i + 1]; pressure = 1f; size = 1f }
        }
        val now = SystemClock.uptimeMillis()
        readings.recordAction(displayId)
        val event = MotionEvent.obtain(
            downTime, now, action, ids.size, props, pc, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        try {
            return InputApi.inject(event, displayId)
        } finally {
            event.recycle()
        }
    }

    override fun injectKey(displayId: Int, action: Int, keyCode: Int, repeatCount: Int, metaState: Int): Boolean {
        owned(displayId)
        val problem = KeyRules.problem(action, keyCode, KeyEvent.getMaxKeyCode())
        requireArg(problem == null) { problem.orEmpty() }
        val now = SystemClock.uptimeMillis()
        readings.recordAction(displayId)
        val event = KeyEvent(now, now, action, keyCode, repeatCount, metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        return InputApi.inject(event, displayId)
    }

    override fun injectText(displayId: Int, text: String?) {
        owned(displayId)
        if (text.isNullOrEmpty()) return
        val events = ArrayList<KeyEvent>()
        for ((index, ch) in text.withIndex()) {
            val forChar = keyMap.getEvents(charArrayOf(ch))
                ?: throw HandFailure.of(IHandService.ERROR_UNSUPPORTED_TEXT,
                    "character U+%04X at index %d cannot be typed with the virtual keyboard".format(ch.code, index))
            events += forChar
        }
        readings.recordAction(displayId)
        for (e in events) {
            val now = SystemClock.uptimeMillis()
            val timed = KeyEvent(now, now, e.action, e.keyCode, 0, e.metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
            if (!InputApi.inject(timed, displayId)) {
                throw HandFailure.of(IHandService.ERROR_PLATFORM_FAILURE, "input system rejected key ${e.keyCode}")
            }
        }
    }

    // ---- screen reading ------------------------------------------------------------------------

    override fun readScreenElements(displayId: Int): String {
        val d = owned(displayId)
        val target = readable(displayId)
        val tasks = gateTasks(displayId)
        val policy = policy()
        val t0 = SystemClock.uptimeMillis()
        val token = readings.begin(displayId)
        var settled: WindowSettle.Result? = null
        val (facts, trees) = uia.use { ui ->
            settled = settle(ui, target, tasks)
            ScreenReader.capture(ui, target) { f ->
                policy.checkWindows(f)?.let { throw denied(it) }
                policy.readableWindows(f).map { it.id }.toSet()
            }.also { if (it.first.isNotEmpty()) uia.noteWindowsSeen(displayId) }
        }
        if (facts.isEmpty() && tasks.isNotEmpty()) {
            lastReadSummary = "display=$displayId windows=0 tasks=${tasks.size} settle=${settled ?: "skipped"}"
            throw HandFailure.of(IHandService.ERROR_UI_AUTOMATION_UNAVAILABLE,
                "accessibility reports no windows for display $displayId although it shows ${tasks.size} task package(s)" +
                    (settled?.let { " (waited ${it.waitedMillis} ms, ${it.tries} tries)" } ?: ""))
        }
        val (lw, lh) = logical(d)
        val built = ElementTreeBuilder.build(displayId, lw, lh, trees.orEmpty(), token.readingId)
        val current = readings.record(token, built.elements.elements, built.sources)
        val ms = SystemClock.uptimeMillis() - t0
        // Counts and kinds only: never screen text.
        lastReadSummary = "display=$displayId windows=${facts.size} kinds=${facts.map { it.kind }} " +
            "elements=${built.elements.elements.size} truncated=${built.elements.truncated} ms=$ms current=$current " +
            "settle=${settled ?: "skipped"}"
        Log.i(TAG, "read $lastReadSummary")
        return ElementCodec.encode(built.elements)
    }

    override fun tapElement(displayId: Int, readingId: Long, number: Int, longPress: Boolean): Int {
        val target = readable(displayId)
        val found = lookup(displayId, readingId, number)
        val tasks = gateTasks(displayId)
        val policy = policy()
        readings.recordAction(displayId) // the reading is used up, whatever happens next
        val action = if (longPress) AccessibilityAction.ACTION_LONG_CLICK else AccessibilityAction.ACTION_CLICK
        val path = uia.use { ui ->
            settle(ui, target, tasks)
            ScreenReader.onElement(ui, target, found.source, gate = { f -> policy.checkWindows(f)?.let { throw denied(it) } }) { _, node ->
                val canFocus = !longPress && node.isEditable && ScreenReader.supports(node, AccessibilityAction.ACTION_FOCUS)
                val canAct = ScreenReader.supports(node, action)
                when {
                    !canAct && !canFocus -> IHandService.ACTION_PATH_COORDINATES
                    else -> {
                        if (canFocus) ScreenReader.perform(node, AccessibilityAction.ACTION_FOCUS)
                        if (canAct && !ScreenReader.perform(node, action)) {
                            throw HandFailure.of(IHandService.ERROR_PLATFORM_FAILURE, "the node action failed")
                        }
                        IHandService.ACTION_PATH_NODE
                    }
                }
            }
        } ?: throw elementChanged()
        if (path == IHandService.ACTION_PATH_COORDINATES) {
            val b = found.element.bounds
            tapAt(displayId, b.centerX.toFloat(), b.centerY.toFloat(), if (longPress) 800L else 60L)
        }
        Log.i(TAG, "tapElement display=$displayId #$number long=$longPress path=$path")
        return path
    }

    override fun scrollElement(displayId: Int, readingId: Long, number: Int, direction: Int): Int {
        requireArg(direction in IHandService.SCROLL_UP..IHandService.SCROLL_RIGHT) { "bad scroll direction $direction" }
        val target = readable(displayId)
        val found = lookup(displayId, readingId, number)
        val tasks = gateTasks(displayId)
        val policy = policy()
        readings.recordAction(displayId)
        val directional = when (direction) {
            IHandService.SCROLL_UP -> AccessibilityAction.ACTION_SCROLL_UP
            IHandService.SCROLL_DOWN -> AccessibilityAction.ACTION_SCROLL_DOWN
            IHandService.SCROLL_LEFT -> AccessibilityAction.ACTION_SCROLL_LEFT
            else -> AccessibilityAction.ACTION_SCROLL_RIGHT
        }
        val generic = if (direction == IHandService.SCROLL_DOWN || direction == IHandService.SCROLL_RIGHT)
            AccessibilityAction.ACTION_SCROLL_FORWARD else AccessibilityAction.ACTION_SCROLL_BACKWARD
        val path = uia.use { ui ->
            settle(ui, target, tasks)
            ScreenReader.onElement(ui, target, found.source, gate = { f -> policy.checkWindows(f)?.let { throw denied(it) } }) { _, node ->
                val a = listOf(directional, generic).firstOrNull { ScreenReader.supports(node, it) }
                when {
                    a == null -> IHandService.ACTION_PATH_COORDINATES
                    ScreenReader.perform(node, a) -> IHandService.ACTION_PATH_NODE
                    else -> throw HandFailure.of(IHandService.ERROR_PLATFORM_FAILURE, "the scroll action failed")
                }
            }
        } ?: throw elementChanged()
        if (path == IHandService.ACTION_PATH_COORDINATES) {
            // Content follows the finger: scrolling DOWN (to later content) swipes up.
            val b = found.element.bounds
            val (x1, y1, x2, y2) = when (direction) {
                IHandService.SCROLL_DOWN -> listOf(b.centerX, b.top + b.height * 3 / 4, b.centerX, b.top + b.height / 4)
                IHandService.SCROLL_UP -> listOf(b.centerX, b.top + b.height / 4, b.centerX, b.top + b.height * 3 / 4)
                IHandService.SCROLL_RIGHT -> listOf(b.left + b.width * 3 / 4, b.centerY, b.left + b.width / 4, b.centerY)
                else -> listOf(b.left + b.width / 4, b.centerY, b.left + b.width * 3 / 4, b.centerY)
            }
            swipeOn(displayId, x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), 400)
        }
        Log.i(TAG, "scrollElement display=$displayId #$number dir=$direction path=$path")
        return path
    }

    override fun setElementText(displayId: Int, readingId: Long, number: Int, text: String?, mode: Int): Int {
        val t = checkText(text, mode)
        val target = readable(displayId)
        val found = lookup(displayId, readingId, number)
        val tasks = gateTasks(displayId)
        val policy = policy()
        readings.recordAction(displayId)
        val outcome = uia.use { ui ->
            settle(ui, target, tasks)
            ScreenReader.onElement(ui, target, found.source, gate = { f -> policy.checkWindows(f)?.let { throw denied(it) } }) { _, node ->
                ScreenReader.setText(node, t, textMode(mode))
            }
        } ?: throw elementChanged()
        // Lengths only: never the text.
        Log.i(TAG, "setElementText display=$displayId #$number chars=${t.length} mode=$mode -> $outcome")
        return outcomeCode(outcome)
    }

    override fun setFocusedText(displayId: Int, text: String?, mode: Int): Int {
        val t = checkText(text, mode)
        val target = readable(displayId)
        val tasks = gateTasks(displayId)
        val policy = policy()
        readings.recordAction(displayId)
        val outcome = uia.use { ui ->
            settle(ui, target, tasks)
            ScreenReader.onFocusedField(ui, target, gate = { f ->
                policy.checkWindows(f)?.let { throw denied(it) }
                policy.readableWindows(f).filter { it.kind != WindowKind.INPUT_METHOD }.map { it.id }.toSet()
            }) { _, node -> ScreenReader.setText(node, t, textMode(mode)) }
        } ?: throw HandFailure.of(IHandService.ERROR_NO_FOCUSED_FIELD, "no input-focused field on display $displayId")
        Log.i(TAG, "setFocusedText display=$displayId chars=${t.length} mode=$mode -> $outcome")
        return outcomeCode(outcome)
    }

    override fun editFocusedText(displayId: Int, op: Int, find: String?, replacement: String?, number: Int): IntArray {
        val edit = try {
            FieldEditWire.decode(op, find, replacement, number)
        } catch (e: IllegalArgumentException) {
            throw HandFailure.badArgument(e.message ?: "bad edit")
        }
        val target = readable(displayId)
        val tasks = gateTasks(displayId)
        val policy = policy()
        readings.recordAction(displayId)
        val outcome = uia.use { ui ->
            settle(ui, target, tasks)
            ScreenReader.onFocusedField(ui, target, gate = { f ->
                policy.checkWindows(f)?.let { throw denied(it) }
                policy.readableWindows(f).filter { it.kind != WindowKind.INPUT_METHOD }.map { it.id }.toSet()
            }) { _, node -> ScreenReader.editText(node, edit) }
        } ?: throw HandFailure.of(IHandService.ERROR_NO_FOCUSED_FIELD, "no input-focused field on display $displayId")
        // The op, lengths and counts only: never the field's text or the agent's.
        Log.i(TAG, "editFocusedText display=$displayId ${FieldEditWire.shape(edit)} -> ${outcome.result} matches=${outcome.matches}")
        return FieldEditWire.encode(outcome)
    }

    override fun setTestWindowTitles(titles: Array<out String>?) {
        val list = titles.orEmpty().toList()
        requireArg(list.size <= 8 && list.all { it.length in 1..64 }) { "at most 8 titles of 1..64 chars" }
        requireArg(list.isEmpty() || hostDebuggable) { "test windows are only allowed for a debuggable host" }
        testWindowTitles = list.toSet()
        Log.i(TAG, "test window titles: ${list.size}")
    }

    override fun getUiAutomationDiagnostics(): String =
        uia.diagnostics() + " hostDebuggable=$hostDebuggable testWindows=${testWindowTitles.size} lastRead: $lastReadSummary lastRelease: $lastRelease"

    override fun disconnectUiAutomation() {
        when (uia.disconnect("host")) {
            UiAutomationHost.Teardown.DONE -> Unit
            UiAutomationHost.Teardown.BUSY ->
                throw HandFailure.of(IHandService.ERROR_UI_AUTOMATION_BUSY, "screen reader busy; not disconnected")
            UiAutomationHost.Teardown.FAILED ->
                throw HandFailure.of(IHandService.ERROR_PLATFORM_FAILURE, "UiAutomation is still registered: ${uia.diagnostics()}")
        }
    }

    /**
     * Inside uia.use: the first use of a display on a fresh connection waits (bounded) for window
     * tracking to report its windows; later uses return at once. Null when skipped.
     */
    private fun settle(ui: android.app.UiAutomation, target: ReadableDisplay, tasks: Set<String>): WindowSettle.Result? {
        if (tasks.isEmpty()) return null // nothing on the display to wait for
        return uia.settle(ui, target.id, UiAutomationHost.SETTLE_MAX_MILLIS) { ScreenReader.hasWindows(ui, target) }
    }

    private fun readable(displayId: Int): ReadableDisplay {
        owned(displayId)
        val ids = synchronized(lock) { displays.keys.toSet() }
        return try {
            ReadableDisplay.of(displayId, ids)
        } catch (e: IllegalArgumentException) {
            throw HandFailure.unknownDisplay(displayId)
        }
    }

    private fun policy() = ScreenPolicy(denyList, hostPackage, hostDebuggable, testWindowTitles)

    /** Fails closed: a task list that cannot be read refuses the operation. Returns the packages. */
    private fun gateTasks(displayId: Int): Set<String> {
        val packages = try {
            ActivityTaskApi.visiblePackagesOnDisplay(displayId)
        } catch (e: Exception) {
            throw HandFailure.of(IHandService.ERROR_PLATFORM_FAILURE, "cannot check the display's tasks: ${HandFailure.describe(e)}")
        }
        policy().checkTaskPackages(packages)?.let { throw denied(it) }
        return packages
    }

    private fun denied(d: ScreenDenial): RuntimeException {
        Log.i(TAG, "screen access denied: ${d.describe()}")
        return HandFailure.of(IHandService.ERROR_SCREEN_DENIED, "denied: ${d.describe()}")
    }

    private fun elementChanged() =
        HandFailure.of(IHandService.ERROR_ELEMENT_CHANGED, "the element is no longer where the reading saw it")

    private fun lookup(displayId: Int, readingId: Long, number: Int): ReadingLedger.Lookup.Found =
        when (val l = readings.lookup(displayId, readingId, number)) {
            is ReadingLedger.Lookup.Found -> l
            ReadingLedger.Lookup.Stale -> throw HandFailure.of(IHandService.ERROR_STALE_READING,
                "reading $readingId is not the latest of display $displayId, or the display was acted on since")
            is ReadingLedger.Lookup.NoSuchElement -> throw HandFailure.of(IHandService.ERROR_NO_SUCH_ELEMENT,
                "reading $readingId has no element $number")
        }

    private fun checkText(text: String?, mode: Int): String {
        requireArg(text != null) { "text is null" }
        requireArg(text!!.length <= ScreenReader.MAX_TEXT_CHARS) { "text longer than ${ScreenReader.MAX_TEXT_CHARS} chars" }
        requireArg(mode == IHandService.TEXT_MODE_INSERT || mode == IHandService.TEXT_MODE_REPLACE) { "bad text mode $mode" }
        return text
    }

    private fun textMode(mode: Int) = if (mode == IHandService.TEXT_MODE_REPLACE) TextMode.REPLACE else TextMode.INSERT

    private fun outcomeCode(o: TextOutcome) = when (o) {
        TextOutcome.APPLIED -> IHandService.TEXT_APPLIED
        TextOutcome.APPLIED_UNVERIFIED -> IHandService.TEXT_APPLIED_UNVERIFIED
        TextOutcome.CHANGED_BY_FIELD -> IHandService.TEXT_CHANGED_BY_FIELD
    }

    /** One-finger tap at (x, y) on [displayId] only, clamped to the display (as apps see it). */
    private fun tapAt(displayId: Int, x: Float, y: Float, holdMillis: Long) {
        val (lw, lh) = logical(owned(displayId))
        val (cx, cy) = DisplayTurn.clamp(x, y, lw, lh)
        val down = SystemClock.uptimeMillis()
        pointer(displayId, MotionEvent.ACTION_DOWN, down, cx, cy)
        Thread.sleep(holdMillis)
        pointer(displayId, MotionEvent.ACTION_UP, down, cx, cy)
    }

    /** One-finger swipe on [displayId] only, clamped to the display (as apps see it). */
    private fun swipeOn(displayId: Int, x1: Float, y1: Float, x2: Float, y2: Float, durationMillis: Long) {
        val (lw, lh) = logical(owned(displayId))
        fun cx(v: Float) = DisplayTurn.clamp(v, 0f, lw, lh).first
        fun cy(v: Float) = DisplayTurn.clamp(0f, v, lw, lh).second
        val down = SystemClock.uptimeMillis()
        pointer(displayId, MotionEvent.ACTION_DOWN, down, cx(x1), cy(y1))
        val steps = (durationMillis / 16).toInt().coerceAtLeast(1)
        for (i in 1..steps) {
            Thread.sleep(durationMillis / steps)
            val f = i / steps.toFloat()
            pointer(displayId, MotionEvent.ACTION_MOVE, down, cx(x1 + (x2 - x1) * f), cy(y1 + (y2 - y1) * f))
        }
        pointer(displayId, MotionEvent.ACTION_UP, down, cx(x2), cy(y2))
    }

    private fun pointer(displayId: Int, action: Int, downTime: Long, x: Float, y: Float) {
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
        val pc = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f })
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 1, props, pc, 0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_TOUCHSCREEN, 0)
        try {
            if (!InputApi.inject(event, displayId)) {
                throw HandFailure.of(IHandService.ERROR_PLATFORM_FAILURE, "input system rejected the fallback gesture")
            }
        } finally {
            event.recycle()
        }
    }

    override fun shutdown() {
        Log.i(TAG, "shutdown requested by host")
        // Let the reply to this transaction go out before the process exits.
        mainHandler.postDelayed({ onShutdown() }, 100)
    }

    /** Arms (or re-arms) the idle check with the current timeout; safe from any thread. */
    fun startIdleWatch() {
        lastActivity.set(SystemClock.uptimeMillis())
        mainHandler.removeCallbacks(idleCheck)
        if (idleTimeoutMillis > 0) mainHandler.postDelayed(idleCheck, idleTimeoutMillis)
    }

    private fun checkIdle() {
        val timeout = idleTimeoutMillis
        val count = synchronized(lock) { displays.size }
        val decision = IdlePolicy.decide(SystemClock.uptimeMillis(), lastActivity.get(), timeout, count, callsInFlight.get())
        when {
            decision.exitNow -> {
                Log.i(TAG, "no display and no call for $timeout ms; exiting")
                onIdle(timeout)
            }
            decision.recheckInMillis != null -> mainHandler.postDelayed(idleCheck, decision.recheckInMillis)
        }
    }

    /** Releases everything; safe to call from any thread, more than once. */
    fun releaseAll() {
        val ids = synchronized(lock) { displays.keys.toList() }
        ids.forEach { releaseInternal(it) }
        val teardown = uia.disconnect("shutdown", waitMillis = 2_000)
        // If this fails, the system still drops the registration when this process exits.
        if (teardown != UiAutomationHost.Teardown.DONE) Log.w(TAG, "UiAutomation teardown at shutdown: $teardown; left to process exit")
    }

    private fun releaseInternal(displayId: Int) {
        val d = synchronized(lock) { displays.remove(displayId) } ?: return
        lastActivity.set(SystemClock.uptimeMillis()) // the idle timeout runs from the last release
        readings.forget(displayId)
        uia.forgetDisplay(displayId)
        try {
            d.owner.unlinkToDeath(d.death, 0)
        } catch (_: Exception) {
        }
        // Finish the display's tasks first, so release never depends on removal policy alone.
        val removal = ActivityTaskApi.removeAllTasksOnDisplay(displayId)
        try {
            d.display.release()
        } catch (e: Exception) {
            Log.w(TAG, "release of display $displayId failed", e)
        }
        // Verify: none of the display's tasks may survive it (they would be stranded, see DisplayLedger).
        val survivors = ActivityTaskApi.surviving(removal.taskIds)
        lastRelease = "display=$displayId $removal survivors=${survivors?.size ?: "unknown"}"
        if (survivors != null && survivors.isEmpty()) {
            Log.i(TAG, "released display $displayId ($removal, no task left)")
        } else {
            Log.w(TAG, "released display $displayId ($removal) but tasks remain: ${survivors ?: "cannot verify"}")
        }
        if (synchronized(lock) { displays.isEmpty() } && uia.isConnected) {
            val teardown = uia.disconnect("no displays left", waitMillis = 2_000)
            if (teardown != UiAutomationHost.Teardown.DONE) Log.w(TAG, "UiAutomation teardown after last release: $teardown (retried when idle)")
        }
    }

    private fun owned(displayId: Int): HandDisplay = synchronized(lock) { displays[displayId] }
        ?: throw HandFailure.unknownDisplay(displayId)

    private fun requireSize(width: Int, height: Int, dpi: Int) {
        requireArg(width in 1..MAX_SIZE && height in 1..MAX_SIZE) { "size ${width}x$height out of range" }
        requireArg(dpi in 72..1000) { "densityDpi $dpi out of range" }
    }

    companion object {
        private const val TAG = HandMain.TAG
        private const val MAX_SIZE = 8192
        private const val MAX_POINTERS = 10
    }
}
