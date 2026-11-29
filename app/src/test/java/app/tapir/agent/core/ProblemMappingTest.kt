package app.tapir.agent.core

import app.tapir.agent.direct.core.DenyCategory
import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.core.Failure
import app.tapir.agent.direct.core.PauseReason
import app.tapir.agent.direct.core.Refusal
import app.tapir.agent.R
import app.tapir.agent.hand.client.HandError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Every direct-control refusal and failure, and every hand error, means something explainable. */
class ProblemMappingTest {
    private val allRefusals: List<Refusal> = listOf(
        Refusal.NoSession, Refusal.SessionAlreadyOpen, Refusal.ServiceNotConnected, Refusal.ScreenOff, Refusal.Locked,
        Refusal.OverlayNotShown, Refusal.UnknownWindow, Refusal.NoWindowAtPoint, Refusal.PanelHasInputFocus,
        Refusal.OutOfBounds, Refusal.StaleSnapshot, Refusal.NoSuchElement(4), Refusal.ElementChanged,
        Refusal.NoFocusedField, Refusal.NotEditable, Refusal.FieldRejectedText, Refusal.PasswordInsertUnsupported,
        Refusal.ActionUnsupported,
    ) + PauseReason.entries.map { Refusal.SessionPaused(it) } +
        DenyCategory.entries.flatMap {
            listOf(Refusal.DeniedWindow("p", it), Refusal.DeniedPackage("p", it), Refusal.TargetDenied("p", it))
        }

    @Test
    fun everyRefusal() {
        val expected = mapOf<Refusal, ActionProblem>(
            Refusal.NoSession to ActionProblem.ScreenGone,
            Refusal.SessionAlreadyOpen to ActionProblem.SessionConflict,
            Refusal.ServiceNotConnected to ActionProblem.ServiceNotRunning,
            Refusal.ScreenOff to ActionProblem.ScreenOff,
            Refusal.Locked to ActionProblem.Locked,
            Refusal.OverlayNotShown to ActionProblem.OverlayNotShown,
            Refusal.UnknownWindow to ActionProblem.UnknownScreen,
            Refusal.NoWindowAtPoint to ActionProblem.NothingThere,
            Refusal.PanelHasInputFocus to ActionProblem.WaitingForYourTyping,
            Refusal.OutOfBounds to ActionProblem.OffScreen,
            Refusal.StaleSnapshot to ActionProblem.ScreenChanged,
            Refusal.NoSuchElement(4) to ActionProblem.NoSuchElement,
            Refusal.ElementChanged to ActionProblem.ElementChanged,
            Refusal.NoFocusedField to ActionProblem.NoFocusedField,
            Refusal.NotEditable to ActionProblem.NotEditable,
            Refusal.FieldRejectedText to ActionProblem.FieldRejectedText,
            Refusal.PasswordInsertUnsupported to ActionProblem.PasswordInsertUnsupported,
            Refusal.ActionUnsupported to ActionProblem.ActionUnsupported,
            Refusal.SessionPaused(PauseReason.USER_TOUCH) to ActionProblem.Paused(PauseCause.YOUR_TOUCH),
            Refusal.SessionPaused(PauseReason.OTHER_INPUT) to ActionProblem.Paused(PauseCause.OTHER_INPUT),
            Refusal.SessionPaused(PauseReason.GESTURE_INTERRUPTED) to ActionProblem.Paused(PauseCause.INTERRUPTED),
            Refusal.SessionPaused(PauseReason.SCREEN_OFF) to ActionProblem.ScreenOff,
            Refusal.SessionPaused(PauseReason.KEYGUARD) to ActionProblem.Locked,
            Refusal.SessionPaused(PauseReason.SERVICE_INTERRUPTED) to ActionProblem.Paused(PauseCause.SERVICE_INTERRUPTED),
            Refusal.SessionPaused(PauseReason.REQUESTED) to ActionProblem.Paused(PauseCause.REQUESTED),
        )
        for (r in allRefusals) {
            val p = problemFor(r)
            when (r) {
                is Refusal.DeniedWindow -> assertEquals(ActionProblem.ProtectedScreen(areaFor(r.category), r.packageName, r.coverable), p)
                is Refusal.DeniedPackage -> assertEquals(ActionProblem.ProtectedApp(areaFor(r.category)), p)
                is Refusal.TargetDenied -> assertEquals(ActionProblem.ProtectedTarget(areaFor(r.category)), p)
                else -> assertEquals(expected[r], p, "$r")
            }
            // Every one has a sentence (and its argument, where it takes one).
            problemTextRes(p)
        }
        assertEquals(expected.size + DenyCategory.entries.size * 3, allRefusals.size)
    }

