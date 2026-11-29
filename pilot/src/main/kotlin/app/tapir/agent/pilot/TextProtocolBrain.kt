package app.tapir.agent.pilot

/**
 * A plain text generator: an on-device model without native tool calling. Cancelling the calling
 * coroutine must cancel generation.
 */
interface TextGenerator {
    suspend fun generate(request: TextRequest): TextResult
}

/**
 * @param parts one user turn: text and images, in order.
 * @param thinking let the model reason before answering.
 */
data class TextRequest(
    val system: String,
    val parts: List<Part>,
    val thinking: Boolean,
    val maxOutputTokens: Int,
)

sealed interface TextResult {
    /** [thought]: the model's reasoning, if it was produced separately (logs only). */
    data class Answer(val text: String, val thought: String = "", val usage: TokenUsage = TokenUsage.ZERO) : TextResult

    data class Failed(val failure: BrainFailure, val detail: String? = null) : TextResult
}

/**
 * Lets a [TextGenerator] drive the loop: the tools are described in the system text ([ToolText])
 * and the model's reply is read back into tool calls. A reply without a readable action counts as
 * "no tool call", which the loop retries once with a reminder.
 *
 * [BrainRequest.reasoning] is ignored; [thinking] decides.
 */
class TextProtocolBrain(
    private val generator: TextGenerator,
    override val profile: BrainProfile = ON_DEVICE_PROFILE,
    private val thinking: Boolean = true,
) : Brain {

    override suspend fun call(request: BrainRequest): BrainResult {
        val system = if (request.tools.isEmpty()) request.system else request.system + "\n\n" + ToolText.render(request.tools)
        val parts = request.turns.filter { it.role == Role.USER }.flatMap { it.parts }
        return when (val r = generator.generate(TextRequest(system, parts, thinking, request.maxOutputTokens))) {
            is TextResult.Failed -> BrainResult.Failed(r.failure, r.detail)
            is TextResult.Answer -> {
                // home is read back even where it is not offered (the virtual screen), so the
                // runner answers a habitual one instead of taking it for a reply without an action.
                val known = request.tools.map { it.name }.toSet() + ToolNames.HOME
                val calls = if (request.tools.isEmpty()) emptyList() else ToolText.parse(r.text, known)
                BrainResult.Reply(
                    thought = r.thought,
                    answer = if (calls.isEmpty()) r.text.trim() else "",
                    toolCalls = calls,
                    usage = r.usage,
                    stopReason = if (calls.isEmpty()) StopReason.END_TURN else StopReason.TOOL_USE,
                )
            }
        }
    }

    companion object {
        /**
         * Measured on the phone with Gemma 4 E4B: boxes located 13/13 targets; the current
         * screenshot must come first (6/6, versus 2/6 second); thinking on (outcome checks 5/5,
         * versus 2/5 off). About 4k tokens of context (about 280 per image), hence the short rules,
         * a small log budget and little conversation history.
         */
        val ON_DEVICE_PROFILE = BrainProfile(
            coordinates = CoordinateConvention.BOX_1000,
            currentScreenshotFirst = true,
            screenshots = 2,
            compactPrompt = true,
            logBudgetChars = 1_200,
            keepRecentLogLines = 4,
            historyEntries = 4,
        )
    }
}
