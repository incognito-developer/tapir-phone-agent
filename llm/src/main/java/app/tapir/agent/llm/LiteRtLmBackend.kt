package app.tapir.agent.llm

import app.tapir.agent.llm.core.Accelerator
import app.tapir.agent.llm.core.ChatMessage
import app.tapir.agent.llm.core.EngineCounters
import app.tapir.agent.llm.core.FailureKind
import app.tapir.agent.llm.core.FileFacts
import app.tapir.agent.llm.core.ImageBudgets
import app.tapir.agent.llm.core.LlmFailure
import app.tapir.agent.llm.core.LlmFailureException
import app.tapir.agent.llm.core.ModelFormat
import app.tapir.agent.llm.core.ModelProbe
import app.tapir.agent.llm.core.NativeBackend
import app.tapir.agent.llm.core.NativeConversation
import app.tapir.agent.llm.core.NativeModel
import app.tapir.agent.llm.core.NativeOpenConfig
import app.tapir.agent.llm.core.NativeSink
import app.tapir.agent.llm.core.ReasoningCapability
import app.tapir.agent.llm.core.Role
import app.tapir.agent.llm.core.Sampling
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.BackendType
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.LiteRtLmJniException
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.Modality
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.SamplerConfig
import java.io.File
import java.util.concurrent.CancellationException

/**
 * [NativeBackend] over Google's LiteRT-LM (com.google.ai.edge.litertlm, 0.19.1). Every call
 * arrives on ManagedEngine's single worker thread; LiteRT-LM's own callbacks come from its
 * threads and only forward to the sink.
 *
 * Choices (see the report):
 *  - reasoning: the model's own template variables go into ConversationConfig.extraContext (used
 *    when the prefix is rendered) and into every sendMessageAsync (used when a turn is rendered).
 *    ThinkingConfig is not used: it only sets extra_context["enable_thinking"] and installs a
 *    thought-length constraint, which is exactly the emulation the owner ruled out;
 *  - the file's own chat template is used as is (ConversationConfig.chatTemplate stays null);
 *  - no tools, automaticToolCalling = false: plain text in, plain text out;
 *  - images go before the text (Gallery does the same: the model reads them first);
 *  - a conversation is never closed from a LiteRT-LM callback thread.
 */
internal class LiteRtLmBackend(private val nativeLibraryDir: String) : NativeBackend {
    override val name: String = "LiteRT-LM $VERSION"
    override val formats: Set<ModelFormat> = setOf(ModelFormat.LITERTLM)
    // No NPU dispatch libraries are bundled (they are per-SoC and come from the vendor).
    override val npuAvailable: Boolean = false

    override fun probe(path: String): ModelProbe {
        val info = ModelInfo.from(path)
        try {
            val modalities = info.inputModalities()
            val backends = info.supportedBackends(Modality.TEXT).map {
                when (it) {
                    BackendType.CPU -> Accelerator.CPU
                    BackendType.GPU -> Accelerator.GPU
                    BackendType.NPU -> Accelerator.NPU
                }
            }
            val images = if (modalities.vision) {
                ImageBudgets.offer(FileFacts.visionPatching(File(path)), info.visionSignatureSelection(), info.maxVisionTokenBudget())
            } else {
                ImageBudgets.Offer.NONE
            }
            return ModelProbe(
                vision = modalities.vision,
                audio = modalities.audio,
                maxContextTokens = info.maxContextTokens().takeIf { it > 0 },
                backends = backends,
                // ModelInfo does not expose the chat template: read it from the file ourselves.
                reasoning = FileFacts.reasoning(File(path)) ?: ReasoningCapability.NONE,
                imageTokenBudgets = images.budgets,
                defaultImageTokenBudget = images.default,
            )
        } finally {
            info.close()
        }
    }

    @OptIn(ExperimentalApi::class)
    override fun open(path: String, config: NativeOpenConfig): NativeModel {
        config.cacheDir?.let { File(it).mkdirs() }
        // Read when an Engine is created (process-wide flags): set them for this engine only.
        ExperimentalFlags.enableBenchmark = config.engineCounters
        // The engine's largest image budget: selects which vision graphs it prepares. null = the
        // file's default (Engine.kt passes -1). Also read on every send, see Conv.send.
        ExperimentalFlags.visualTokenBudget = config.imageTokenBudget
        val engineConfig = EngineConfig(
            modelPath = path,
            backend = backendFor(config.accelerator, config.cpuThreads),
            visionBackend = config.visionAccelerator?.let { backendFor(it, config.cpuThreads) },
            audioBackend = null,
            maxNumTokens = config.contextTokens,
            maxNumImages = if (config.visionAccelerator != null) config.maxImages else null,
            cacheDir = config.cacheDir ?: NO_CACHE,
        )
        val engine = Engine(engineConfig)
        try {
            engine.initialize()
        } catch (t: Throwable) {
            runCatching { engine.close() }
            throw t
        }
        return Model(engine, config)
    }

    private fun backendFor(a: Accelerator, threads: Int?): Backend = when (a) {
        Accelerator.CPU -> Backend.CPU(threads)
        Accelerator.GPU -> Backend.GPU()
        Accelerator.NPU -> Backend.NPU(nativeLibraryDir)
    }

