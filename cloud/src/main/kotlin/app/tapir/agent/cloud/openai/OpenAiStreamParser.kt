package app.tapir.agent.cloud.openai

import app.tapir.agent.cloud.CloudError
import app.tapir.agent.cloud.CloudEvent
import app.tapir.agent.cloud.CloudReply
import app.tapir.agent.cloud.NetworkProblem
import app.tapir.agent.cloud.StopReason
import app.tapir.agent.cloud.ToolCall
import app.tapir.agent.cloud.Usage
import app.tapir.agent.cloud.internal.Attempt
import app.tapir.agent.cloud.internal.Failure
import app.tapir.agent.cloud.internal.Failures
import app.tapir.agent.cloud.internal.Redactor
import app.tapir.agent.cloud.internal.SseReader
import app.tapir.agent.cloud.internal.arr
import app.tapir.agent.cloud.internal.long
import app.tapir.agent.cloud.internal.obj
import app.tapir.agent.cloud.internal.parseObject
import app.tapir.agent.cloud.internal.str
import kotlinx.serialization.json.JsonObject

/**
 * Accumulates Chat Completions chunks (`choices[0].delta`) into a [CloudReply]: content, reasoning
 * text under `reasoning_content` or `reasoning`, `refusal`, tool-call fragments keyed by `index`
 * (or `id` when a server omits the index), and usage from the final chunk when sent. A
 * non-streamed `chat.completion` body (servers that ignore `stream`) is read the same way.
 */
internal class OpenAiStreamParser(
    private val redactor: Redactor,
    private val onEvent: (CloudEvent) -> Unit,
) {
    var delivered = false
        private set

    private class ToolAcc(var id: String?, val name: StringBuilder = StringBuilder(), val args: StringBuilder = StringBuilder()) {
        var argsObject: JsonObject? = null
        var announced = false
    }

    private val answer = StringBuilder()
    private val thought = StringBuilder()
    private val refusal = StringBuilder()
    private val tools = mutableListOf<ToolAcc>()
    private val byIndex = HashMap<Int, ToolAcc>()
    private var finishReason: String? = null
    private var usage: Usage? = null
    private var model: String? = null

    fun parseStream(reader: SseReader): Attempt<CloudReply> {
        var done = false
        while (true) {
            val event = reader.next() ?: break
            val data = event.data.trim()
            if (data == "[DONE]") {
                done = true
                break
            }
            if (data.isEmpty()) continue
            val chunk = parseObject(data) ?: return fail(Failures.malformed("Invalid JSON in stream"))
            chunkError(chunk)?.let { return fail(it) }
            accept(chunk, "delta")
        }
        if (!done && finishReason == null) {
            return fail(Failure(CloudError.Network(NetworkProblem.ConnectionLost, "The stream ended early"), retryable = true))
        }
        return finish()
    }

    fun parseCompletion(body: JsonObject): Attempt<CloudReply> {
        chunkError(body)?.let { return fail(it) }
        if (body.arr("choices") == null) return fail(Failures.malformed("Completion has no choices"))
        accept(body, "message")
        return finish()
    }

    private fun chunkError(chunk: JsonObject): Failure? {
        if (chunk["error"] == null) return null
        return Failures.inStream(OpenAiErrors.parse(chunk, redactor))
    }

    private fun accept(chunk: JsonObject, deltaKey: String) {
        chunk.str("model")?.let { model = it }
        chunk.obj("usage")?.let { u ->
            val prompt = u.long("prompt_tokens") ?: 0
            val cached = u.obj("prompt_tokens_details")?.long("cached_tokens") ?: 0
            usage = Usage((prompt - cached).coerceAtLeast(0), u.long("completion_tokens") ?: 0, cached, 0)
                .also { onEvent(CloudEvent.UsageSoFar(it)) }
        }
        val choice = chunk.arr("choices")?.firstOrNull() as? JsonObject ?: return
        choice.str("finish_reason")?.let { finishReason = it }
        val delta = choice.obj(deltaKey) ?: return
        delta.str("content")?.let { append(answer, it) { t -> CloudEvent.AnswerDelta(t) } }
        (delta.str("reasoning_content") ?: delta.str("reasoning"))?.let { append(thought, it) { t -> CloudEvent.ThoughtDelta(t) } }
        delta.str("refusal")?.let { refusal.append(it) }
        delta.arr("tool_calls")?.forEach { (it as? JsonObject)?.let(::acceptToolCall) }
    }

    private fun acceptToolCall(tc: JsonObject) {
        val index = tc.long("index")?.toInt()
        val id = tc.str("id")?.takeIf { it.isNotEmpty() }
        val acc = when {
            index != null -> byIndex.getOrPut(index) { ToolAcc(id).also(tools::add) }
            id != null -> tools.firstOrNull { it.id == id } ?: ToolAcc(id).also(tools::add)
            else -> tools.lastOrNull() ?: ToolAcc(null).also(tools::add)
        }
        if (acc.id == null && id != null) acc.id = id
        val fn = tc.obj("function") ?: return
        fn.str("name")?.let { if (acc.name.isEmpty()) acc.name.append(it) }
        when (val a = fn["arguments"]) {
            is JsonObject -> acc.argsObject = a
            else -> fn.str("arguments")?.let { acc.args.append(it) }
        }
        if (!acc.announced && acc.name.isNotEmpty()) {
            acc.announced = true
            if (acc.id == null) acc.id = "call_${tools.indexOf(acc)}"
            emit(CloudEvent.ToolCallStarted(acc.id!!, acc.name.toString()))
        }
    }

    private inline fun append(sb: StringBuilder, text: String, event: (String) -> CloudEvent) {
        if (text.isEmpty()) return
        sb.append(text)
        emit(event(text))
    }

    private fun emit(event: CloudEvent) {
        delivered = true
        onEvent(event)
    }

    private fun finish(): Attempt<CloudReply> {
        val reason = finishReason
        val truncated = reason == "length"
        val calls = mutableListOf<ToolCall>()
        for ((i, acc) in tools.withIndex()) {
            if (acc.name.isEmpty()) continue
            val args = acc.argsObject ?: parseObject(acc.args.toString().ifBlank { "{}" })
            when {
                args != null -> calls += ToolCall(acc.id ?: "call_$i", acc.name.toString(), args)
                truncated || reason == "content_filter" -> Unit
                // Passed on with the problem, so the caller can tell the model (as for Claude).
                else -> calls += ToolCall(acc.id ?: "call_$i", acc.name.toString(), JsonObject(emptyMap()), Failures.BAD_TOOL_ARGUMENTS)
            }
        }
        val refusalText = refusal.toString().takeIf { it.isNotBlank() }
        val stop = when {
            reason == "content_filter" -> StopReason.Refusal("content_filter", refusalText)
            refusalText != null && answer.isEmpty() && calls.isEmpty() -> StopReason.Refusal(null, refusalText)
            truncated -> StopReason.MaxTokens
            calls.isNotEmpty() && (reason == null || reason in setOf("tool_calls", "function_call", "stop")) -> StopReason.ToolUse
            reason == null || reason == "stop" || reason == "end_turn" -> StopReason.EndTurn
            else -> StopReason.Other(reason)
        }
        return Attempt.Success(CloudReply(thought.toString(), answer.toString(), calls, usage, stop, model))
    }

    private fun fail(failure: Failure): Attempt<CloudReply> =
        Attempt.Failed(if (delivered) failure.notRetryable() else failure)
}
