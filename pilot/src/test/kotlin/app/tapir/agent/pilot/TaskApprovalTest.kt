package app.tapir.agent.pilot

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * "Approve for this task": the rest of the task's steps in the same app that would be asked about
 * run without asking, except money-moving wording, an app set to be asked at every tap, closing
 * an app on the phone's screen and an unknown app. Kept with the task only.
 */
class TaskApprovalTest {
    private val shop = "com.example.maps" // the fake device's app in front
    private val other = "com.example.chat"

    private fun buy(x: Int = 100, intent: String = "Tap Buy now") = tap(x, 300, intent)

    private fun Harness.covered() = traces.filter { it.startsWith("confirmation: covered") }
    private fun Harness.confirmationLines() = traces.filter { it.startsWith("confirmation: ") }
    private fun FakeDevice.taps() = actions.filter { it.startsWith("tap ") }

    /** Approves the first confirmation for the task, every later one plainly. */
    private fun Harness.approveForTaskFirst() {
        var first = true
        ui.reply = { r -> if (first && r.taskApproval) ConfirmReply.APPROVED_FOR_TASK.also { first = false } else ConfirmReply.APPROVED }
    }

    // ---- the tiers -------------------------------------------------------------------------------

    @Test
    fun moneyMovingWordingIsAlwaysAsked() {
        for (w in listOf("결제", "송금", "이체", "충전", "pay", "pays", "paying", "payment", "payments", "transfer", "transfers", "transferring")) {
            assertTrue(TaskApproval.moneyWording("Tap $w", ""), w)
            assertTrue(TaskApproval.moneyWording("Tap the button", "It is a $w"), "$w in the reason")
            assertTrue(RiskWords.CONFIRM.match("Tap $w") != null, "$w is still asked about at all")
            assertEquals(TaskApproval.Tier.MONEY, TaskApproval.tier(setOf(ConfirmCause.RISKY_WORDING), shop, money = true))
        }
        assertTrue(TaskApproval.moneyWording("결제하기 누르기", ""))
        assertTrue(TaskApproval.moneyWording("Tap PAYMENT", ""))
    }

    @Test
    fun otherConfirmWordingCanBeCovered() {
        for (w in listOf("구매", "주문", "주문하기", "buy", "order", "check out", "checkout", "send", "delete", "install", "subscribe")) {
            assertTrue(RiskWords.CONFIRM.match("Tap $w") != null, w)
            assertFalse(TaskApproval.moneyWording("Tap $w", ""), w)
        }
        // Not about ordering anything, and not about paying: "payday", "repay" are other words.
        assertNull(RiskWords.CONFIRM.match("Scroll in order to see more"))
        assertFalse(TaskApproval.moneyWording("Scroll in order to see more", ""))
        assertFalse(TaskApproval.moneyWording("Open the payday banner", ""))
    }

