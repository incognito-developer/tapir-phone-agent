// Binder interface of the shell-privileged "hand" process (uid 2000, started via app_process).
// The host app and the hand always come from the same APK (the hand's CLASSPATH is the host's
// base.apk), and the minimum supported release is Android 12 (API 31).
//
// Security model (enforced in the hand, see server/HandService.kt):
//  - every transaction is rejected unless Binder.getCallingUid() is the uid of the host package
//    the hand was started for (resolved by the hand from the package name);
//  - every display-scoped operation only works on displays this hand created for this host;
//    input can never be injected into the phone's main display or anyone else's display;
//  - the one call that touches the main display is removeTasksOnMainDisplay: it removes one
//    package's app tasks there (like a Recents swipe) and does nothing else to it;
//  - there is deliberately no "run a shell command" or "start an arbitrary intent" method.
//
// Errors. Every failure crosses binder in one of two forms, nothing else:
//  - SecurityException: only and always ERROR_CALLER_NOT_ALLOWED (the calling uid is not the host).
//  - IllegalArgumentException (ERROR_UNKNOWN_DISPLAY, _PACKAGE_NOT_LAUNCHABLE, _BAD_ARGUMENT,
//    _UNSUPPORTED_TEXT) or IllegalStateException (all other codes) whose message is
//    "[hand-error <code>] <explanation>", <code> being one of the ERROR_* constants below and
//    <explanation> text for logs (not stable). ServiceSpecificException is not used: it is not in
//    the public SDK, so the app could only read its code through a non-SDK field.
// Codes are stable: a code's meaning never changes, new codes get new numbers. The client maps
// both forms (plus DeadObjectException) to app.tapir.agent.hand.client.HandError.
package app.tapir.agent.hand;

import android.view.Surface;

interface IHandService {
    /** Bumped whenever this interface changes; the client checks it on attach. */
    const int PROTOCOL_VERSION = 8;

    /** createDisplay option: keep the soft keyboard off this display (DISPLAY_IME_POLICY_HIDE). */
    const int OPTION_IME_HIDDEN = 1;
    /**
     * createDisplay option: ask for the display to get its own display group and stay unlocked, so
     * apps on it keep running while the phone is locked / its screen is off (needs
     * ADD_TRUSTED_DISPLAY and ADD_ALWAYS_UNLOCKED_DISPLAY; not requested if shell lacks them). The
     * platform may still put the display in the main group: read the outcome back with
     * getDisplayGroupId / isDisplayAlwaysUnlocked.
     */
    const int OPTION_ALWAYS_UNLOCKED = 2;

    // ---- error codes ("[hand-error <code>] ..." messages, see the header) -------------------

