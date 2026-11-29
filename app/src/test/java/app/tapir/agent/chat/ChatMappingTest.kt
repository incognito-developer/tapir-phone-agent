package app.tapir.agent.chat

import app.tapir.agent.BlockLine
import app.tapir.agent.R
import app.tapir.agent.core.AgentMode
import app.tapir.agent.pilot.AppRef
import app.tapir.agent.pilot.HandOverRequest
import app.tapir.agent.pilot.ScreenBlock
import app.tapir.agent.pilot.BrainFailure
import app.tapir.agent.pilot.PauseReason
import app.tapir.agent.pilot.Region
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatMappingTest {
    private val reasons: List<PauseReason> = BrainFailure.entries.map { PauseReason.BrainFailed(it) } + listOf(
        PauseReason.StepLimit, PauseReason.TimeLimit, PauseReason.FailureLimit, PauseReason.TokenBudget,
        PauseReason.Repeating, PauseReason.ScreenTurning, PauseReason.NoAction("x"), PauseReason.Refused("y"), PauseReason.ScreenGone, PauseReason.Interrupted, PauseReason.SecretStep,
        PauseReason.LeftWaiting,
    ) + app.tapir.agent.pilot.SpendLimit.entries.map { PauseReason.SpendingLimit(it) }

    @Test
    fun everyPauseHasItsOwnMessage() {
        for (mode in AgentMode.entries) {
            val res = reasons.map { pauseTextRes(it, mode) }
            assertEquals(reasons.size, res.toSet().size, mode.name)
        }
        assertEquals(R.string.pause_quota, pauseTextRes(PauseReason.BrainFailed(BrainFailure.QUOTA), AgentMode.VIRTUAL_SCREEN))
        assertEquals(R.string.pause_task_interrupted, pauseTextRes(PauseReason.Interrupted, AgentMode.DIRECT_CONTROL))
        assertEquals(R.string.pause_secret_step, pauseTextRes(PauseReason.SecretStep, AgentMode.VIRTUAL_SCREEN))
    }

    @Test
    fun aTaskLeftWaitingSaysTheMinutesAndItsAlertHasItsOwnWords() {
        assertEquals(R.string.pause_left_waiting, pauseTextRes(PauseReason.LeftWaiting, AgentMode.VIRTUAL_SCREEN))
        assertEquals(listOf<Any>(app.tapir.agent.core.AgentWindows.LEFT_WAITING_MINUTES), pauseTextArgs(PauseReason.LeftWaiting))
        assertEquals(3, app.tapir.agent.core.AgentWindows.LEFT_WAITING_MINUTES)
        assertEquals(R.string.alert_left_waiting_title to R.string.alert_left_waiting_text, pauseAlertRes(PauseReason.LeftWaiting))
        assertEquals("left_waiting", app.tapir.agent.records.TaskRecord.pauseCode(PauseReason.LeftWaiting))
        // Every other pause: no arguments, and the alert says what the chat said.
        for (r in reasons.filter { it != PauseReason.LeftWaiting }) {
            assertTrue(pauseTextArgs(r).isEmpty(), r.toString())
            assertNull(pauseAlertRes(r), r.toString())
        }
    }

    @Test
    fun aScreenThatKeptTurningIsSaidInTheModesOwnTerms() {
        assertEquals(R.string.pause_screen_turning, pauseTextRes(PauseReason.ScreenTurning, AgentMode.DIRECT_CONTROL))
        assertEquals(R.string.pause_screen_turning_virtual, pauseTextRes(PauseReason.ScreenTurning, AgentMode.VIRTUAL_SCREEN))
        // Every other reason reads the same in both modes.
        for (r in reasons.filter { it != PauseReason.ScreenTurning }) {
            assertEquals(pauseTextRes(r, AgentMode.DIRECT_CONTROL), pauseTextRes(r, AgentMode.VIRTUAL_SCREEN), r.toString())
        }
        assertEquals("screen_turning", app.tapir.agent.records.TaskRecord.pauseCode(PauseReason.ScreenTurning))
    }

    @Test
    fun theModelsOwnWordsComeWithNoActionAndRefusal() {
        assertEquals("I can't find the button.", pauseModelText(PauseReason.NoAction(" I can't find the button. ")))
        assertEquals("No.", pauseModelText(PauseReason.Refused("No.")))
        assertNull(pauseModelText(PauseReason.NoAction("  ")))
        assertNull(pauseModelText(PauseReason.StepLimit))
    }

    @Test
    fun dollars() {
        assertEquals("0.04", usdText(0.041))
        assertEquals("1.20", usdText(1.2))
        assertEquals("<0.01", usdText(0.004))
        assertEquals("0.50", usdText(0.5, Locale.GERMANY).replace(',', '.'))
    }

    @Test
    fun cropCentresOnTheTargetWithAMargin() {
        // A 100 x 50 button in the middle of a 1000 x 2000 image.
        val r = ConfirmCrop.rect(Region(0.45f, 0.4875f, 0.55f, 0.5125f, 0.5f, 0.5f), 1000, 2000)
        // At least 30 % of the shorter edge both ways; centred on the target.
        assertEquals(CropRect(350, 850, 650, 1150), r)
    }

    @Test
    fun cropOfABigRegionKeepsItsMargin() {
        val r = ConfirmCrop.rect(Region(0.2f, 0.2f, 0.6f, 0.3f, 0.4f, 0.25f), 1000, 2000)
        // 400 px wide region + 50 % each side = 800; 200 px tall + margins = 400.
        assertEquals(800, r.width)
        assertEquals(400, r.height)
    }

    @Test
    fun cropStaysInsideTheImage() {
        val r = ConfirmCrop.rect(Region(0.95f, 0.0f, 1.0f, 0.02f, 0.99f, 0.01f), 1000, 2000)
        assertTrue(r.left >= 0 && r.top >= 0 && r.right <= 1000 && r.bottom <= 2000)
        assertEquals(1000, r.right)
        assertEquals(0, r.top)
    }

    @Test
    fun everyKindOfHandOverHasItsReasonLine() {
        assertEquals(HandOverReason(BlockLine(R.string.handover_reason_secret_step)), HandOverReason.of(HandOverRequest.SecretStep))
        val bank = AppRef("com.example.bank", "Bank")
        assertEquals(HandOverReason(BlockLine(R.string.handover_title_forbidden, "Bank")), HandOverReason.of(HandOverRequest.ForbiddenApp(bank)))
        // The model's own words, trimmed.
        assertEquals(HandOverReason(modelText = "Please scan your fingerprint."), HandOverReason.of(HandOverRequest.Requested("  Please scan your fingerprint. ")))
        // Asked on a blocked screen: the block's line first, then the words.
        assertEquals(
            HandOverReason(BlockLine(R.string.blocked_protected), "Enter the PIN."),
            HandOverReason.of(HandOverRequest.Requested("Enter the PIN.", blockedBy = ScreenBlock.Protected)),
        )
        assertEquals(
            HandOverReason(BlockLine(R.string.blocked_forbidden_app, "Bank")),
            HandOverReason.of(HandOverRequest.Requested(" ", blockedBy = ScreenBlock.ForbiddenApp(bank))),
        )
        assertEquals(HandOverReason(BlockLine(R.string.blocked_unknown_window)), HandOverReason.of(HandOverRequest.Requested("", blockedBy = ScreenBlock.Unidentified)))
        // Nothing to say.
        assertNull(HandOverReason.of(HandOverRequest.Requested("  ")))
    }

    @Test
    fun aReasonLineEndsLikeASentence() {
        assertEquals("Bank is off limits for Tapir.", sentence("Bank is off limits for Tapir"))
        assertEquals("앱이 화면을 보호하고 있어서 볼 수 없어요.", sentence("앱이 화면을 보호하고 있어서 볼 수 없어요 "))
        assertEquals("Done!", sentence("Done!"))
        assertEquals("A step.", sentence("A step."))
        assertEquals("", sentence(" "))
    }
}