    @Test
    fun whereTheThirdAnswerIsOffered() {
        fun tier(vararg c: ConfirmCause, pkg: String? = shop, money: Boolean = false) = TaskApproval.tier(c.toSet(), pkg, money)
        assertEquals(TaskApproval.Tier.COVERABLE, tier(ConfirmCause.RISKY_WORDING))
        assertEquals(TaskApproval.Tier.COVERABLE, tier(ConfirmCause.MODEL_FLAGGED))
        assertEquals(TaskApproval.Tier.COVERABLE, tier(ConfirmCause.MODEL_FLAGGED, ConfirmCause.RISKY_WORDING))
        assertEquals(TaskApproval.Tier.MONEY, tier(ConfirmCause.MODEL_FLAGGED, money = true))
        assertEquals(TaskApproval.Tier.ALWAYS, tier(ConfirmCause.RISKY_WORDING, ConfirmCause.APP_EXTRA_CONFIRM))
        assertEquals(TaskApproval.Tier.ALWAYS, tier(ConfirmCause.APP_EXTRA_CONFIRM))
        assertEquals(TaskApproval.Tier.ALWAYS, tier(ConfirmCause.CLOSE_ON_PHONE_SCREEN))
        assertEquals(TaskApproval.Tier.ALWAYS, tier(ConfirmCause.RISKY_WORDING, pkg = null))
        // Covered only once approved for that app, and only where it would be asked at all.
        assertTrue(TaskApproval.covers(setOf(shop), setOf(ConfirmCause.RISKY_WORDING), shop, money = false))
        assertFalse(TaskApproval.covers(setOf(shop), setOf(ConfirmCause.RISKY_WORDING), other, money = false))
        assertFalse(TaskApproval.covers(setOf(shop), setOf(ConfirmCause.RISKY_WORDING), shop, money = true))
        assertFalse(TaskApproval.covers(setOf(shop), setOf(ConfirmCause.APP_EXTRA_CONFIRM), shop, money = false))
        assertFalse(TaskApproval.covers(setOf(shop), emptySet(), shop, money = false))
        assertEquals("model flagged, risky wording", TaskApproval.causesLabel(setOf(ConfirmCause.RISKY_WORDING, ConfirmCause.MODEL_FLAGGED)))
    }

    // ---- in the step loop ------------------------------------------------------------------------

    @Test
    fun aStepApprovedForTheTaskCoversTheNextOnesInTheSameApp() = runTest {
        val h = Harness(this)
        h.approveForTaskFirst()
        h.brain.thenActions(waitCall()).thenActions(buy(100)).thenActions(tap(200, 300, "Tap Check out", "risky" to true, "risk_reason" to "Places the order"))
            .thenActions(buy(300), tap(400, 300, "Tap Order")).thenActions(finishCall())
        h.pilot.send("buy the mug")
        h.settle()
        assertEquals(1, h.ui.confirms.size)
        assertTrue(h.ui.confirms.single().taskApproval)
        assertEquals(4, h.device.taps().size, "the covered ones even ran in one batch")
        assertEquals(
            listOf(
                "confirmation: asked (risky wording; task approval offered)",
                "confirmation: approved for this task",
                "confirmation: covered by the task approval (model flagged, risky wording)",
                "confirmation: covered by the task approval (risky wording)",
                "confirmation: covered by the task approval (risky wording)",
            ),
            h.confirmationLines(),
        )
    }

    @Test
    fun anotherAppIsAskedAgain() = runTest {
        val h = Harness(this)
        h.approveForTaskFirst()
        h.brain.thenActions(waitCall()).thenActions(buy(100)).then { _ ->
            h.device.foreground = other
            actions(buy(200, "Tap Send"))
        }.thenActions(finishCall())
        h.pilot.send("buy and tell them")
        h.settle()
        assertEquals(2, h.ui.confirms.size)
        assertEquals(other, h.ui.confirms[1].app?.packageName)
        assertTrue(h.covered().isEmpty())
    }

    @Test
    fun moneyWordingIsStillAskedAndNotOffered() = runTest {
        val h = Harness(this)
        h.approveForTaskFirst()
        h.brain.thenActions(waitCall()).thenActions(buy(100))
            .thenActions(tap(200, 300, "Tap Pay now"))
            .thenActions(call("type_text", "text" to "5", "intent" to "Type the amount to transfer", "risky" to true, "risk_reason" to "Moves money"))
            .thenActions(finishCall())
        h.pilot.send("buy the mug")
        h.settle()
        assertEquals(3, h.ui.confirms.size)
        assertEquals(listOf(true, false, false), h.ui.confirms.map { it.taskApproval })
        assertTrue("confirmation: asked (risky wording; money wording)" in h.traces)
        assertTrue("confirmation: asked (model flagged; money wording)" in h.traces)
        assertTrue(h.covered().isEmpty())
    }