    override fun classify(error: Throwable): LlmFailure {
        if (error is LlmFailureException) return error.failure
        if (error is UnsatisfiedLinkError || error is NoClassDefFoundError || error is ExceptionInInitializerError) {
            return LlmFailure(FailureKind.ENGINE_UNAVAILABLE)
        }
        if (error is CancellationException) return LlmFailure(FailureKind.CANCELLED)
        // Native messages may quote input: only the status code is kept.
        val message = (error as? LiteRtLmJniException)?.message ?: error.message ?: ""
        val code = STATUS.find(message)?.groupValues?.get(1)?.toIntOrNull()
        val kind = when {
            error is OutOfMemoryError -> FailureKind.GENERATION_FAILED
            code == RESOURCE_EXHAUSTED || code == OUT_OF_RANGE -> FailureKind.CONTEXT_FULL
            else -> FailureKind.GENERATION_FAILED
        }
        return LlmFailure(kind, nativeCode = code)
    }

    private class Model(private val engine: Engine, private val config: NativeOpenConfig) : NativeModel {
        override fun conversation(
            prefix: List<ChatMessage>,
            sampling: Sampling?,
            templateVariables: Map<String, Any>,
            prefill: Boolean,
        ): NativeConversation {
            val system = prefix.firstOrNull()?.takeIf { it.role == Role.SYSTEM }
            val history = prefix.drop(if (system != null) 1 else 0).map {
                when (it.role) {
                    Role.USER -> Message.user(it.text)
                    Role.MODEL -> Message.model(it.text)
                    Role.SYSTEM -> throw LlmFailureException(FailureKind.INVALID_INPUT)
                }
            }
            val conv = engine.createConversation(
                ConversationConfig(
                    systemInstruction = system?.let { Contents.of(it.text) },
                    initialMessages = history,
                    samplerConfig = sampling?.let { SamplerConfig(it.topK, it.topP, it.temperature, it.seed) },
                    automaticToolCalling = false,
                    extraContext = templateVariables,
                    prefillPrefaceOnInit = prefill && prefix.isNotEmpty(),
                ),
            )
            return Conv(conv, templateVariables, config)
        }

        override fun close() = engine.close()
    }

    private class Conv(
        private val conv: Conversation,
        private val vars: Map<String, Any>,
        private val config: NativeOpenConfig,
    ) : NativeConversation {
        @OptIn(ExperimentalApi::class)
        override fun send(turn: ChatMessage, maxOutputTokens: Int, imageTokenBudget: Int?, sink: NativeSink) {
            val parts = ArrayList<Content>()
            for (img in turn.images) parts += Content.ImageBytes(img.encoded)
            if (turn.text.isNotEmpty()) parts += Content.Text(turn.text)
            val channel = config.thoughtChannel
            // Conversation.sendMessageAsync reads this process-wide flag for the turn (Gemma 4 only).
            // One engine, and every call on the one worker thread, so setting it here is the turn's.
            ExperimentalFlags.visualTokenBudget = imageTokenBudget ?: config.imageTokenBudget
            conv.sendMessageAsync(
                Message.user(Contents.of(parts)),
                object : MessageCallback {
                    override fun onMessage(message: Message) {
                        val answer = message.contents.contents.joinToString("") { (it as? Content.Text)?.text ?: "" }
                        val thought = channel?.let { message.channels[it] } ?: ""
                        if (answer.isNotEmpty() || thought.isNotEmpty()) sink.onChunk(answer, thought)
                    }

                    override fun onDone() = sink.onDone()

                    override fun onError(throwable: Throwable) = sink.onError(throwable, throwable is CancellationException)
                },
                extraContext = vars,
                maxOutputToken = maxOutputTokens,
            )
        }

        override fun cancel() {
            if (conv.isAlive) conv.cancelProcess()
        }

        override fun fork(): NativeConversation = Conv(conv.clone(), vars, config)

        override fun tokenCount(): Int? = if (conv.isAlive) conv.getTokenCount().takeIf { it >= 0 } else null

        @OptIn(ExperimentalApi::class)
        override fun counters(): EngineCounters? {
            if (!conv.isAlive) return null
            val b = conv.getBenchmarkInfo()
            return EngineCounters(
                prefillTokens = b.lastPrefillTokenCount.takeIf { it >= 0 },
                decodeTokens = b.lastDecodeTokenCount.takeIf { it >= 0 },
                prefillTokensPerSecond = b.lastPrefillTokensPerSecond.takeIf { it > 0 },
                decodeTokensPerSecond = b.lastDecodeTokensPerSecond.takeIf { it > 0 },
            )
        }

        override fun close() {
            if (conv.isAlive) conv.close()
        }
    }

    companion object {
        const val VERSION = "0.19.1"
        /** LiteRT-LM's value for "no cache directory". */
        private const val NO_CACHE = ":nocache"
        private val STATUS = Regex("Status Code: (\\d{1,3})\\.")
        private const val OUT_OF_RANGE = 11
        private const val RESOURCE_EXHAUSTED = 8
    }
}