    /** A code the client does not know (newer hand) or an unexpected exception in the client. */
    const int ERROR_UNKNOWN = 0;
    /** The display id is not one this hand created in this session (or was already released). */
    const int ERROR_UNKNOWN_DISPLAY = 1;
    /**
     * Launch refused: the activity reuses existing tasks (singleTask/singleInstance...) and the
     * package already has a task on the main display, which the launch would pull onto ours.
     * Since protocol 6 the message ends in " visible=true" or " visible=false" when the hand could
     * tell whether that task is visible on the main display right now (omitted otherwise). The
     * host may then ask the user and call removeTasksOnMainDisplay.
     */
    const int ERROR_LAUNCH_REFUSED_TASK_ON_DEFAULT_DISPLAY = 2;
    /** Package not installed for the host's user, or has no (exported) launchable activity. */
    const int ERROR_PACKAGE_NOT_LAUNCHABLE = 3;
    /**
     * The display could not be created, or could not be made safe; in particular the window
     * manager did not confirm "destroy content on removal". Nothing was left behind.
     */
    const int ERROR_DISPLAY_CREATION_FAILED = 4;
    /** The calling uid is not the host's uid. Sent as plain SecurityException, never in coded form. */
    const int ERROR_CALLER_NOT_ALLOWED = 5;
    /** An argument is out of range or malformed (size, dpi, pointer arrays, key code, power keys...). */
    const int ERROR_BAD_ARGUMENT = 6;
    /** injectText: a character cannot be typed with the virtual key map; nothing was typed. */
    const int ERROR_UNSUPPORTED_TEXT = 7;
    /**
     * The platform refused or failed: a hidden API is missing or changed, the input system rejected
     * an event, ActivityManager returned an error, or a system service threw SecurityException.
     */
    const int ERROR_PLATFORM_FAILURE = 8;
    /** Screen reading: UiAutomation could not be created/connected, or accessibility does not report the display's windows. */
    const int ERROR_UI_AUTOMATION_UNAVAILABLE = 9;
    /** Screen reading: another UiAutomation (uiautomator, instrumentation) is connected, or the reader is in use. */
    const int ERROR_UI_AUTOMATION_BUSY = 10;
    /** setFocusedText: no input-focused field on the display. */
    const int ERROR_NO_FOCUSED_FIELD = 11;
    /** The reading is not the display's latest, or something was done on the display since. Read again. */
    const int ERROR_STALE_READING = 12;
    /** The element is no longer where the reading saw it (gone, moved, or a different node). Read again. */
    const int ERROR_ELEMENT_CHANGED = 13;
    /** Text entry: not an editable field, no set-text support, refused, or non-empty password + insert. */
    const int ERROR_FIELD_REJECTED_TEXT = 14;
    /**
     * Reading or acting refused because a window or visible task on the display belongs to a
     * denied package (permission dialogs, package installers, Settings, accessibility or security
     * pages, accounts, Tapir itself) or an app window of unknown package. The message carries
     * "category=<CATEGORY> package=<pkg>" (or "category=UNKNOWN_WINDOW"), never screen text.
     */
    const int ERROR_SCREEN_DENIED = 15;
    /** The reading has no element with that number. */
    const int ERROR_NO_SUCH_ELEMENT = 16;
    /** Never sent by the hand: the client reports it when a VirtualScreen was released (or lost). */
    const int ERROR_SCREEN_RELEASED = 100;
    /** Never sent by the hand: the client reports it when no hand is connected or the hand died. */
    const int ERROR_HAND_NOT_ALIVE = 101;

    // ---- screen reading constants (protocol 4) ----
    const int SCROLL_UP = 0;
    const int SCROLL_DOWN = 1;
    const int SCROLL_LEFT = 2;
    const int SCROLL_RIGHT = 3;
    const int TEXT_MODE_INSERT = 0;
    const int TEXT_MODE_REPLACE = 1;
    const int TEXT_APPLIED = 0;
    const int TEXT_APPLIED_UNVERIFIED = 1;
    const int TEXT_CHANGED_BY_FIELD = 2;
    const int ACTION_PATH_NODE = 0;
    const int ACTION_PATH_COORDINATES = 1;

    int getProtocolVersion();

    /** Process id of the hand (for diagnostics). */
    int getPid();

    /** Build.VERSION.SDK_INT as seen by the hand. */
    int getSdkInt();

    /**
     * Creates a virtual display rendering into [surface] (owned by the caller, typically an
     * ImageReader's surface). [owner] is a caller-side binder: when the caller's process dies
     * the display is released. Returns the new display id.
     * Errors: ERROR_BAD_ARGUMENT, ERROR_DISPLAY_CREATION_FAILED.
     */
    int createDisplay(String name, int width, int height, int densityDpi, in Surface surface,
            int options, IBinder owner);

    /**
     * Resizes a display this hand created and switches it to [surface] (may be the same one).
     * Errors: ERROR_UNKNOWN_DISPLAY, ERROR_BAD_ARGUMENT.
     */
    void resizeDisplay(int displayId, int width, int height, int densityDpi, in Surface surface);

    /**
     * Releases a display: its tasks are removed first, then the display. createDisplay only
     * succeeds once the window manager confirms "destroy content on removal" for the display, so
     * content is not moved to the main display even if this process is killed; tasks the window
     * manager may still keep after such a kill are removed later via removeStrandedTasks.
     * Errors: ERROR_UNKNOWN_DISPLAY.
     */
    void releaseDisplay(int displayId);