    @Test
    fun anAppSetToAskAtEveryTapIsStillAsked() = runTest {
        val h = Harness(this)
        h.policy.levels[shop] = AppLevel.EXTRA_CONFIRM
        h.ui.reply = { ConfirmReply.APPROVED_FOR_TASK } // not offered: taken as a plain yes
        h.brain.thenActions(waitCall()).thenActions(buy(100)).thenActions(buy(200)).thenActions(finishCall())
        h.pilot.send("buy the mug")
        h.settle()
        assertEquals(2, h.ui.confirms.size)
        assertTrue(h.ui.confirms.none { it.taskApproval })
        assertEquals(2, h.confirmationLines().count { it == "confirmation: asked (risky wording, app asks at every tap; task approval not offered)" })
        assertEquals(2, h.confirmationLines().count { it == "confirmation: approved" })
        assertTrue(h.covered().isEmpty())
    }

    @Test
    fun aPlainApprovalAndANoAreLogged() = runTest {
        val h = Harness(this)
        var n = 0
        h.ui.approve = { n++ == 0 }
        h.brain.thenActions(waitCall()).thenActions(buy(100)).thenActions(buy(200)).thenActions(finishCall())
        h.pilot.send("buy the mug")
        h.settle()
        assertEquals(
            listOf(
                "confirmation: asked (risky wording; task approval offered)", "confirmation: approved",
                "confirmation: asked (risky wording; task approval offered)", "confirmation: not approved",
            ),
            h.confirmationLines(),
        )
    }

    @Test
    fun aTypedMessageInsteadIsLoggedAsSuch() = runTest {
        val h = Harness(this)
        h.ui.reply = { kotlinx.coroutines.awaitCancellation() }
        h.brain.thenActions(waitCall()).then { _ ->
            actions(buy(100))
        }.thenActions(finishCall())
        h.pilot.send("buy the mug")
        h.settle()
        h.pilot.send("no, wait")
        h.settle()
        assertTrue("confirmation: typed instead" in h.traces, h.traces.toString())
        assertTrue(h.device.taps().isEmpty())
    }

    @Test
    fun aNewTaskStartsWithoutIt() = runTest {
        val h = Harness(this)
        h.approveForTaskFirst()
        h.brain.thenActions(waitCall()).thenActions(buy(100)).thenActions(finishCall())
        h.pilot.send("buy the mug")
        h.settle()
        h.brain.thenActions(waitCall()).thenActions(buy(200)).thenActions(finishCall())
        h.pilot.send("buy another")
        h.settle()
        assertEquals(2, h.ui.confirms.size)
        assertTrue(h.covered().isEmpty())
    }

    @Test
    fun itIsSavedAndRestoredWithTheTask() = runTest {
        val before = Harness(this)
        before.approveForTaskFirst()
        // The script runs out after the approval: the task stops, saved as it was.
        before.brain.thenActions(waitCall()).thenActions(buy(100))
        before.pilot.send("buy the mug")
        before.settle()
        assertEquals(setOf(shop), before.store.saved?.approvedForTask)

        val after = Harness(this, store = before.store) // the process died; same storage
        after.pilot.restore()
        after.settle()
        after.brain.thenActions(waitCall()).thenActions(buy(200)).thenActions(finishCall())
        after.pilot.continueTask()
        after.settle()
        assertTrue(after.ui.confirms.isEmpty())
        assertEquals(1, after.covered().size)
    }

    @Test
    fun theSnapshotKeepsItAndOlderOnesReadWithout() {
        val state = TaskState("buy", emptyList()).apply { approvedForTask += shop }
        val text = state.snapshot().encode()
        assertEquals(setOf(shop), TaskSnapshot.decode(text)?.approvedForTask)
        assertEquals(setOf(shop), TaskState.from(TaskSnapshot.decode(text)!!).approvedForTask)
        val older = text.replace(",\"approvedForTask\":[\"$shop\"]", "")
        assertFalse("approvedForTask" in older)
        assertEquals(emptySet(), TaskSnapshot.decode(older)?.approvedForTask)
    }
}
