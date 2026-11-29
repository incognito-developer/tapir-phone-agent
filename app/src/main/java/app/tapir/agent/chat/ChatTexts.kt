package app.tapir.agent.chat

import android.content.Context
import app.tapir.agent.BlockLine
import app.tapir.agent.R
import app.tapir.agent.brain.toReason
import app.tapir.agent.chatLine
import app.tapir.agent.core.BlockReason
import app.tapir.agent.pointsAtSmallWindowsOption
import app.tapir.agent.statusLine
import app.tapir.agent.text
import app.tapir.agent.brain.OpenProblem
import app.tapir.agent.core.ActionProblem
import app.tapir.agent.core.AgentMode
import app.tapir.agent.core.AgentWindows
import app.tapir.agent.notices.AlertText
import app.tapir.agent.core.ProblemTexts
import app.tapir.agent.core.ScreenCloseCause
import app.tapir.agent.pilot.AppAccess
import app.tapir.agent.pilot.AppRef
import app.tapir.agent.pilot.BrainFailure
import app.tapir.agent.pilot.ConfirmCause
import app.tapir.agent.pilot.ConfirmRequest
import app.tapir.agent.pilot.HandOverRequest
import app.tapir.agent.pilot.PauseReason
import app.tapir.agent.pilot.SpendLimit
import app.tapir.agent.ui.settings.LoginMethod
import java.text.NumberFormat
import java.util.Locale

/**
 * The string for each pause reason (without the model's own text); a few say what to do in
 * [mode]'s own terms. Pure (unit-tested).
 */
internal fun pauseTextRes(reason: PauseReason, mode: AgentMode): Int = when (reason) {
    is PauseReason.BrainFailed -> when (reason.failure) {
        BrainFailure.AUTH -> R.string.pause_auth
        BrainFailure.RATE_LIMITED -> R.string.pause_rate_limited
        BrainFailure.OVERLOADED -> R.string.pause_overloaded
        BrainFailure.NETWORK -> R.string.pause_network
        BrainFailure.BAD_REQUEST -> R.string.pause_bad_request
        BrainFailure.CONTEXT_TOO_LONG -> R.string.pause_context
        BrainFailure.CANCELLED -> R.string.pause_cancelled
        BrainFailure.QUOTA -> R.string.pause_quota
        BrainFailure.MODEL_UNAVAILABLE -> R.string.pause_model_unavailable
        BrainFailure.NOT_CONFIGURED -> R.string.pause_not_configured
    }
    PauseReason.StepLimit -> R.string.pause_steps
    PauseReason.TimeLimit -> R.string.pause_time
    PauseReason.FailureLimit -> R.string.pause_failures
    PauseReason.TokenBudget -> R.string.pause_budget
    is PauseReason.SpendingLimit -> when (reason.limit) {
        SpendLimit.TODAY_TOKENS -> R.string.pause_spend_today_tokens
        SpendLimit.TODAY_MONEY -> R.string.pause_spend_today_money
        SpendLimit.CYCLE_TOKENS -> R.string.pause_spend_cycle_tokens
        SpendLimit.CYCLE_MONEY -> R.string.pause_spend_cycle_money
    }
    PauseReason.Repeating -> R.string.pause_repeating
    PauseReason.ScreenTurning -> if (mode == AgentMode.DIRECT_CONTROL) R.string.pause_screen_turning else R.string.pause_screen_turning_virtual
    is PauseReason.NoAction -> R.string.pause_no_action
    is PauseReason.Refused -> R.string.pause_refused
    PauseReason.ScreenGone -> R.string.pause_screen_gone
    PauseReason.Interrupted -> R.string.pause_task_interrupted
    PauseReason.SecretStep -> R.string.pause_secret_step
    PauseReason.LeftWaiting -> R.string.pause_left_waiting
}

/** The format arguments of [pauseTextRes]'s string (most have none). Pure. */
internal fun pauseTextArgs(reason: PauseReason): List<Any> = when (reason) {
    PauseReason.LeftWaiting -> listOf(AgentWindows.LEFT_WAITING_MINUTES)
    else -> emptyList()
}

/**
 * The system notification's own words for a pause, where they differ from the chat's (the kind's
 * title and the pause text); null: none. Pure.
 */
internal fun pauseAlertRes(reason: PauseReason): Pair<Int, Int>? = when (reason) {
    PauseReason.LeftWaiting -> R.string.alert_left_waiting_title to R.string.alert_left_waiting_text
    else -> null
}

/** The model's own words that come with a pause, shown before Tapir's explanation. */
internal fun pauseModelText(reason: PauseReason): String? = when (reason) {
    is PauseReason.NoAction -> reason.text
    is PauseReason.Refused -> reason.text
    else -> null
}?.trim()?.takeIf { it.isNotEmpty() }

/**
 * The Brain's own description of a failure that paused the task (for a cloud model: the error
 * kind, the HTTP status if the server answered, and the provider's message with the key
 * redacted), cut to [MAX_PAUSE_DETAIL] characters; null when there is none. Pure.
 */