    /**
     * Cleanup after an earlier hand died: for each id in [displayIds] (displays the host recorded
     * as created by previous hands) that no longer exists in DisplayManager and is not one of this
     * hand's displays, removes every task the window manager still keeps on it. Live displays,
     * including the main display, are never touched. Returns the display ids that are now gone and
     * hold no tasks (the host can forget them); ids still live or still holding tasks are omitted.
     */
    int[] removeStrandedTasks(in int[] displayIds);

    /** Human-readable flags/IME policy/display group/warnings for a display this hand created. */
    String getDisplayDiagnostics(int displayId);

    /**
     * Launches the package's launcher activity in a new task on the given display.
     * Errors: ERROR_UNKNOWN_DISPLAY, ERROR_PACKAGE_NOT_LAUNCHABLE,
     * ERROR_LAUNCH_REFUSED_TASK_ON_DEFAULT_DISPLAY, ERROR_PLATFORM_FAILURE.
     */
    void launchApp(int displayId, String packageName);

    /**
     * Launches one of the *host app's own* exported activities (class name within the host
     * package) in a new task on the given display. Other packages' components are refused.
     * Errors: as launchApp (ERROR_PACKAGE_NOT_LAUNCHABLE for a missing or unexported class).
     */
    void launchHostActivity(int displayId, String className);

    /**
     * Injects one touchscreen MotionEvent into the display. [action] is a MotionEvent action
     * (including the pointer index bits for POINTER_DOWN/UP), [downTime] uses the
     * SystemClock.uptimeMillis() clock, [pointerIds] has one id per pointer and [coords] holds
     * x0,y0,x1,y1,... in display pixels. Returns false if the input system rejected the event.
     * Errors: ERROR_UNKNOWN_DISPLAY, ERROR_BAD_ARGUMENT.
     */
    boolean injectMotion(int displayId, int action, long downTime, in int[] pointerIds,
            in float[] coords);

    /**
     * Injects one key event (ACTION_DOWN=0 / ACTION_UP=1) into the display. Power, sleep and
     * wakeup keys affect the whole phone and are refused with ERROR_BAD_ARGUMENT.
     */
    boolean injectKey(int displayId, int action, int keyCode, int repeatCount, int metaState);

    /**
     * Types [text] into the focused window of the display as key events. Only characters the
     * virtual key map can produce are supported (no Hangul); if any character is not, nothing is
     * typed. Errors: ERROR_UNKNOWN_DISPLAY, ERROR_UNSUPPORTED_TEXT, ERROR_PLATFORM_FAILURE.
     */
    void injectText(int displayId, String text);

    /** Releases every display and exits the hand process. */
    void shutdown();

    // ---- added in protocol 3 ---------------------------------------------------------------

    /**
     * The display group the display manager reports for [displayId] (DisplayInfo.displayGroupId),
     * or -1 if it cannot be read. Allowed for this hand's displays and for the main display
     * (Display.DEFAULT_DISPLAY), so the caller can compare the two. Errors: ERROR_UNKNOWN_DISPLAY.
     */
    int getDisplayGroupId(int displayId);

    /**
     * True if the display manager reports Display.FLAG_ALWAYS_UNLOCKED for a display this hand
     * created (false also when the flag cannot be read). Errors: ERROR_UNKNOWN_DISPLAY.
     */
    boolean isDisplayAlwaysUnlocked(int displayId);

    /**
     * Idle shutdown: the hand exits once it has had no display and no call for [millis]
     * milliseconds. 0 disables it; otherwise at least 1000. The default comes from the launch
     * command (--idle-timeout) and is 10 minutes. The timer restarts with this call.
     * Errors: ERROR_BAD_ARGUMENT.
     */
    void setIdleTimeoutMillis(long millis);

    /** The current idle timeout in milliseconds (0 = disabled). */
    long getIdleTimeoutMillis();

