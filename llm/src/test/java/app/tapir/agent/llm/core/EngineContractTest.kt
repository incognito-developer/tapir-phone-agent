package app.tapir.agent.llm.core

import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A scripted engine: each turn streams [script] (answer, thought) chunks from its own thread. */
class FakeBackend : NativeBackend {
    override val name = "fake"
    override val formats = setOf(ModelFormat.LITERTLM)
    override var npuAvailable = false

    var probe = ModelProbe(vision = true, audio = false, maxContextTokens = 8192, backends = listOf(Accelerator.GPU, Accelerator.CPU), reasoning = BuiltInModels.E2B.reasoning.copy(source = CapabilitySource.FILE_TEMPLATE))
    val failingAccelerators = HashSet<Accelerator>()
    var script: List<Pair<String, String>> = listOf("Hel" to "", "lo" to "")
    var chunkDelayMillis = 5L
    var openDelayMillis = 0L
    var failTurnWith: Throwable? = null
    /** Thread name of every backend call: must always be the engine's worker. */
    val callThreads: MutableList<String> = Collections.synchronizedList(ArrayList())
    val models = ArrayList<Model>()
    val conversations: MutableList<Conv> = Collections.synchronizedList(ArrayList())
    /** Every send: image budget passed and the images' first bytes, in order. */
    val sends: MutableList<Pair<Int?, List<Int>>> = Collections.synchronizedList(ArrayList())

    private fun record() { callThreads += Thread.currentThread().name }

    override fun probe(path: String): ModelProbe { record(); return probe }

    override fun open(path: String, config: NativeOpenConfig): NativeModel {
        record()
        if (openDelayMillis > 0) Thread.sleep(openDelayMillis)
        if (config.accelerator in failingAccelerators) throw IllegalStateException("Status Code: 13. Message: init failed")
        return Model(config).also { models += it }
    }

    override fun classify(error: Throwable): LlmFailure = when (error) {
        is LlmFailureException -> error.failure
        is CancellationException -> LlmFailure(FailureKind.CANCELLED)
        else -> LlmFailure(FailureKind.GENERATION_FAILED, nativeCode = 13)
    }

    inner class Model(val config: NativeOpenConfig) : NativeModel {
        @Volatile var closed = false
        override fun conversation(prefix: List<ChatMessage>, sampling: Sampling?, templateVariables: Map<String, Any>, prefill: Boolean): NativeConversation {
            record()
            return Conv(templateVariables, prefix.size).also { conversations += it }
        }
        override fun close() { record(); closed = true }
    }

    inner class Conv(val vars: Map<String, Any>, var turns: Int) : NativeConversation {
        @Volatile var cancelled = false
        @Volatile var closed = false
        @Volatile var running = false
        var forkedFrom: Conv? = null

        override fun send(turn: ChatMessage, maxOutputTokens: Int, imageTokenBudget: Int?, sink: NativeSink) {
            record()
            sends += imageTokenBudget to turn.images.map { it.encoded[0].toInt() }
            check(!closed) { "closed" }
            check(!running) { "a turn is already running on this conversation" }
            cancelled = false
            running = true
            val fail = failTurnWith
            Thread({
                // Like the real engine: the turn's work is over before its end is reported.
                for ((a, t) in script) {
                    if (cancelled) { running = false; sink.onError(CancellationException("cancelled"), true); return@Thread }
                    Thread.sleep(chunkDelayMillis)
                    sink.onChunk(a, t)
                }
                if (fail == null) turns += 2
                running = false
                if (fail != null) sink.onError(fail, false) else sink.onDone()
            }, "fake-native-callback").start()
        }

        override fun cancel() { record(); cancelled = true }
        override fun fork(): NativeConversation { record(); return Conv(vars, turns).also { it.forkedFrom = this; conversations += it } }
        override fun tokenCount(): Int = turns * 10
        override fun counters(): EngineCounters? = null
        override fun close() { record(); check(!running) { "closed while running" }; closed = true }
    }
}

