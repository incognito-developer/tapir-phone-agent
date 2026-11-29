package app.tapir.agent.cloud.gemini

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
import app.tapir.agent.cloud.internal.bool
import app.tapir.agent.cloud.internal.long
import app.tapir.agent.cloud.internal.obj
import app.tapir.agent.cloud.internal.parseJson
import app.tapir.agent.cloud.internal.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * Accumulates `streamGenerateContent` responses into a [CloudReply]. The docs do not describe the
 * stream itself, so this assumes as little as possible: every `data:` line is one whole
 * GenerateContentResponse (or an array of them, or an error); the parts of `candidates[0]` add
 * up over the chunks (text in pieces, each function call whole in one part); usage and
 * `finishReason` may come on any chunk (the last one seen counts); the reply is complete once a
 * `finishReason` or a `promptFeedback.blockReason` arrived. A plain JSON body (a server that
 * ignored `alt=sse`) is read the same way.
 *
 * Parts marked `thought: true` are dropped (never shown as text). `thoughtSignature` values are
 * not kept: Tapir never sends a model turn back (every step is one new user turn), so no signature
 * is ever owed to the API.
 */
internal class GeminiStreamParser(
    private val redactor: Redactor,
    private val onEvent: (CloudEvent) -> Unit,
) {
    /** True once any delta reached the caller; after that a failure must not be retried. */
    var delivered = false
        private set

    private class Call(val id: String, val name: String, val args: JsonElement?)

    private val answer = StringBuilder()
    private val calls = mutableListOf<Call>()
    private var finishReason: String? = null
    private var finishMessage: String? = null
    private var blockReason: String? = null
    private var usage: Usage? = null

    fun parseStream(reader: SseReader): Attempt<CloudReply> {
        while (true) {
            val event = reader.next() ?: break
            val data = event.data.trim()
            if (data.isEmpty() || data == "[DONE]") continue
            val json = parseJson(data) ?: return fail(Failures.malformed("Invalid JSON in stream"))
            accept(json)?.let { return fail(it) }
        }
        return finish()
    }

    fun parseBody(json: JsonElement): Attempt<CloudReply> {
        accept(json)?.let { return fail(it) }
        return finish()
    }

    /** One response, or an array of them; an error yields its failure. */
    private fun accept(json: JsonElement): Failure? {
        val responses = when (json) {
            is JsonArray -> json.map { it as? JsonObject ?: return Failures.malformed("Unexpected element in response array") }
            is JsonObject -> listOf(json)
            else -> return Failures.malformed("Unexpected JSON in stream")
        }
        for (r in responses) {
            r.obj("error")?.let { return GeminiErrors.failure(null, GeminiErrors.parse(it, redactor), null) }
            acceptResponse(r)
        }
        return null
    }

    private fun acceptResponse(r: JsonObject) {
        r.obj("usageMetadata")?.let(::readUsage)
        r.obj("promptFeedback")?.str("blockReason")?.let { blockReason = it }
        val candidate = r.arr("candidates")?.firstOrNull() as? JsonObject ?: return
        candidate.obj("content")?.arr("parts")?.forEach { p -> (p as? JsonObject)?.let(::acceptPart) }
        candidate.str("finishReason")?.let { finishReason = it }
        candidate.str("finishMessage")?.let { finishMessage = redactor.redact(it) }
    }

    private fun acceptPart(part: JsonObject) {
        if (part.bool("thought") == true) return
        part.str("text")?.let { text ->
            if (text.isNotEmpty()) {
                answer.append(text)
                emit(CloudEvent.AnswerDelta(text))
            }
        }
        part.obj("functionCall")?.let { fc ->
            val name = fc.str("name")?.takeIf { it.isNotEmpty() } ?: return@let
            val id = fc.str("id")?.takeIf { it.isNotEmpty() } ?: "call_${calls.size}"
            calls += Call(id, name, fc["args"])
            emit(CloudEvent.ToolCallStarted(id, name))
        }
    }

    private fun readUsage(u: JsonObject) {
        val prompt = (u.long("promptTokenCount") ?: 0) + (u.long("toolUsePromptTokenCount") ?: 0)
        // promptTokenCount includes the cached part; Usage.inputTokens excludes it.
        val cached = u.long("cachedContentTokenCount") ?: 0
        val output = (u.long("candidatesTokenCount") ?: 0) + (u.long("thoughtsTokenCount") ?: 0)
        usage = Usage((prompt - cached).coerceAtLeast(0), output, cached, 0).also { onEvent(CloudEvent.UsageSoFar(it)) }
    }

    private fun emit(event: CloudEvent) {
        delivered = true
        onEvent(event)
    }

    private fun finish(): Attempt<CloudReply> {
        val reason = finishReason
        val blocked = blockReason
        if (reason == null && blocked == null) {
            return fail(Failure(CloudError.Network(NetworkProblem.ConnectionLost, "The stream ended early"), retryable = true))
        }
        val stop = when {
            reason == null -> StopReason.Refusal(blocked, finishMessage) // the prompt itself was blocked
            reason == "STOP" -> if (calls.isNotEmpty()) StopReason.ToolUse else StopReason.EndTurn
            reason in CUT_OFF -> StopReason.MaxTokens
            reason in DECLINED -> StopReason.Refusal(reason, finishMessage)
            else -> StopReason.Other(reason)
        }
        val toolCalls = mutableListOf<ToolCall>()
        for (c in calls) {
            when (val args = c.args) {
                null, JsonNull -> toolCalls += ToolCall(c.id, c.name, JsonObject(emptyMap()))
                is JsonObject -> toolCalls += ToolCall(c.id, c.name, args)
                else -> if (stop !is StopReason.MaxTokens && stop !is StopReason.Refusal) {
                    // Passed on with the problem, so the caller can tell the model (as for Claude).
                    toolCalls += ToolCall(c.id, c.name, JsonObject(emptyMap()), Failures.BAD_TOOL_ARGUMENTS)
                }
            }
        }
        // The model id comes from the request (Usage is priced by it); `modelVersion` is a version
        // label that need not match the id the user chose and priced.
        return Attempt.Success(CloudReply("", answer.toString(), toolCalls, usage, stop, model = null))
    }

    private fun fail(failure: Failure): Attempt<CloudReply> =
        Attempt.Failed(if (delivered) failure.notRetryable() else failure)

    private companion object {
        /** The output was cut off by a token limit. */
        val CUT_OFF = setOf("MAX_TOKENS", "CONTINUATION")

        /** A safety or policy system stopped the answer. */
        val DECLINED = setOf(
            "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "LANGUAGE",
            "IMAGE_SAFETY", "IMAGE_PROHIBITED_CONTENT", "IMAGE_RECITATION", "ESCALATION", "PUP_LIMITED_DISABLED",
        )
    }
}