    // ---- added in protocol 4: screen reading (UiAutomation, this hand's displays only) -------
    //
    // UiAutomation is connected on first use (FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES) and
    // disconnected after 30 s unused, when the last display is released, on shutdown and by
    // disconnectUiAutomation. Only windows of displays this hand created are ever read; the main
    // display is refused before anything is asked. Every call below first checks the display's
    // visible tasks and windows against the deny policy (ERROR_SCREEN_DENIED). Element operations
    // name the reading they refer to and fail with ERROR_STALE_READING once anything was done on
    // the display since (any input, launch, resize, element operation or a newer reading).

    /**
     * Reads the display's elements: an app.tapir.agent.hand.elements.ElementCodec string whose
     * reading id the element operations take. Password fields never carry their text.
     * Errors: UNKNOWN_DISPLAY, SCREEN_DENIED, UI_AUTOMATION_UNAVAILABLE / _BUSY.
     */
    String readScreenElements(int displayId);

    /**
     * Clicks (or long-clicks) element [number] of reading [readingId]: the node action if the node
     * offers it (an editable field is focused first), else a tap at the element's center on this
     * display only. Returns ACTION_PATH_*. Errors: STALE_READING, NO_SUCH_ELEMENT, ELEMENT_CHANGED,
     * SCREEN_DENIED, UI_AUTOMATION_*.
     */
    int tapElement(int displayId, long readingId, int number, boolean longPress);

    /**
     * Scrolls element [number] towards [direction] (SCROLL_*; DOWN = later content): directional
     * or forward/backward node action, else a swipe inside the element on this display only.
     * Returns ACTION_PATH_*. Errors: as tapElement.
     */
    int scrollElement(int displayId, long readingId, int number, int direction);

    /**
     * Sets text in element [number] (TEXT_MODE_INSERT at the cursor / TEXT_MODE_REPLACE); any
     * Unicode. Returns TEXT_*. Errors: as tapElement plus FIELD_REJECTED_TEXT, BAD_ARGUMENT
     * (more than 5000 chars).
     */
    int setElementText(int displayId, long readingId, int number, String text, int mode);

    /** As setElementText, into the display's input-focused field. Errors: NO_FOCUSED_FIELD, FIELD_REJECTED_TEXT, SCREEN_DENIED, UI_AUTOMATION_*. */
    int setFocusedText(int displayId, String text, int mode);

    /**
     * Debuggable hosts only (checked by the hand): windows of the host's own package with exactly
     * one of these titles (at most 8, 1..64 chars) are readable despite the "Tapir itself" rule.
     * An empty array clears them. Errors: BAD_ARGUMENT (also for a non-debuggable host).
     */
    void setTestWindowTitles(in String[] titles);

    /** How UiAutomation was constructed/connected, its state, last error; no screen content. */
    String getUiAutomationDiagnostics();

    /** Disconnects UiAutomation now (it reconnects on the next reading call). */
    void disconnectUiAutomation();

    // ---- added in protocol 5 ---------------------------------------------------------------

    /**
     * Package of the top activity of the topmost visible task on a display this hand created, or
     * null when the display shows no task. Reads the task list only (no screen content, no
     * UiAutomation). Errors: ERROR_UNKNOWN_DISPLAY, ERROR_PLATFORM_FAILURE.
     */
    String getTopPackage(int displayId);

    // ---- added in protocol 6 ---------------------------------------------------------------

    /**
     * Removes every app task of exactly [packageName] on the main display (Display.DEFAULT_DISPLAY)
     * with removeTask, the call behind swiping a task away in Recents: the tasks and their
     * activities go, the app's process is not force-stopped. Only leaf tasks whose component
     * belongs to that package and only root tasks of the standard activity type (never home,
     * recents, assistant or dream tasks); nothing on any other display. For the host's
     * "close it there and open it here" after ERROR_LAUNCH_REFUSED_TASK_ON_DEFAULT_DISPLAY, only
     * after the user agreed (the hand cannot check that; the host must). Returns how many tasks
     * were removed (0: there was none). Waits up to about 1.5 s for them to be gone.
     * Errors: ERROR_BAD_ARGUMENT (blank or malformed name, the host's own package or any Tapir
     * build), ERROR_PLATFORM_FAILURE (the task list cannot be read or told apart, removeTask is
     * missing or refused, or a task is still there after the wait).
     */
    int removeTasksOnMainDisplay(String packageName);

