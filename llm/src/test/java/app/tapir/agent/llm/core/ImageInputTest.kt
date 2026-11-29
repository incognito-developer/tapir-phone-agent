package app.tapir.agent.llm.core

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Image-token budgets (file facts, offer, engine contract) and the lab's file-name rules. */
class ImageInputTest {
    private val dir: File = tempDir("llm-img")
    private val modelPath = File(dir, "m.litertlm").also { it.writeBytes(fakeModelBytes(4096)) }.path
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "engine-worker") }
    private val backend = FakeBackend().apply {
        probe = probe.copy(imageTokenBudgets = listOf(70, 140, 280), defaultImageTokenBudget = 280)
    }
    private val engine = ManagedEngine(backend, executor.asCoroutineDispatcher(), InitMarkers.InMemory(), memory = { DeviceMemory(8_000_000_000L, 4_000_000_000L) })

    @AfterTest fun cleanup() {
        runBlocking { engine.release() }
        executor.shutdownNow()
        dir.deleteRecursively()
    }

    private fun file() = ModelFile("m", modelPath, ModelFormat.LITERTLM, 1_000_000_000L)
    private fun <T> ok(r: LlmResult<T>): T = assertIs<LlmResult.Ok<T>>(r).value
    private fun img(tag: Int) = ImageInput(byteArrayOf(tag.toByte(), 1, 2, 3))

    // ---------------------------------------------------------------- what the files say

    @Test
    fun gemma4FilesDeclareTheirPatching() {
        for (name in listOf("gemma-4-E2B-it", "gemma-4-E4B-it")) {
            val r = LiteRtLmContainer.read(resourceBytes("litertlm/$name.litertlm-head"))
            val v = assertNotNull(assertIs<LiteRtLmContainer.Result.Ok>(r).metadata.vision, name)
            assertEquals(LiteRtLmContainer.VisionPatching("gemma4", 16, 16, 2520, 3), v)
            assertEquals(280, v.defaultTokens) // 2520 patches / 3x3 pooling
        }
    }

    @Test
    fun offerFollowsTheFile() {
        val g4 = LiteRtLmContainer.VisionPatching("gemma4", 16, 16, 2520, 3)
        // What the shipped E2B/E4B vision encoders contain (signatures vision_70/140/280).
        assertEquals(ImageBudgets.Offer(listOf(70, 140, 280), 280), ImageBudgets.offer(g4, intArrayOf(140, 280, 70), 280))
        assertEquals(ImageBudgets.Offer(listOf(280), 280), ImageBudgets.offer(g4, null, -1))
        assertEquals(ImageBudgets.Offer.NONE, ImageBudgets.offer(null, intArrayOf(70, 140), 140))
        assertEquals(ImageBudgets.Offer.NONE, ImageBudgets.offer(g4.copy(family = "other"), intArrayOf(70), 70))
        // Hostile sizes are dropped; a default the graphs lack falls back to the largest below it.
        assertEquals(ImageBudgets.Offer(listOf(70, 140), 140), ImageBudgets.offer(g4, intArrayOf(-1, 0, 70, 140, 999_999), 280))
    }

    // ---------------------------------------------------------------- engine contract

    @Test
    fun capabilitiesReportTheBudgets() = runBlocking<Unit> {
        val m = ok(engine.load(file(), LoadOptions(enableVision = true, maxImagesPerTurn = 2)))
        assertEquals(listOf(70, 140, 280), m.capabilities.imageTokenBudgets)
        assertEquals(280, m.capabilities.imageTokenBudget)
        assertEquals(2, m.capabilities.maxImagesPerTurn)
        assertNull(backend.models.last().config.imageTokenBudget) // file default: nothing forced
    }

    @Test
    fun aLowerLoadBudgetLimitsWhatTurnsMayUse() = runBlocking<Unit> {
        val m = ok(engine.load(file(), LoadOptions(enableVision = true, imageTokenBudget = 140)))
        assertEquals(listOf(70, 140), m.capabilities.imageTokenBudgets)
        assertEquals(140, m.capabilities.imageTokenBudget)
        assertEquals(140, backend.models.last().config.imageTokenBudget)
        val over = engine.generate(listOf(ChatMessage.user("q", listOf(img(1)))), GenerationParams(imageTokenBudget = 280)).toList()
        assertEquals(FailureKind.UNSUPPORTED_IMAGE_BUDGET, assertIs<GenerationEvent.Failed>(over.single()).failure.kind)
    }

    @Test
    fun unsupportedLoadBudgetIsRefused() = runBlocking<Unit> {
        for (b in listOf(560, 1120, 100)) {
            val f = assertIs<LlmResult.Err>(engine.load(file(), LoadOptions(enableVision = true, imageTokenBudget = b))).failure
            assertEquals(FailureKind.UNSUPPORTED_IMAGE_BUDGET, f.kind, "$b")
        }
    }

    @Test
    fun severalImagesGoInOrderWithTheTurnsBudget() = runBlocking<Unit> {
        ok(engine.load(file(), LoadOptions(enableVision = true, maxImagesPerTurn = 3)))
        val turn = ChatMessage.user("previous then current", listOf(img(7), img(8)))
        val done = assertIs<GenerationEvent.Done>(engine.generate(listOf(turn), GenerationParams(imageTokenBudget = 70)).toList().last())
        assertEquals(70 to listOf(7, 8), backend.sends.last())
        assertEquals(2, done.stats.images)
        assertEquals(70, done.stats.imageTokenBudget)
        // No budget given: the load's (the file default here).
        engine.generate(listOf(ChatMessage.user("q", listOf(img(9))))).toList()
        assertEquals(280 to listOf(9), backend.sends.last())
        // Text only: no budget is applied.
        val text = assertIs<GenerationEvent.Done>(engine.generate(listOf(ChatMessage.user("q"))).toList().last())
        assertEquals(null to emptyList<Int>(), backend.sends.last())
        assertEquals(0, text.stats.images)
        assertNull(text.stats.imageTokenBudget)
        // More images than the load allows.
        val many = engine.generate(listOf(ChatMessage.user("q", List(4) { img(it) }))).toList()
        assertEquals(FailureKind.INVALID_INPUT, assertIs<GenerationEvent.Failed>(many.single()).failure.kind)
    }

    @Test
    fun aModelWithoutBudgetsOffersNone() = runBlocking<Unit> {
        backend.probe = backend.probe.copy(imageTokenBudgets = emptyList(), defaultImageTokenBudget = null)
        val m = ok(engine.load(file(), LoadOptions(enableVision = true)))
        assertTrue(m.capabilities.imageTokenBudgets.isEmpty())
        assertNull(m.capabilities.imageTokenBudget)
        val f = engine.generate(listOf(ChatMessage.user("q", listOf(img(1)))), GenerationParams(imageTokenBudget = 280)).toList()
        assertEquals(FailureKind.UNSUPPORTED_IMAGE_BUDGET, assertIs<GenerationEvent.Failed>(f.single()).failure.kind)
        engine.generate(listOf(ChatMessage.user("q", listOf(img(1))))).toList()
        assertEquals(null to listOf(1), backend.sends.last())
        val e = assertIs<LlmResult.Err>(engine.load(file(), LoadOptions(enableVision = true, imageTokenBudget = 280))).failure
        assertEquals(FailureKind.UNSUPPORTED_IMAGE_BUDGET, e.kind)
    }

    @Test
    fun sessionsPassTheBudgetToo() = runBlocking<Unit> {
        ok(engine.load(file(), LoadOptions(enableVision = true, maxImagesPerTurn = 2)))
        val s = ok(engine.openSession(listOf(ChatMessage.system("sys"))))
        s.generate(ChatMessage.user("q", listOf(img(3), img(4))), GenerationParams(imageTokenBudget = 140)).toList()
        assertEquals(140 to listOf(3, 4), backend.sends.last())
        s.close()
    }

    // ---------------------------------------------------------------- lab input files

    @Test
    fun plainFileNamesOnly() {
        val inbox = File(dir, "inbox").also { it.mkdirs() }
        File(inbox, "prev.png").writeBytes(byteArrayOf(1))
        File(inbox, "cur_2.JPG").writeBytes(byteArrayOf(2))
        File(inbox, ".hidden").writeBytes(byteArrayOf(3))
        File(inbox, "sub").mkdirs()
        File(dir, "secret.png").writeBytes(byteArrayOf(4))
        assertContentEquals(byteArrayOf(1), assertNotNull(InputFiles.resolveInside(inbox, "prev.png")).readBytes())
        assertNotNull(InputFiles.resolveInside(inbox, "cur_2.JPG"))
        for (bad in listOf(
            "", ".", "..", "../secret.png", "..%2Fsecret.png", "/etc/hosts", "sub/x", "sub", ".hidden", "a..b",
            "prev.png\u0000", "pre v.png", "prev.png/", "C:\\x", "x".repeat(129), "missing.png", "\u202Egnp.vrep",
        )) assertNull(InputFiles.resolveInside(inbox, bad), bad)
        // A link pointing out of the directory is refused.
        runCatching { Files.createSymbolicLink(File(inbox, "link.png").toPath(), File(dir, "secret.png").toPath()) }
            .onSuccess { assertNull(InputFiles.resolveInside(inbox, "link.png")) }
        assertEquals(listOf("cur_2.JPG", "prev.png"), InputFiles.list(inbox).map { it.name })
    }

    @Test
    fun fitLongEdgeNeverEnlarges() {
        assertEquals(1080 to 2340, InputFiles.fitLongEdge(1080, 2340, 4000))
        assertEquals(498 to 1080, InputFiles.fitLongEdge(1080, 2340, 1080))
        assertEquals(800 to 450, InputFiles.fitLongEdge(1600, 900, 800))
        assertEquals(1 to 1000, InputFiles.fitLongEdge(1, 5000, 1000))
    }
}