class EngineContractTest {
    private val dir: File = tempDir("llm-engine")
    private val modelPath = File(dir, "m.litertlm").also { it.writeBytes(fakeModelBytes(4096)) }.path
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "engine-worker") }
    private val worker = executor.asCoroutineDispatcher()
    private val backend = FakeBackend()
    private var mem: DeviceMemory? = DeviceMemory(8_000_000_000L, 4_000_000_000L)
    private val markers = InitMarkers.InMemory()
    private val engine = ManagedEngine(backend, worker, markers, memory = { mem }, busyWaitMillis = 300, cancelWaitMillis = 2_000)

    @AfterTest fun cleanup() {
        runBlocking { engine.release() }
        executor.shutdownNow()
        dir.deleteRecursively()
    }

    private fun file(id: String = "m", estimate: Long? = 1_000_000_000L) = ModelFile(id, modelPath, ModelFormat.LITERTLM, estimate)

    private fun <T> ok(r: LlmResult<T>): T = assertIs<LlmResult.Ok<T>>(r).value

    private fun answer(events: List<GenerationEvent>) = events.filterIsInstance<GenerationEvent.Answer>().joinToString("") { it.text }
    private fun thought(events: List<GenerationEvent>) = events.filterIsInstance<GenerationEvent.Thought>().joinToString("") { it.text }
    private fun done(events: List<GenerationEvent>) = assertIs<GenerationEvent.Done>(events.last()).stats

    @Test
    fun loadsWithGpuAndReportsIt() = runBlocking<Unit> {
        val m = ok(engine.load(file()))
        assertEquals(Accelerator.GPU, m.capabilities.accelerator)
        assertNull(m.capabilities.visionAccelerator) // vision not asked for
        assertTrue(m.capabilities.prefixCache)
        assertEquals(4096, m.capabilities.contextTokens)
        assertEquals(listOf(AcceleratorAttempt(Accelerator.GPU, AttemptOutcome.SUCCEEDED, m.attempts[0].millis)), m.attempts)
        assertIs<EngineState.Ready>(engine.state.value)
        assertTrue(backend.callThreads.all { it.startsWith("engine-worker") }, backend.callThreads.toString())
    }

    @Test
    fun fallsBackToCpuAndSaysSo() = runBlocking<Unit> {
        backend.failingAccelerators += Accelerator.GPU
        val m = ok(engine.load(file(), LoadOptions(enableVision = true)))
        assertEquals(Accelerator.CPU, m.capabilities.accelerator)
        assertEquals(Accelerator.CPU, m.capabilities.visionAccelerator)
        assertEquals(listOf(AttemptOutcome.FAILED, AttemptOutcome.SUCCEEDED), m.attempts.map { it.outcome })
        assertEquals(13, m.attempts[0].nativeCode)
        assertTrue(LoadWarning.FELL_BACK in m.warnings)
        // Strict GPU: no fallback.
        val f = assertIs<LlmResult.Err>(engine.load(file(), LoadOptions(accelerator = AcceleratorPreference.GPU, strictAccelerator = true))).failure
        assertEquals(FailureKind.ACCELERATORS_FAILED, f.kind)
        assertEquals(listOf(Accelerator.GPU), f.attempts.map { it.accelerator })
    }

    @Test
    fun anUnfinishedGpuStartIsNotRetriedAutomatically() = runBlocking<Unit> {
        markers.set("m") // as if the process died inside a GPU init
        val m = ok(engine.load(file()))
        assertEquals(Accelerator.CPU, m.capabilities.accelerator)
        assertTrue(LoadWarning.GPU_SKIPPED_AFTER_UNFINISHED_INIT in m.warnings)
        engine.resetAcceleratorHistory()
        assertEquals(Accelerator.GPU, ok(engine.load(file())).capabilities.accelerator)
    }

    @Test
    fun oneModelAtATime() = runBlocking<Unit> {
        ok(engine.load(file("a")))
        val first = backend.models.single()
        ok(engine.load(file("b")))
        assertTrue(first.closed)
        assertEquals("b", (engine.state.value as EngineState.Ready).model.modelId)
        engine.release()
        assertTrue(backend.models.all { it.closed })
        assertEquals(EngineState.Idle, engine.state.value)
        val events = engine.generate(listOf(ChatMessage.user("hi"))).toList()
        assertEquals(FailureKind.NOT_LOADED, assertIs<GenerationEvent.Failed>(events.single()).failure.kind)
    }

    @Test
    fun memoryAdvice() = runBlocking<Unit> {
        mem = DeviceMemory(4_000_000_000L, 1_000_000_000L)
        val f = assertIs<LlmResult.Err>(engine.load(file(estimate = 3_000_000_000L))).failure
        assertEquals(FailureKind.NOT_ADVISED_ON_DEVICE, f.kind)
        val m = ok(engine.load(file(estimate = 3_000_000_000L), LoadOptions(allowNotAdvised = true)))
        assertTrue(LoadWarning.MEMORY_NOT_ADVISED in m.warnings)
        assertTrue(LoadWarning.LOW_AVAILABLE_MEMORY in m.warnings)
        val tight = ok(engine.load(file(estimate = 1_600_000_000L)))
        assertTrue(LoadWarning.MEMORY_TIGHT in tight.warnings)
    }

    @Test
    fun refusesWhatIsNotAModel() = runBlocking<Unit> {
        val junk = File(dir, "junk.litertlm").also { it.writeText("hello") }
        assertEquals(FailureKind.UNSUPPORTED_FORMAT, assertIs<LlmResult.Err>(engine.load(ModelFile("j", junk.path, ModelFormat.LITERTLM))).failure.kind)
        assertEquals(FailureKind.MODEL_FILE_MISSING, assertIs<LlmResult.Err>(engine.load(ModelFile("x", File(dir, "none").path, ModelFormat.LITERTLM))).failure.kind)
    }

    @Test
    fun streamsAnswerWithTiming() = runBlocking<Unit> {
        ok(engine.load(file()))
        val events = engine.generate(listOf(ChatMessage.user("hi"))).toList()
        assertEquals("Hello", answer(events))
        val s = done(events)
        assertEquals(FinishReason.COMPLETED, s.finish)
        assertNotNull(s.timeToFirstAnswerMillis)
        assertEquals(2, s.answerChunks)
        assertEquals(ThoughtEnd.NONE, s.thoughtEnd)
        assertNull(s.firstThoughtMillis)
        assertTrue(s.tokenCountsAreEstimates)
        assertTrue(backend.callThreads.all { it.startsWith("engine-worker") })
        assertTrue(backend.conversations.all { it.closed }) // one-shot: nothing kept
    }

    @Test
    fun thoughtAndAnswerFromTheEngineChannelAreSeparateEvents() = runBlocking<Unit> {
        ok(engine.load(file()))
        backend.script = listOf("" to "Let me", "" to " think.", "Paris" to "", "." to "")
        val events = engine.generate(listOf(ChatMessage.user("capital?")), options = SessionOptions(reasoning = ReasoningChoice.ON)).toList()
        assertEquals("Let me think.", thought(events))
        assertEquals("Paris.", answer(events))
        // Never mixed: all thoughts come before the answer here, each event is one kind.
        val kinds = events.dropLast(1).map { it is GenerationEvent.Thought }
        assertEquals(listOf(true, true, false, false), kinds)
        val s = done(events)
        assertEquals(2, s.thoughtChunks)
        assertEquals(2, s.answerChunks)
        assertEquals(ThoughtEnd.CLOSED, s.thoughtEnd)
        assertNotNull(s.firstThoughtMillis)
        assertTrue(s.timeToFirstAnswerMillis!! >= s.firstThoughtMillis)
        // The template's own variable reached the engine.
        assertEquals(mapOf<String, Any>("enable_thinking" to true), backend.conversations.last().vars)
    }

    @Test
    fun inlineThoughtsAreSplitByTheTemplatesTags() = runBlocking<Unit> {
        backend.probe = backend.probe.copy(reasoning = ReasoningCapability(
            ReasoningSupport.SWITCHABLE, "enable_thinking", true, null,
            ThoughtFormat.Inline("<think>", "</think>", StartsInside.NEVER), CapabilitySource.FILE_TEMPLATE,
        ))
        ok(engine.load(file()))
        backend.script = listOf("<thi" to "", "nk>a b</th" to "", "ink>\n\nAnswer" to "")
        val events = engine.generate(listOf(ChatMessage.user("q"))).toList()
        assertEquals("a b", thought(events))
        assertEquals("\n\nAnswer", answer(events))
        assertEquals(ThoughtEnd.CLOSED, done(events).thoughtEnd)
    }

    @Test
    fun alwaysOnStartsInsideAndUnterminatedIsReported() = runBlocking<Unit> {
        backend.probe = backend.probe.copy(reasoning = ReasoningCapability(
            ReasoningSupport.ALWAYS_ON, thoughts = ThoughtFormat.Inline("<think>", "</think>", StartsInside.ALWAYS), source = CapabilitySource.FILE_TEMPLATE,
        ))
        ok(engine.load(file()))
        backend.script = listOf("thinking" to "", " more" to "") // token limit hit inside the thought
        val events = engine.generate(listOf(ChatMessage.user("q"))).toList()
        assertEquals("thinking more", thought(events))
        assertEquals("", answer(events))
        assertEquals(ThoughtEnd.UNTERMINATED, done(events).thoughtEnd)
        // Nothing to switch off on an always-on model.
        val bad = engine.generate(listOf(ChatMessage.user("q")), options = SessionOptions(reasoning = ReasoningChoice.OFF)).toList()
        assertEquals(FailureKind.INVALID_INPUT, assertIs<GenerationEvent.Failed>(bad.single()).failure.kind)
    }

    @Test
    fun theFilesTemplateWinsOverTheCatalog() = runBlocking<Unit> {
        val catalog = ReasoningCapability(ReasoningSupport.SWITCHABLE, "thinking", false, source = CapabilitySource.REPO_TEMPLATE)
        val m = ok(engine.load(file().copy(reasoning = catalog)))
        assertEquals(BuiltInModels.E2B.reasoning.copy(source = CapabilitySource.FILE_TEMPLATE), m.capabilities.reasoning)
        // When the file says nothing (unreadable), the catalog's derivation is used.
        backend.probe = backend.probe.copy(reasoning = ReasoningCapability.NONE)
        assertEquals(catalog, ok(engine.load(file().copy(reasoning = catalog))).capabilities.reasoning)
    }

    @Test
    fun cancellingTheCollectorStopsTheTurnPromptly() = runBlocking<Unit> {
        ok(engine.load(file()))
        backend.script = List(200) { "x" to "" }
        backend.chunkDelayMillis = 20
        val t0 = System.nanoTime()
        val firstTwo = withTimeout(2_000) { engine.generate(listOf(ChatMessage.user("q"))).take(2).toList() }
        assertEquals(2, firstTwo.size)
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 1_000, "cancel was not prompt")
        // The next turn waits until the engine really stopped, then runs normally.
        backend.script = listOf("ok" to "")
        backend.chunkDelayMillis = 1
        val next = withTimeout(3_000) { engine.generate(listOf(ChatMessage.user("q"))).toList() }
        assertEquals("ok", answer(next), next.toString())
        assertTrue(backend.conversations.first().cancelled)
    }

    @Test
    fun cancellingALoadNeverLeaksTheModel() = runBlocking<Unit> {
        backend.openDelayMillis = 300
        val job = launch { engine.load(file()) }
        delay(100)
        job.cancel()
        job.join()
        // The native open ran to its end; the model it produced was closed, not dropped.
        assertEquals(1, backend.models.size)
        assertTrue(backend.models.single().closed)
        assertIs<EngineState.Idle>(engine.state.value)
        backend.openDelayMillis = 0
        ok(engine.load(file()))
    }

    @Test
    fun releaseFromACancelledCallerStillReleases() = runBlocking<Unit> {
        ok(engine.load(file()))
        backend.script = List(200) { "x" to "" }
        backend.chunkDelayMillis = 20
        val turn = async { engine.generate(listOf(ChatMessage.user("q"))).toList() }
        withTimeout(2_000) { while (backend.conversations.none { it.running }) delay(5) }
        val releaser = launch {
            coroutineContext[kotlinx.coroutines.Job]!!.cancel()
            engine.release()
        }
        releaser.join()
        turn.await()
        assertIs<EngineState.Idle>(engine.state.value)
        assertTrue(backend.models.single().closed)
    }

    @Test
    fun cancelGenerationEndsWithCancelled() = runBlocking<Unit> {
        ok(engine.load(file()))
        backend.script = List(100) { "" to "t" } + List(100) { "a" to "" }
        backend.chunkDelayMillis = 10
        val events = async { engine.generate(listOf(ChatMessage.user("q")), options = SessionOptions(reasoning = ReasoningChoice.ON)).toList() }
        engine.state.first { it is EngineState.Ready && it.generating }
        delay(80)
        engine.cancelGeneration()
        val e = withTimeout(2_000) { events.await() }
        val s = done(e)
        assertEquals(FinishReason.CANCELLED, s.finish)
        assertEquals(ThoughtEnd.UNTERMINATED, s.thoughtEnd) // cancelled inside the thought
        assertTrue(s.thoughtChunks in 1 until 100)
        assertEquals(0, s.answerChunks)
    }

    @Test
    fun oneTurnAtATime() = runBlocking<Unit> {
        ok(engine.load(file()))
        backend.script = List(100) { "x" to "" }
        backend.chunkDelayMillis = 10
        val a = async { engine.generate(listOf(ChatMessage.user("q"))).toList() }
        engine.state.first { it is EngineState.Ready && it.generating }
        val b = engine.generate(listOf(ChatMessage.user("q"))).toList() // waits 300 ms, then gives up
        assertEquals(FailureKind.ENGINE_BUSY, assertIs<GenerationEvent.Failed>(b.single()).failure.kind)
        engine.cancelGeneration()
        a.await()
    }

    @Test
    fun sessionsReuseTheirPrefix() = runBlocking<Unit> {
        ok(engine.load(file()))
        val s = ok(engine.openSession(listOf(ChatMessage.system("You operate apps."), ChatMessage.user("u1"), ChatMessage.model("m1"))))
        val base = backend.conversations.single()
        assertEquals(10 * 3, s.prefixTokens)
        // FROM_PREFIX: each turn runs on a fork of the cached base, which stays unchanged.
        repeat(2) { assertEquals("Hello", answer(s.generate(ChatMessage.user("step")).toList())) }
        assertEquals(listOf(base, base), backend.conversations.drop(1).map { it.forkedFrom })
        assertEquals(3, base.turns)
        assertTrue(backend.conversations.drop(1).all { it.closed })
        // CONTINUE: the base itself grows.
        s.generate(ChatMessage.user("chat"), mode = TurnMode.CONTINUE).toList()
        assertEquals(5, base.turns)
        s.close()
        assertTrue(base.closed)
        s.close() // idempotent
        val after = s.generate(ChatMessage.user("x")).toList()
        assertEquals(FailureKind.RELEASED, assertIs<GenerationEvent.Failed>(after.single()).failure.kind)
    }

    @Test
    fun aFailedTurnResetsTheSessionBase() = runBlocking<Unit> {
        ok(engine.load(file()))
        val s = ok(engine.openSession(listOf(ChatMessage.system("sys"))))
        backend.failTurnWith = IllegalStateException("Status Code: 13. Message: secret prompt text")
        val e = s.generate(ChatMessage.user("u"), mode = TurnMode.CONTINUE).toList()
        val f = assertIs<GenerationEvent.Failed>(e.last())
        assertEquals(FailureKind.GENERATION_FAILED, f.failure.kind)
        assertTrue(f.sessionReset)
        assertFalse(f.toString().contains("secret"))
        backend.failTurnWith = null
        assertEquals("Hello", answer(s.generate(ChatMessage.user("u"), mode = TurnMode.CONTINUE).toList()))
        assertEquals(2, backend.conversations.size) // rebuilt from the prefix
        assertTrue(backend.conversations[0].closed)
    }

    @Test
    fun inputValidation() = runBlocking<Unit> {
        ok(engine.load(file()))
        suspend fun kind(m: List<ChatMessage>) = assertIs<GenerationEvent.Failed>(engine.generate(m).toList().single()).failure.kind
        assertEquals(FailureKind.INVALID_INPUT, kind(listOf(ChatMessage.user("   "))))
        assertEquals(FailureKind.INVALID_INPUT, kind(listOf(ChatMessage.model("x"))))
        assertEquals(FailureKind.INVALID_INPUT, kind(listOf(ChatMessage.user("a"), ChatMessage.system("late"), ChatMessage.user("b"))))
        assertEquals(FailureKind.INVALID_INPUT, kind(listOf(ChatMessage.user("x".repeat(ManagedEngine.MAX_TURN_CHARS + 1)))))
        assertEquals(FailureKind.VISION_NOT_AVAILABLE, kind(listOf(ChatMessage.user("look", listOf(ImageInput(byteArrayOf(1)))))))
        assertEquals(FailureKind.INVALID_INPUT, assertIs<LlmResult.Err>(engine.openSession(emptyList(), SessionOptions(reasoning = ReasoningChoice(level = "high")))).failure.kind)
        // Text is never in toString (user data).
        assertFalse(ChatMessage.user("my secret").toString().contains("secret"))
        assertFalse(GenerationEvent.Answer("my secret").toString().contains("secret"))
        assertFalse(GenerationEvent.Thought("my secret").toString().contains("secret"))
    }

    @Test
    fun releaseDuringATurnStopsIt() = runBlocking<Unit> {
        ok(engine.load(file()))
        backend.script = List(500) { "x" to "" }
        backend.chunkDelayMillis = 5
        val job = launch { engine.generate(listOf(ChatMessage.user("q"))).toList() }
        engine.state.first { it is EngineState.Ready && it.generating }
        withTimeout(3_000) { engine.release() }
        job.join()
        assertTrue(backend.models.single().closed)
        assertEquals(EngineState.Idle, engine.state.value)
    }
}

