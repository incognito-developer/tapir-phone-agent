package app.tapir.agent.brain

import app.tapir.agent.cloud.CloudClient
import app.tapir.agent.cloud.CloudError
import app.tapir.agent.cloud.CloudEvent
import app.tapir.agent.cloud.CloudReply
import app.tapir.agent.cloud.CloudRequest
import app.tapir.agent.cloud.CloudResult
import app.tapir.agent.cloud.ImageLimits
import app.tapir.agent.cloud.ImageMediaType
import app.tapir.agent.cloud.ModelInfo
import app.tapir.agent.cloud.StopReason as CloudStop
import app.tapir.agent.cloud.CoordinateConvention as CloudCoordinates
import app.tapir.agent.cloud.Part as CloudPart
import app.tapir.agent.cloud.Role as CloudRole
import app.tapir.agent.cloud.ToolSpec as CloudTool
import app.tapir.agent.cloud.Turn as CloudTurn
import app.tapir.agent.pilot.Brain
import app.tapir.agent.pilot.BrainFailure
import app.tapir.agent.pilot.BrainProfile
import app.tapir.agent.pilot.BrainRequest
import app.tapir.agent.pilot.BrainResult
import app.tapir.agent.pilot.CoordinateConvention
import app.tapir.agent.pilot.Part
import app.tapir.agent.pilot.Role
import app.tapir.agent.pilot.StopReason
import app.tapir.agent.pilot.TokenUsage
import app.tapir.agent.pilot.ToolCall
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException

/**
 * A [Brain] over one provider client (Claude, OpenAI, Gemini or an OpenAI-compatible server). The client
 * retries transient failures itself; whatever comes back failed pauses the task with a
 * [BrainFailure] the chat explains.
 *
 * @param reasoning the user's reasoning choice for this model (null: the model's default). Sent
 *   on step calls only: `:pilot` marks those by a non-null [BrainRequest.reasoning]; the summary
 *   call goes without.
 * @param raiseOutputForReasoning Claude and OpenAI count reasoning tokens against the output
 *   limit (Gemini is treated the same), so step calls get [REASONING_OUTPUT_TOKENS] (capped by
 *   the model's own limit).
 */
internal class CloudBrain(
    private val client: CloudClient,
    private val info: ModelInfo,
    private val reasoning: String?,
    private val raiseOutputForReasoning: Boolean,
    private val onUsage: (modelId: String, usage: app.tapir.agent.cloud.Usage) -> Unit = { _, _ -> },
) : Brain {
    override val profile: BrainProfile = CloudMapping.profileFor(info)

    /**
     * A call cut off by the caller (the user took over) still counts what the provider said it
     * used up to the cut ([CloudEvent.UsageSoFar]); nothing is guessed when it said nothing yet.
     */
    override suspend fun call(request: BrainRequest): BrainResult {
        val cloudRequest = CloudMapping.request(request, reasoning, info, raiseOutputForReasoning)
        val soFar = AtomicReference<app.tapir.agent.cloud.Usage?>(null)
        val countCut = { soFar.getAndSet(null)?.let { onUsage(info.id, it) } }
        val r = try {
            client.generate(cloudRequest) { e ->
                when (e) {
                    is CloudEvent.UsageSoFar -> soFar.set(e.usage)
                    is CloudEvent.Retrying -> soFar.set(null)
                    else -> Unit
                }
            }
        } catch (e: CancellationException) {
            countCut()
            throw e
        }
        return when (r) {
            is CloudResult.Ok -> {
                r.value.usage?.let { onUsage(r.value.model ?: info.id, it) }
                CloudMapping.reply(r.value)
            }
            is CloudResult.Err -> {
                // The caller's own cancellation is passed on, never reported as a failure.
                if (r.error is CloudError.Cancelled) {
                    countCut()
                    currentCoroutineContext().ensureActive()
                }
                BrainResult.Failed(CloudMapping.failure(r.error), CloudMapping.detail(r.error))
            }
        }
    }

    override fun toString() = "CloudBrain(${info.id})"

    companion object {
        const val REASONING_OUTPUT_TOKENS = 16_000
    }
}

/** The pure part of [CloudBrain]: request, reply, error and profile mapping. Unit-tested. */
internal object CloudMapping {
    /** Two screenshots per step; coordinates as the model reads them. */
    fun profileFor(info: ModelInfo) = BrainProfile(
        coordinates = when (info.coordinateConvention) {
            CloudCoordinates.ImagePixels -> CoordinateConvention.PIXELS
            CloudCoordinates.Normalized1000 -> CoordinateConvention.NORMALISED_1000
        },
        screenshots = 2,
    )

    fun request(r: BrainRequest, reasoning: String?, info: ModelInfo, raiseOutputForReasoning: Boolean): CloudRequest {
        val step = r.reasoning != null
        return CloudRequest(
            system = r.system,
            // No strict tool use (2026-11-23): Claude refused our 12 strict tools with HTTP 400 "The
            // compiled grammar is too large, which would cause performance issues. Simplify your
            // tool schemas or reduce the number of strict tools." ActionParser checks every argument.
            tools = r.tools.map { CloudTool(it.name, it.description, it.inputSchema, strict = false) },
            turns = r.turns.map { t ->
                CloudTurn(
                    role = if (t.role == Role.USER) CloudRole.User else CloudRole.Assistant,
                    parts = t.parts.map { p ->
                        when (p) {
                            is Part.Text -> CloudPart.Text(p.text, p.endsStablePrefix)
                            is Part.Image -> CloudPart.Image(p.image.bytes, mediaType(p.image.mediaType), p.image.width, p.image.height)
                        }
                    },
                )
            },
            reasoning = if (step) reasoning?.takeIf { id -> info.reasoningOptions.any { it.id == id } } else null,
            maxOutputTokens = outputTokens(r.maxOutputTokens, step, raiseOutputForReasoning, info.maxOutputTokens),
            promptCaching = true,
        )
    }