    @Test
    fun everyDenyCategoryHasItsOwnArea() {
        val areas = DenyCategory.entries.map(::areaFor)
        assertEquals(DenyCategory.entries.size, areas.toSet().size)
        assertEquals(ProtectedArea.TAPIR, areaFor(DenyCategory.TAPIR_OWN))
        assertEquals(ProtectedArea.entries.toSet(), areas.toSet())
    }

    @Test
    fun everyFailure() {
        val expected = mapOf(
            Failure.INVALID_ARGUMENT to ActionProblem.InvalidRequest,
            Failure.GESTURE_REJECTED to ActionProblem.GestureRejected,
            Failure.NODE_ACTION_FAILED to ActionProblem.ActionFailed,
            Failure.GLOBAL_ACTION_FAILED to ActionProblem.ActionFailed,
            Failure.APP_NOT_FOUND to ActionProblem.NotLaunchable,
            Failure.LAUNCH_FAILED to ActionProblem.LaunchFailed,
            Failure.CAPTURE_FAILED to ActionProblem.CaptureFailed,
            Failure.CAPTURE_SECURE_CONTENT to ActionProblem.SecureContent,
            Failure.OVERLAY_FAILED to ActionProblem.OverlayNotShown,
            Failure.INTERNAL to ActionProblem.Failed,
        )
        assertEquals(Failure.entries.toSet(), expected.keys)
        for ((f, p) in expected) assertEquals(p, problemFor(f), "$f")
    }

    @Test
    fun everyPauseReasonAndItsLabel() {
        assertEquals(PauseReason.entries.size, PauseReason.entries.map(::pauseCauseFor).toSet().size)
        // Every cause but Tapir's own screen comes from the module; that one is the core's hold.
        assertEquals(PauseCause.entries.toSet() - PauseCause.TAPIR_OPENED, PauseReason.entries.map(::pauseCauseFor).toSet())
        for (c in PauseCause.entries) {
            AgentNotification.pauseLabel(c)
            problemTextRes(problemForPause(c))
        }
        assertEquals(ActionProblem.Locked, problemForPause(PauseCause.LOCKED))
        assertEquals(ActionProblem.ScreenOff, problemForPause(PauseCause.SCREEN_OFF))
        assertEquals(ActionProblem.Paused(PauseCause.YOUR_TOUCH), problemForPause(PauseCause.YOUR_TOUCH))
    }

    @Test
    fun resultConversionKeepsValuesAndShapesHideContent() {
        assertEquals(ActionResult.Done(3), DirectResult.Ok("abc").toAction { it.length })
        assertEquals(ActionResult.NotDone(ActionProblem.ScreenChanged), DirectResult.Refused(Refusal.StaleSnapshot).toUnitAction())
        assertEquals(ActionResult.NotDone(ActionProblem.LaunchFailed), DirectResult.Failed(Failure.LAUNCH_FAILED, "detail").toUnitAction())
        assertEquals("refused(DeniedWindow)", DirectResult.Refused(Refusal.DeniedWindow("com.secret.bank", DenyCategory.SENSITIVE_HANDLER)).shape())
        assertEquals("failed(LAUNCH_FAILED)", DirectResult.Failed(Failure.LAUNCH_FAILED, "secret detail").shape())
    }

    @Test
    fun problemsWithAnArgumentHaveOne() {
        assertNotNull(argumentRes(ActionProblem.Paused(PauseCause.OTHER_INPUT)))
        for (a in ProtectedArea.entries) {
            assertEquals(areaRes(a), argumentRes(ActionProblem.ProtectedScreen(a)))
            assertEquals(areaRes(a), argumentRes(ActionProblem.ProtectedApp(a)))
            assertEquals(areaRes(a), argumentRes(ActionProblem.ProtectedTarget(a)))
        }
        assertNull(argumentRes(ActionProblem.Locked))
        assertNull(argumentRes(ActionProblem.NotAvailable))
        assertEquals(ProtectedArea.entries.size, ProtectedArea.entries.map(::areaRes).toSet().size)
    }