internal fun pauseDetail(reason: PauseReason): String? =
    (reason as? PauseReason.BrainFailed)?.detail?.trim()?.takeIf { it.isNotEmpty() }
        ?.let { if (it.length > MAX_PAUSE_DETAIL) it.take(MAX_PAUSE_DETAIL - 1) + "…" else it }

internal const val MAX_PAUSE_DETAIL = 400

/**
 * Why the screen was handed over, before it is put into words: Tapir's own sentence ([line], with
 * its argument) first, then the model's own words ([modelText]). Direct control's live log keeps
 * it in view while the hand-over waits.
 */
internal data class HandOverReason(val line: BlockLine? = null, val modelText: String? = null) {
    companion object {
        /**
         * The reason line for each kind of hand-over; null: nothing to say (the model asked with an
         * empty message on a screen that was not blocked). Pure (unit-tested).
         *
         * - [HandOverRequest.SecretStep]: that it looks like a sign-in, password or code step.
         * - [HandOverRequest.ForbiddenApp]: the card's title, that the app is off limits for Tapir.
         * - [HandOverRequest.Requested]: the model's message; when the screen was blocked as it
         *   asked, the block's status line before it (as in the card's body: the likely reason,
         *   which the message may not say).
         */
        fun of(request: HandOverRequest): HandOverReason? = when (request) {
            is HandOverRequest.Requested ->
                HandOverReason(request.blockedBy?.let { statusLine(it.toReason()) }, request.message.trim().takeIf { it.isNotEmpty() })
                    .takeIf { it.line != null || it.modelText != null }
            is HandOverRequest.ForbiddenApp -> HandOverReason(BlockLine(R.string.handover_title_forbidden, request.app.label))
            HandOverRequest.SecretStep -> HandOverReason(BlockLine(R.string.handover_reason_secret_step))
        }
    }
}

/** [s] as a sentence: with a full stop unless it already ends like one. Pure. */
internal fun sentence(s: String): String {
    val t = s.trim()
    return if (t.isEmpty() || t.last() in ".!?…。") t else "$t."
}

/** "about $0.04"; very small amounts read "less than $0.01". Pure. */
internal fun usdText(usd: Double, locale: Locale = Locale.US): String =
    if (usd < 0.01) "<0.01" else String.format(locale, "%.2f", usd)

internal class ResourceChatTexts(context: Context, private val problems: ProblemTexts) : ChatTexts {
    private val c = context.applicationContext

    override fun screenClosed(mode: AgentMode, cause: ScreenCloseCause): String? {
        val direct = mode == AgentMode.DIRECT_CONTROL
        return c.getString(
            when (cause) {
                ScreenCloseCause.STOPPED -> if (direct) R.string.chat_direct_stopped else R.string.chat_screen_stopped
                ScreenCloseCause.HAND_LOST -> R.string.chat_screen_lost_hand
                ScreenCloseCause.DISPLAY_LOST -> R.string.chat_screen_lost
                ScreenCloseCause.SERVICE_LOST -> R.string.chat_direct_service_lost
                ScreenCloseCause.OVERLAY_FAILED -> R.string.chat_direct_overlay_failed
                ScreenCloseCause.IDLE -> R.string.chat_direct_idle
                ScreenCloseCause.MODE_CHANGED -> if (direct) R.string.chat_direct_mode_changed else R.string.chat_screen_mode_changed
                // Nothing to say: no task was in progress, or the pause that came with it says it.
                ScreenCloseCause.WINDOWS_CLOSED -> return null
            },
        )
    }

    override fun resumeRefused(problem: ActionProblem) = problems.explain(problem)
    override fun suggestion(mode: AgentMode) =
        c.getString(if (mode == AgentMode.DIRECT_CONTROL) R.string.chat_suggest_direct else R.string.chat_suggest_virtual)
    override fun suggestionAccept(mode: AgentMode) =
        c.getString(if (mode == AgentMode.DIRECT_CONTROL) R.string.chat_suggest_direct_accept else R.string.chat_suggest_virtual_accept)
    override fun suggestionDecline() = c.getString(R.string.chat_suggest_decline)
    override fun modeSwitched(mode: AgentMode) =
        c.getString(if (mode == AgentMode.DIRECT_CONTROL) R.string.chat_switched_direct else R.string.chat_switched_virtual)
    override fun agentError() = c.getString(R.string.chat_agent_error)

    override fun paused(reason: PauseReason, mode: AgentMode, openProblem: OpenProblem?): String {
        val direct = mode == AgentMode.DIRECT_CONTROL
        val ours = when (openProblem) {
            is OpenProblem.NotSetUp -> c.getString(if (direct) R.string.pause_not_set_up_direct else R.string.pause_not_set_up)
            is OpenProblem.Failed -> listOfNotNull(
                openProblem.problem?.let(problems::explain),
                c.getString(if (direct) R.string.pause_screen_failed_direct else R.string.pause_screen_failed),
            ).joinToString(" ")
            null -> c.getString(pauseTextRes(reason, mode), *pauseTextArgs(reason).toTypedArray())
        }
        return listOfNotNull(pauseModelText(reason), ours).joinToString("\n\n")
    }