    // ---- added in protocol 7 ---------------------------------------------------------------

    /** editFocusedText ops. [number]: the occurrence for EDIT_REPLACE, the count for LEFT, RIGHT and DELETE. */
    const int EDIT_REPLACE = 0;
    const int EDIT_SELECT_ALL = 1;
    const int EDIT_CURSOR_START = 2;
    const int EDIT_CURSOR_END = 3;
    const int EDIT_CURSOR_LEFT = 4;
    const int EDIT_CURSOR_RIGHT = 5;
    const int EDIT_DELETE = 6;
    /** EDIT_REPLACE occurrences besides 1-based ones: [find] must occur once / every occurrence. */
    const int EDIT_OCCURRENCE_ONLY = 0;
    const int EDIT_OCCURRENCE_ALL = -1;
    /** editFocusedText results (element 0 of the returned array); names as elements.EditResult. */
    const int EDIT_DONE = 0;
    const int EDIT_DONE_UNVERIFIED = 1;
    const int EDIT_CHANGED_BY_FIELD = 2;
    const int EDIT_NOT_FOUND = 3;
    const int EDIT_AMBIGUOUS = 4;
    const int EDIT_NO_SUCH_OCCURRENCE = 5;
    const int EDIT_NOTHING_TO_DELETE = 6;
    const int EDIT_CURSOR_UNKNOWN = 7;
    const int EDIT_SELECTION_UNSUPPORTED = 8;
    /**
     * editFocusedText flags (element 2): whitespace-tolerant match, count stopped at an end, cursor
     * not placed, the field's text read as empty, a delete removed the selection.
     */
    const int EDIT_FLAG_LOOSE_MATCH = 1;
    const int EDIT_FLAG_CLIPPED = 2;
    const int EDIT_FLAG_CURSOR_NOT_PLACED = 4;
    const int EDIT_FLAG_FIELD_EMPTY = 8;
    const int EDIT_FLAG_SELECTION = 16;

    /**
     * Edits the text of the display's input-focused field in place (elements.FieldEdits; characters
     * are grapheme clusters): EDIT_REPLACE [find] (1..5000 chars) with [replacement] (0..5000; empty
     * deletes) at occurrence [number]; EDIT_SELECT_ALL; EDIT_CURSOR_* (LEFT/RIGHT by [number],
     * 1..5000); EDIT_DELETE [number] characters before the cursor, or the selection. Nothing of
     * the field's text is returned or logged: the result is {EDIT_* result, matches, EDIT_FLAG_*}.
     * Errors: BAD_ARGUMENT, NO_FOCUSED_FIELD, FIELD_REJECTED_TEXT (not editable, a password field,
     * no set-text, or the field refused or kept its content), SCREEN_DENIED, UI_AUTOMATION_*.
     */
    int[] editFocusedText(int displayId, int op, String find, String replacement, int number);

    // ---- added in protocol 8 ---------------------------------------------------------------
    //
    // Displays are created with VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT where the release has
    // it: an app that asks for landscape turns the display. Its logical size then turns (what
    // injectMotion coordinates, readScreenElements bounds and the touch fallbacks use); the
    // frames keep the size the display was created with, the picture turned in them
    // (app.tapir.agent.hand.screen.DisplayTurn turns it back).

    /**
     * The rotation of a display this hand created (Surface.ROTATION_0..ROTATION_270) as the
     * display manager reports it now. Not input: readings stay current. Errors: ERROR_UNKNOWN_DISPLAY.
     */
    int getDisplayRotation(int displayId);
}