class PlanningTest {
    @Test
    fun acceleratorOrder() {
        val gc = listOf(Accelerator.GPU, Accelerator.CPU)
        assertEquals(listOf(Accelerator.GPU, Accelerator.CPU), AcceleratorPlan.plan(AcceleratorPreference.AUTO, false, gc, npuAvailable = true, gpuInitUnfinished = false).order)
        assertEquals(listOf(Accelerator.CPU), AcceleratorPlan.plan(AcceleratorPreference.AUTO, false, gc, false, gpuInitUnfinished = true).order)
        assertEquals(listOf(Accelerator.GPU, Accelerator.CPU), AcceleratorPlan.plan(AcceleratorPreference.GPU, false, gc, false, gpuInitUnfinished = true).order) // explicit
        assertEquals(listOf(Accelerator.CPU, Accelerator.GPU), AcceleratorPlan.plan(AcceleratorPreference.CPU, false, gc, false, false).order)
        assertEquals(listOf(Accelerator.CPU), AcceleratorPlan.plan(AcceleratorPreference.CPU, true, gc, false, false).order)
        // NPU only for an NPU-first file on a device with the libraries.
        val npuFile = listOf(Accelerator.NPU, Accelerator.CPU)
        assertEquals(listOf(Accelerator.NPU, Accelerator.CPU), AcceleratorPlan.plan(AcceleratorPreference.AUTO, false, npuFile, true, false).order)
        val p = AcceleratorPlan.plan(AcceleratorPreference.AUTO, false, npuFile, false, false)
        assertEquals(listOf(Accelerator.CPU), p.order)
        assertEquals(AttemptOutcome.SKIPPED_NOT_AVAILABLE, p.skipped.first { it.accelerator == Accelerator.NPU }.outcome)
        assertEquals(emptyList(), AcceleratorPlan.plan(AcceleratorPreference.NPU, true, gc, true, false).order)
        // Unstated backends: GPU then CPU.
        assertEquals(listOf(Accelerator.GPU, Accelerator.CPU), AcceleratorPlan.plan(AcceleratorPreference.AUTO, false, emptyList(), false, false).order)
    }

    @Test
    fun memoryBands() {
        assertEquals(MemoryFit.COMFORTABLE, MemoryAdvisor.fit(BuiltInModels.E2B.memoryEstimateBytes, 7_400_000_000L))
        assertEquals(MemoryFit.TIGHT, MemoryAdvisor.fit(BuiltInModels.E4B.memoryEstimateBytes, 7_400_000_000L))
        assertEquals(MemoryFit.COMFORTABLE, MemoryAdvisor.fit(BuiltInModels.E4B.memoryEstimateBytes, 15_000_000_000L))
        assertEquals(MemoryFit.UNKNOWN, MemoryAdvisor.fit(null, 1))
        assertEquals(MemoryFit.NOT_ADVISED, MemoryAdvisor.fit(5, 9))
    }
}
