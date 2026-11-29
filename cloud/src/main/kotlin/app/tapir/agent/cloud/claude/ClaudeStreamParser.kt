package app.tapir.agent.cloud.claude

import app.tapir.agent.cloud.CloudEvent
import app.tapir.agent.cloud.CloudReply
import app.tapir.agent.cloud.NetworkProblem
import app.tapir.agent.cloud.StopReason
import app.tapir.agent.cloud.ToolCall
import app.tapir.agent.cloud.Usage
import app.tapir.agent.cloud.CloudError
import app.tapir.agent.cloud.internal.Attempt
import app.tapir.agent.cloud.internal.Failure
import app.tapir.agent.cloud.internal.Failures
import app.tapir.agent.cloud.internal.ProviderError
import app.tapir.agent.cloud.internal.Redactor
import app.tapir.agent.cloud.internal.SseReader
import app.tapir.agent.cloud.internal.long
import app.tapir.agent.cloud.internal.obj
import app.tapir.agent.cloud.internal.parseObject
import app.tapir.agent.cloud.internal.str
import kotlinx.serialization.json.JsonObject

/**
 * Turns the Messages API event stream (`message_start`, `content_block_*`, `message_delta`,
 * `message_stop`, `ping`, `error`) into a [CloudReply], forwarding deltas to [onEvent].
 * Unknown event and block types are ignored, so new API features don't break parsing.
 */