    @Test
    fun everyHandErrorIsTyped() {
        val cases = listOf(
            HandError.ScreenReleased(7, handDied = false) to ActionProblem.ScreenGone,
            HandError.HandNotAlive("gone") to ActionProblem.ScreenGone,
            HandError.UnknownDisplay("x") to ActionProblem.ScreenGone,
            HandError.LaunchRefused("x") to ActionProblem.LaunchRefused(),
            HandError.LaunchRefused("x visible=true") to ActionProblem.LaunchRefused(visibleOnMain = true),
            HandError.PackageNotLaunchable("x") to ActionProblem.NotLaunchable,
            HandError.UnsupportedText("x") to ActionProblem.TextNotTypeable,
            HandError.BadArgument("x") to ActionProblem.InvalidRequest,
            HandError.CallerNotAllowed("x") to ActionProblem.Failed,
            HandError.PlatformFailure("x") to ActionProblem.Failed,
            HandError.DisplayCreationFailed("x") to ActionProblem.Failed,
            HandError.Unknown(99, "x") to ActionProblem.Failed,
            HandError.StaleReading("x") to ActionProblem.ScreenChanged,
            HandError.ElementChanged("x") to ActionProblem.ElementChanged,
            HandError.NoSuchElement("x") to ActionProblem.NoSuchElement,
            HandError.NoFocusedField("x") to ActionProblem.NoFocusedField,
            HandError.FieldRejectedText("x") to ActionProblem.FieldRejectedText,
            HandError.UiAutomationBusy("x") to ActionProblem.ScreenReadingBusy,
            HandError.UiAutomationUnavailable("x") to ActionProblem.ScreenReadingUnavailable,
            HandError.ScreenDenied("denied: category=PERMISSIONS package=com.google.android.permissioncontroller") to
                ActionProblem.ProtectedScreen(ProtectedArea.PERMISSIONS, "com.google.android.permissioncontroller"),
            HandError.ScreenDenied("denied: category=PERMISSIONS") to ActionProblem.ProtectedScreen(ProtectedArea.PERMISSIONS),
            HandError.ScreenDenied("denied: category=UNKNOWN_WINDOW") to ActionProblem.UnknownScreen,
            // Fails closed: no category, or one this app does not know.
            HandError.ScreenDenied(null) to ActionProblem.UnknownScreen,
            HandError.ScreenDenied("denied: category=SOMETHING_NEW package=x") to ActionProblem.UnknownScreen,
            IllegalArgumentException("bad coordinates") to ActionProblem.InvalidRequest,
            // No message matching: an unrelated exception saying "refused" is just a failure.
            IllegalStateException("LaunchRefused") to ActionProblem.Failed,
        )
        for ((e, p) in cases) {
            assertEquals(p, problemForHandFailure(e), e.javaClass.simpleName)
            problemTextRes(p)
        }
    }

    @Test
    fun theHandsDenialsUseDirectControlsAreas() {
        // Every hand category has its own area, explained with the same sentence direct control uses.
        val hand = app.tapir.agent.hand.elements.DenyCategory.entries
        assertEquals(hand.size, hand.map(::areaForHand).toSet().size)
        for (c in hand) {
            val p = problemForHandFailure(HandError.ScreenDenied("denied: category=${c.name} package=p"))
            assertEquals(ActionProblem.ProtectedScreen(areaForHand(c), "p"), p)
            assertEquals(R.string.problem_protected_screen, problemTextRes(p))
        }
        // A protected window on the agent screen is the very problem (so the very sentence) that the
        // same window gives in direct control.
        for (c in hand) {
            val direct = DenyCategory.entries.firstOrNull { it.name == c.name } ?: continue
            assertEquals(
                problemFor(Refusal.DeniedWindow("p", direct)),
                problemForHandFailure(HandError.ScreenDenied("denied: category=${c.name} package=p")),
                c.name,
            )
        }
        assertEquals(problemFor(Refusal.UnknownWindow), problemForHandFailure(HandError.ScreenDenied("denied: category=UNKNOWN_WINDOW")))
        assertEquals(ProtectedArea.ACCOUNTS, areaForHand(app.tapir.agent.hand.elements.DenyCategory.ACCOUNTS_CREDENTIALS))
        assertEquals(ProtectedArea.INSTALLER, areaForHand(app.tapir.agent.hand.elements.DenyCategory.PACKAGE_INSTALLER))
    }

    @Test
    fun onlyStaleAndMovedSayReadAgain() {
        val again = setOf<ActionProblem>(ActionProblem.ScreenChanged, ActionProblem.ElementChanged)
        for (p in listOf(ActionProblem.ScreenChanged, ActionProblem.ElementChanged, ActionProblem.NoSuchElement,
            ActionProblem.ScreenReadingBusy, ActionProblem.FieldRejectedText, ActionProblem.UnknownScreen,
            ActionProblem.ProtectedScreen(ProtectedArea.SETTINGS))) {
            assertEquals(p in again, p.readAgain, "$p")
        }
    }
}