    override fun pauseAlert(reason: PauseReason): AlertText? =
        pauseAlertRes(reason)?.let { (title, text) -> AlertText(c.getString(title), c.getString(text)) }

    override fun serviceDetail(detail: String) = c.getString(R.string.pause_service_detail, detail)
    override fun continueLabel() = c.getString(R.string.chat_task_continue)
    override fun stopLabel() = c.getString(R.string.chat_task_stop)
    override fun handBackLabel() = c.getString(R.string.chat_hand_back)
    override fun appAccessQuestion(app: AppRef) = c.getString(R.string.access_question, app.label)
    override fun accessLabel(access: AppAccess) = c.getString(
        when (access) {
            AppAccess.ONCE -> R.string.access_once
            AppAccess.CONVERSATION -> R.string.access_conversation
            AppAccess.ALWAYS -> R.string.access_always
            AppAccess.NO -> R.string.access_no
        },
    )
    override fun accessButtonsOnly() = c.getString(R.string.access_buttons_only)

    override fun confirmReason(request: ConfirmRequest): String? = when {
        ConfirmCause.APP_EXTRA_CONFIRM in request.causes ->
            request.app?.let { c.getString(R.string.confirm_reason_extra, it.label) } ?: c.getString(R.string.confirm_reason_extra_any)
        ConfirmCause.RISKY_WORDING in request.causes -> c.getString(R.string.confirm_reason_wording)
        ConfirmCause.MODEL_FLAGGED in request.causes -> c.getString(R.string.confirm_reason_flagged)
        else -> null
    }

    override fun closeOnPhoneQuestion(app: String) = c.getString(R.string.close_on_phone_question, app)
    override fun closeOnPhoneDetail(visibleNow: Boolean?) =
        if (visibleNow == true) c.getString(R.string.close_on_phone_in_front) + " " + c.getString(R.string.close_on_phone_detail)
        else c.getString(R.string.close_on_phone_detail)
    override fun closeOnPhoneApprove() = c.getString(R.string.close_on_phone_approve)
    override fun closeOnPhoneDeny() = c.getString(R.string.close_on_phone_deny)
    override fun confirmTaskNote(app: String) = c.getString(R.string.confirm_task_note, app)
    override fun closeOnPhoneFailed(app: String) = c.getString(R.string.close_on_phone_failed, app)

    override fun handOverTitle(request: HandOverRequest) = when (request) {
        is HandOverRequest.Requested -> c.getString(R.string.handover_title_requested)
        is HandOverRequest.ForbiddenApp -> c.getString(R.string.handover_title_forbidden, request.app.label)
        HandOverRequest.SecretStep -> c.getString(R.string.handover_title_requested)
    }

    override fun handOverBody(request: HandOverRequest, login: LoginMethod, mode: AgentMode): String {
        val what = when (request) {
            is HandOverRequest.Requested -> listOf(
                // Why the model handed over, when the screen was blocked: it is not in its message for sure.
                request.blockedBy?.let { c.text(statusLine(it.toReason())) + "." }.orEmpty(),
                request.message.trim(),
                c.getString(if (login == LoginMethod.LoginApp) R.string.handover_login_app else R.string.handover_login_manual),
            ).filter { it.isNotEmpty() }.joinToString("\n\n")
            is HandOverRequest.ForbiddenApp -> c.getString(R.string.handover_body_forbidden, request.app.label)
            // Its own text already says what to tap when done.
            HandOverRequest.SecretStep -> return c.getString(R.string.handover_body_secret_step)
        }
        val how = c.getString(if (mode == AgentMode.DIRECT_CONTROL) R.string.handover_how_direct else R.string.handover_how_virtual)
        return "$what\n\n$how"
    }

    override fun handOverReason(request: HandOverRequest): String? = HandOverReason.of(request)?.let { r ->
        listOfNotNull(r.line?.let { sentence(c.text(it)) }, r.modelText).joinToString(" ")
    }

    override fun screenBlocked(reason: BlockReason): String {
        val line = c.text(chatLine(reason))
        if (!reason.pointsAtSmallWindowsOption) return line
        val hint = c.getString(R.string.chat_blocked_small_hint, c.getString(R.string.levels_small_windows_title), c.getString(R.string.levels_title))
        return "$line\n\n$hint"
    }

    override fun usage(tokens: Long, estimatedUsd: Double?): String {
        val n = NumberFormat.getIntegerInstance().format(tokens)
        return if (estimatedUsd != null) c.getString(R.string.usage_tokens_cost, n, usdText(estimatedUsd)) else c.getString(R.string.usage_tokens, n)
    }

    override fun returnFailed(packageName: String?): String {
        val label = packageName?.let { p ->
            runCatching { c.packageManager.getApplicationLabel(c.packageManager.getApplicationInfo(p, 0)).toString() }.getOrNull()
        }?.takeIf { it.isNotBlank() }
        return if (label != null) c.getString(R.string.chat_return_failed_app, label) else c.getString(R.string.chat_return_failed)
    }
}