    fun outputTokens(requested: Int, step: Boolean, raise: Boolean, modelMax: Long?): Int {
        val wanted = if (step && raise) maxOf(requested, CloudBrain.REASONING_OUTPUT_TOKENS) else requested
        val cap = modelMax?.takeIf { it > 0 }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: wanted
        return wanted.coerceAtMost(cap).coerceAtLeast(1)
    }

    fun mediaType(mime: String): ImageMediaType = when (mime.lowercase()) {
        "image/png" -> ImageMediaType.Png
        "image/jpeg", "image/jpg" -> ImageMediaType.Jpeg
        else -> throw IllegalArgumentException("unsupported screenshot type $mime")
    }

    /**
     * A refusal stops the task with the provider's explanation (shown to the user). After a
     * cut-off reply ([CloudStop.MaxTokens]) tool calls may be incomplete, so none are run.
     */
    fun reply(c: CloudReply): BrainResult.Reply {
        val usage = c.usage?.let { TokenUsage(it.inputTokens, it.outputTokens, it.cacheReadTokens, it.cacheWriteTokens) } ?: TokenUsage.ZERO
        val calls = c.toolCalls.map { ToolCall(it.id, it.name, it.arguments, it.argumentsProblem) }
        return when (val s = c.stopReason) {
            is CloudStop.Refusal -> BrainResult.Reply(
                thought = c.thought,
                answer = s.explanation?.takeIf { it.isNotBlank() } ?: c.answer,
                toolCalls = emptyList(),
                usage = usage,
                stopReason = StopReason.REFUSAL,
            )
            CloudStop.MaxTokens -> BrainResult.Reply(c.thought, c.answer, emptyList(), usage, StopReason.MAX_TOKENS)
            CloudStop.ToolUse -> BrainResult.Reply(c.thought, c.answer, calls, usage, StopReason.TOOL_USE)
            CloudStop.EndTurn -> BrainResult.Reply(c.thought, c.answer, calls, usage, if (calls.isEmpty()) StopReason.END_TURN else StopReason.TOOL_USE)
            is CloudStop.Other -> BrainResult.Reply(c.thought, c.answer, calls, usage, StopReason.OTHER)
        }
    }

    fun failure(e: CloudError): BrainFailure = when (e) {
        is CloudError.InvalidKey, is CloudError.PermissionDenied -> BrainFailure.AUTH
        is CloudError.ModelNotFound -> BrainFailure.MODEL_UNAVAILABLE
        is CloudError.RateLimited -> BrainFailure.RATE_LIMITED
        is CloudError.QuotaExceeded -> BrainFailure.QUOTA
        is CloudError.ServerError -> BrainFailure.OVERLOADED
        is CloudError.Network -> BrainFailure.NETWORK
        is CloudError.BadRequest, is CloudError.MalformedResponse -> BrainFailure.BAD_REQUEST
        is CloudError.ContextTooLong -> BrainFailure.CONTEXT_TOO_LONG
        CloudError.Cancelled -> BrainFailure.CANCELLED
    }

    /**
     * For logs and the pause notice: the error's kind, the HTTP status when it came from a
     * response (none: found locally, e.g. a request check, or reported inside the stream), and
     * the client's message (`:cloud` redacts the key out of anything a server sent), cut short.
     */
    fun detail(e: CloudError): String {
        val extra = when (e) {
            is CloudError.ServerError -> (e.httpStatus?.let { " http=$it" } ?: " in-stream") + " overloaded=${e.overloaded}"
            is CloudError.Network -> " ${e.problem}"
            is CloudError.RateLimited -> http(e.httpStatus) + (e.retryAfterMillis?.let { " retryAfter=${it}ms" } ?: "")
            is CloudError.InvalidKey -> http(e.httpStatus)
            is CloudError.PermissionDenied -> http(e.httpStatus)
            is CloudError.ModelNotFound -> http(e.httpStatus)
            is CloudError.QuotaExceeded -> http(e.httpStatus)
            is CloudError.BadRequest -> http(e.httpStatus)
            is CloudError.ContextTooLong -> http(e.httpStatus)
            is CloudError.MalformedResponse, CloudError.Cancelled -> ""
        }
        return "${e.javaClass.simpleName}$extra: ${e.message.take(MAX_DETAIL)}"
    }

    private fun http(status: Int?) = status?.let { " http=$it" } ?: ""

    /** What a screenshot for this model may be at most (null: send it at its size). */
    fun sizeLimits(limits: ImageLimits?): ImageSizing.Limits? = limits?.let {
        ImageSizing.Limits(
            maxLongEdge = it.maxLongEdgePx,
            maxPixels = it.maxVisualTokens.toLong() * ImageSizing.PIXELS_PER_VISUAL_TOKEN,
            maxBytes = it.maxEncodedBytes * 3 / 4, // the limit applies after base64
        )
    }

    private const val MAX_DETAIL = 300
}