internal class ClaudeStreamParser(
    private val redactor: Redactor,
    private val onEvent: (CloudEvent) -> Unit,
) {
    /** True once any delta reached the caller; after that a failure must not be retried. */
    var delivered = false
        private set

    private sealed class Block {
        class Text(val sb: StringBuilder = StringBuilder()) : Block()
        class Thinking(val sb: StringBuilder = StringBuilder()) : Block()
        class Tool(val id: String, val name: String, val json: StringBuilder = StringBuilder()) : Block()
    }

    private val blocks = sortedMapOf<Int, Block>()
    private var model: String? = null
    private var usage = LongArray(4) // input, output, cacheRead, cacheWrite
    private var usageSeen = false
    private var stopReason: String? = null
    private var stopDetails: JsonObject? = null
    private var stopped = false

    fun parse(reader: SseReader): Attempt<CloudReply> {
        while (true) {
            val event = reader.next() ?: break
            val data = parseObject(event.data) ?: return fail(Failures.malformed("Invalid JSON in stream"))
            when (event.event ?: data.str("type")) {
                "message_start" -> data.obj("message")?.let { msg ->
                    model = msg.str("model")
                    msg.obj("usage")?.let(::readUsage)
                }
                "content_block_start" -> start(data)
                "content_block_delta" -> delta(data)
                "message_delta" -> {
                    data.obj("delta")?.let { d ->
                        d.str("stop_reason")?.let { stopReason = it }
                        d.obj("stop_details")?.let { stopDetails = it }
                    }
                    data.obj("stop_details")?.let { stopDetails = it }
                    data.obj("usage")?.let(::readUsage)
                }
                "message_stop" -> {
                    stopped = true
                    break
                }
                "error" -> {
                    val err = data.obj("error")
                    val failure = Failures.inStream(
                        ProviderError(err?.str("message")?.let(redactor::redact), err?.str("type"), err?.obj("details")?.str("error_code"), null),
                    )
                    return fail(failure)
                }
                else -> Unit // ping and future event types
            }
        }
        if (!stopped && stopReason == null) {
            return fail(Failure(CloudError.Network(NetworkProblem.ConnectionLost, "The stream ended early"), retryable = true))
        }
        return finish()
    }

    private fun start(data: JsonObject) {
        val index = data.long("index")?.toInt() ?: return
        val block = data.obj("content_block") ?: return
        when (block.str("type")) {
            "text" -> blocks[index] = Block.Text().also { b -> block.str("text")?.let { if (it.isNotEmpty()) appendText(b, it) } }
            "thinking" -> blocks[index] = Block.Thinking().also { b -> block.str("thinking")?.let { if (it.isNotEmpty()) appendThought(b, it) } }
            "tool_use" -> {
                val tool = Block.Tool(block.str("id") ?: "toolu_$index", block.str("name") ?: "")
                blocks[index] = tool
                emit(CloudEvent.ToolCallStarted(tool.id, tool.name))
            }
            // A server-side refusal fallback switched models: tool calls and thinking before
            // the switch belong to the declined attempt (text is kept as continuation context).
            "fallback" -> blocks.headMap(index).entries.removeIf { it.value !is Block.Text }
            else -> Unit // redacted_thinking, server tools, future block types
        }
    }

    private fun delta(data: JsonObject) {
        val block = blocks[data.long("index")?.toInt() ?: return] ?: return
        val delta = data.obj("delta") ?: return
        when (delta.str("type")) {
            "text_delta" -> if (block is Block.Text) delta.str("text")?.let { appendText(block, it) }
            "thinking_delta" -> if (block is Block.Thinking) delta.str("thinking")?.let { appendThought(block, it) }
            "input_json_delta" -> if (block is Block.Tool) delta.str("partial_json")?.let { block.json.append(it) }
            else -> Unit // signature_delta, citations_delta, ...
        }
    }

    private fun appendText(block: Block.Text, text: String) {
        block.sb.append(text)
        if (text.isNotEmpty()) emit(CloudEvent.AnswerDelta(text))
    }

    private fun appendThought(block: Block.Thinking, text: String) {
        block.sb.append(text)
        if (text.isNotEmpty()) emit(CloudEvent.ThoughtDelta(text))
    }

    private fun emit(event: CloudEvent) {
        delivered = true
        onEvent(event)
    }

    private fun readUsage(u: JsonObject) {
        usageSeen = true
        u.long("input_tokens")?.let { usage[0] = it }
        u.long("output_tokens")?.let { usage[1] = it }
        u.long("cache_read_input_tokens")?.let { usage[2] = it }
        u.long("cache_creation_input_tokens")?.let { usage[3] = it }
        onEvent(CloudEvent.UsageSoFar(Usage(usage[0], usage[1], usage[2], usage[3])))
    }

    private fun finish(): Attempt<CloudReply> {
        val stop = when (val raw = stopReason ?: "end_turn") {
            "tool_use" -> StopReason.ToolUse
            "end_turn", "stop_sequence" -> StopReason.EndTurn
            "max_tokens" -> StopReason.MaxTokens
            "refusal" -> StopReason.Refusal(stopDetails?.str("category"), stopDetails?.str("explanation"))
            else -> StopReason.Other(raw)
        }
        val calls = mutableListOf<ToolCall>()
        for (block in blocks.values.filterIsInstance<Block.Tool>()) {
            val text = block.json.toString().ifBlank { "{}" }
            val args = parseObject(text)
            when {
                args != null -> calls += ToolCall(block.id, block.name, args)
                stop is StopReason.MaxTokens || stop is StopReason.Refusal -> Unit // cut off; dropped
                // Without strict tool use the model can send arguments that are not a JSON object;
                // the call is passed on with the problem, so the caller can tell the model.
                else -> calls += ToolCall(block.id, block.name, JsonObject(emptyMap()), Failures.BAD_TOOL_ARGUMENTS)
            }
        }
        val thought = blocks.values.filterIsInstance<Block.Thinking>().map { it.sb.toString() }
            .filter { it.isNotEmpty() }.joinToString("\n\n")
        val answer = blocks.values.filterIsInstance<Block.Text>().joinToString("") { it.sb.toString() }
        val u = if (usageSeen) Usage(usage[0], usage[1], usage[2], usage[3]) else null
        return Attempt.Success(CloudReply(thought, answer, calls, u, stop, model))
    }

    private fun fail(failure: Failure): Attempt<CloudReply> =
        Attempt.Failed(if (delivered) failure.notRetryable() else failure)
}
