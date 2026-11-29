package app.tapir.agent.settings

import app.tapir.agent.R
import app.tapir.agent.brain.KeySlot
import app.tapir.agent.brain.KeyVault
import app.tapir.agent.brain.MemoryBrainSettingsStore
import app.tapir.agent.brain.ModelInfoCache
import app.tapir.agent.brain.BrainSettings
import app.tapir.agent.brain.SelectedBrain
import app.tapir.agent.cloud.CloudClient
import app.tapir.agent.cloud.CloudError
import app.tapir.agent.cloud.CloudEvent
import app.tapir.agent.cloud.CloudReply
import app.tapir.agent.cloud.CloudRequest
import app.tapir.agent.cloud.CloudResult
import app.tapir.agent.cloud.ConnectionStatus
import app.tapir.agent.cloud.CoordinateConvention
import app.tapir.agent.cloud.ModelCatalog
import app.tapir.agent.cloud.ModelInfo
import app.tapir.agent.cloud.NetworkProblem
import app.tapir.agent.cloud.ProviderConfig
import app.tapir.agent.cloud.ReasoningOption
import app.tapir.agent.ui.settings.BrainAccess
import app.tapir.agent.ui.settings.BrainProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The brain settings' steps: key first, then (once verified) model and reasoning. */
class BrainAccessTest {
    private fun model(id: String) = ModelInfo(
        id, id, null, null, true, listOf(ReasoningOption("high", "High")), null, CoordinateConvention.ImagePixels, null,
    )

    private class Keys : KeyVault {
        val keys = mutableMapOf<KeySlot, String>()
        /** Simulates a vault whose stored value can no longer be decrypted. */
        var unreadable = false
        override fun save(slot: KeySlot, key: String): Boolean {
            keys[slot] = key
            return true
        }
        override fun load(slot: KeySlot): String? {
            return if (unreadable) null else keys[slot]
        }
        override fun forget(slot: KeySlot) {
            keys.remove(slot)
        }
        override fun saved(slot: KeySlot) = slot in keys
        override fun tail(slot: KeySlot) = keys[slot]?.let(KeyVault::tailOf)
    }

    /** Each listModels() waits for the next answer the test gives. */
    private inner class Client(override val config: ProviderConfig) : CloudClient {
        override suspend fun generate(request: CloudRequest, onEvent: (CloudEvent) -> Unit): CloudResult<CloudReply> = error("not used")
        override suspend fun listModels(): CloudResult<ModelCatalog> {
            listCalls++
            return CompletableDeferred<CloudResult<ModelCatalog>>().also { pending = it }.await()
        }
        override fun describe(modelId: String): ModelInfo = model(modelId)
        override suspend fun testConnection(): ConnectionStatus {
            testCalls++
            return ConnectionStatus.Works
        }
    }

    private var pending: CompletableDeferred<CloudResult<ModelCatalog>>? = null
    private var listCalls = 0
    private var testCalls = 0
    private val configs = mutableListOf<ProviderConfig>()

    private fun TestScope.controller(
        settings: BrainSettings = BrainSettings(),
        keys: Keys = Keys(),
        mayContact: () -> Boolean = { true },
    ): Pair<BrainSettingsController, CoroutineScope> {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val c = BrainSettingsController(
            text = { id -> "text#$id" },
            scope = scope,
            store = MemoryBrainSettingsStore(settings),
            keys = keys,
            catalog = ModelInfoCache(),
            onChanged = {},
            clientFor = { configs += it; CloudResult.Ok(Client(it)) },
            mayContact = mayContact,
        )
        return c to scope
    }

    private fun answer(r: CloudResult<ModelCatalog>) = pending!!.complete(r)

    private fun listed(vararg ids: String) = CloudResult.Ok(ModelCatalog(ids.map(::model), listingAvailable = true, preselectedId = ids.firstOrNull()))

    @Test
    fun noKeyThenVerifyingThenVerified() = kotlinx.coroutines.test.runTest {
        val (c, scope) = controller()
        try {
            assertEquals(BrainAccess.NeedsKey, c.state.value.access)
            assertEquals(0, listCalls, "nothing is asked without a key")
            c.chooseModel("claude-x")
            assertEquals("claude-opus-5-5", c.current.value.model(), "model is locked until verified")

            c.saveKey("sk-test-not-a-real-key")
            assertEquals(BrainAccess.Verifying, c.state.value.access)
            runCurrent()
            answer(listed("claude-opus-5-5", "claude-x"))
            runCurrent()
            assertEquals(BrainAccess.Verified, c.state.value.access)
            assertNull(c.state.value.accessProblem)
            assertEquals(listOf("claude-opus-5-5", "claude-x"), c.state.value.models.map { it.id })
            c.chooseModel("claude-x")
            assertEquals("claude-x", c.current.value.model())

            c.onScreenOpened()
            assertEquals(1, listCalls, "verified with a list: not asked again")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun nothingIsSentBeforeTheFirstRunNoticeIsAccepted() = kotlinx.coroutines.test.runTest {
        val keys = Keys().apply { keys[KeySlot.CLAUDE] = "sk-test-not-a-real-key" }
        var accepted = false
        val (c, scope) = controller(keys = keys, mayContact = { accepted })
        try {
            runCurrent()
            c.onScreenOpened()
            c.check()
            runCurrent()
            assertEquals(0, listCalls, "a saved key is not verified before the notice")
            assertEquals(0, testCalls)
            accepted = true
            c.reloadModels()
            runCurrent()
            assertEquals(1, listCalls, "verified once it is accepted")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun failedThenRetryThenForgetKey() = kotlinx.coroutines.test.runTest {
        val keys = Keys().apply { keys[KeySlot.CLAUDE] = "sk-test-not-a-real-key" }
        val (c, scope) = controller(keys = keys)
        try {
            assertEquals(BrainAccess.Verifying, c.state.value.access, "a saved key is verified at once")
            runCurrent()
            answer(CloudResult.Err(CloudError.InvalidKey("server says: key sk-test-not-a-real-key is bad")))
            runCurrent()
            assertEquals(BrainAccess.Failed, c.state.value.access)
            assertEquals("text#${R.string.brain_access_key_rejected}", c.state.value.accessProblem)
            assertFalse(c.state.value.accessProblem!!.contains("sk-"), "never the server's text")

            c.onScreenOpened() // failed: opening the screen asks again
            assertEquals(BrainAccess.Verifying, c.state.value.access)
            runCurrent()
            answer(CloudResult.Err(CloudError.Network(NetworkProblem.NoConnection, "offline")))
            runCurrent()
            assertEquals("text#${R.string.brain_access_unreachable}", c.state.value.accessProblem)
            assertEquals("claude-opus-5-5", c.current.value.model(), "the saved model stays for tasks")

            c.reloadModels()
            runCurrent()
            answer(listed("claude-opus-5-5"))
            runCurrent()
            assertEquals(BrainAccess.Verified, c.state.value.access)

            c.forgetKey()
            assertEquals(BrainAccess.NeedsKey, c.state.value.access)
            assertEquals("claude-opus-5-5", c.state.value.model, "the chosen model is still shown")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun compatibleServerWithAndWithoutAList() = kotlinx.coroutines.test.runTest {
        val (c, scope) = controller(BrainSettings(provider = BrainProvider.OpenAiCompatible))
        try {
            assertEquals(BrainAccess.NeedsAddress, c.state.value.access)
            c.saveBaseUrl("http://192.168.0.10:8080/v1")
            assertEquals(BrainAccess.Verifying, c.state.value.access, "no key needed")
            runCurrent()
            answer(CloudResult.Ok(ModelCatalog(emptyList(), listingAvailable = false, preselectedId = null)))
            runCurrent()
            assertEquals(BrainAccess.Verified, c.state.value.access)
            assertFalse(c.state.value.modelListOffered)
            assertTrue(c.state.value.models.isEmpty())
            c.chooseModel("qwen3-vl")
            assertEquals("qwen3-vl", c.current.value.model())

            c.reloadModels()
            runCurrent()
            answer(listed("qwen3-vl", "text-embedding-3-small"))
            runCurrent()
            assertTrue(c.state.value.modelListOffered)
            assertEquals(listOf("qwen3-vl", "text-embedding-3-small"), c.state.value.models.map { it.id }, "the compatible list is not filtered")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun openAiListIsFilteredToChatModels() = kotlinx.coroutines.test.runTest {
        val keys = Keys().apply { keys[KeySlot.OPENAI] = "sk-test-not-a-real-key" }
        val (c, scope) = controller(BrainSettings(provider = BrainProvider.OpenAi), keys)
        try {
            runCurrent()
            answer(listed("gpt-5", "text-embedding-3-large", "whisper-1", "gpt-4.1", "dall-e-3", "gpt-realtime"))
            runCurrent()
            assertEquals(listOf("gpt-4.1", "gpt-5"), c.state.value.models.map { it.id })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun geminiUsesItsOwnKeySlotAndConfig() = kotlinx.coroutines.test.runTest {
        // Another provider's key does not unlock Gemini.
        val keys = Keys().apply { keys[KeySlot.CLAUDE] = "sk-test-not-a-real-key" }
        val (c, scope) = controller(BrainSettings(provider = BrainProvider.Gemini), keys)
        try {
            assertEquals(BrainAccess.NeedsKey, c.state.value.access)
            assertEquals(0, listCalls)
            c.saveKey("gemini-test-not-a-real-key")
            assertEquals("gemini-test-not-a-real-key", keys.keys[KeySlot.GEMINI])
            assertEquals("sk-test-not-a-real-key", keys.keys[KeySlot.CLAUDE])
            runCurrent()
            answer(listed("gemini-3.8-flash", "gemini-embedding-like"))
            runCurrent()
            assertEquals(BrainAccess.Verified, c.state.value.access)
            assertEquals(listOf("gemini-3.8-flash", "gemini-embedding-like"), c.state.value.models.map { it.id }, "filtered in :cloud, not here")
            assertEquals("gemini-3.8-flash", c.current.value.model(BrainProvider.Gemini), "preselected from the listing")
            assertTrue(configs.all { it is ProviderConfig.Gemini })
            c.chooseReasoning("high")
            assertEquals("high", c.state.value.reasoning)
            c.check()
            runCurrent()
            assertEquals(1, testCalls)
            assertEquals("gemini-3.8-flash", assertIs<ProviderConfig.Gemini>(configs.last()).modelId, "the check uses the chosen model")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun selectedBrainBuildsGeminiWithItsKeyAndTheListedReasoning() = kotlinx.coroutines.test.runTest {
        val vault = Keys().apply { keys[KeySlot.GEMINI] = "gemini-test-not-a-real-key" }
        val catalog = ModelInfoCache().apply { put(BrainProvider.Gemini, listOf(model("gemini-3.8-flash"))) }
        val built = mutableListOf<Pair<ProviderConfig, ModelInfo?>>()
        val settings = BrainSettings(provider = BrainProvider.Gemini)
            .withModel(BrainProvider.Gemini, "gemini-3.8-flash")
            .withReasoning(BrainProvider.Gemini, "high")
        val brain = SelectedBrain(
            settings = { settings },
            keys = vault,
            catalog = catalog,
            clientFor = { cfg, listed -> built += cfg to listed; CloudResult.Ok(Client(cfg)) },
            localGenerator = { error("not used") },
            taskRunning = { false },
        )
        assertEquals(BrainProvider.Gemini, brain.provider())
        val (config, listed) = built.single()
        assertIs<ProviderConfig.Gemini>(config)
        assertEquals("gemini-3.8-flash", config.modelId)
        assertEquals("gemini-3.8-flash", listed?.id)
        assertEquals(BrainProvider.Gemini to "gemini-3.8-flash", brain.lastUsed())

        // Without the Gemini key nothing is built (another provider's key is not used).
        val noKey = SelectedBrain(
            settings = { settings },
            keys = Keys().apply { keys[KeySlot.OPENAI] = "sk-test-not-a-real-key" },
            catalog = catalog,
            clientFor = { cfg, _ -> error("no client without a key: $cfg") },
            localGenerator = { error("not used") },
            taskRunning = { false },
        )
        assertEquals(BrainProvider.Gemini, noKey.provider())
        assertEquals(BrainProvider.Gemini to null, noKey.lastUsed())
    }

    @Test
    fun unreadableSavedKeyIsNotCalledRejected() = kotlinx.coroutines.test.runTest {
        val keys = Keys().apply {
            keys[KeySlot.CLAUDE] = "sk-test-not-a-real-key"
            unreadable = true
        }
        val (c, scope) = controller(keys = keys)
        try {
            runCurrent()
            assertEquals(BrainAccess.Failed, c.state.value.access)
            assertEquals("text#${R.string.brain_key_unreadable}", c.state.value.accessProblem)
            assertTrue(c.state.value.keySaved, "still shown as saved, so it can be removed")
            assertEquals(0, listCalls, "no network call with a key that could not be read")

            c.check()
            runCurrent()
            assertEquals("text#${R.string.brain_key_unreadable}", c.state.value.check.message)
            assertEquals(0, testCalls)

            // Removing it and saving it again verifies with the server as usual.
            c.forgetKey()
            keys.unreadable = false
            c.saveKey("sk-test-not-a-real-key")
            assertEquals(BrainAccess.Verifying, c.state.value.access)
            runCurrent()
            answer(CloudResult.Err(CloudError.InvalidKey("x")))
            runCurrent()
            assertEquals("text#${R.string.brain_access_key_rejected}", c.state.value.accessProblem, "a real 401 keeps its own words")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun everyNonBlankKeyIsSavedAndLeftToTheServer() = kotlinx.coroutines.test.runTest {
        // Fake keys of several shapes: Tapir never judges a key by how it looks.
        for (key in listOf("sk-ant-usr01-FAKE0000", "sk-ant-oat01-FAKE0000", "sk-ant-admin01-FAKE0000", "sk-ant-api03-FAKE0000", "opaque-FAKE")) {
            val keys = Keys()
            val (c, scope) = controller(keys = keys)
            try {
                val before = listCalls
                c.saveKey(key)
                assertEquals(key, keys.keys[KeySlot.CLAUDE])
                assertEquals(BrainAccess.Verifying, c.state.value.access)
                runCurrent()
                assertEquals(before + 1, listCalls)
                answer(listed("claude-opus-5-5"))
                runCurrent()
                assertEquals(BrainAccess.Verified, c.state.value.access)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun chatModelFilterAndSort() {
        val ids = listOf(
            "gpt-5", "o4-mini", "text-embedding-3-small", "whisper-1", "tts-1-hd", "dall-e-3", "omni-moderation-latest",
            "gpt-4o-transcribe", "gpt-realtime", "gpt-audio", "gpt-image-1", "sora-2", "babbage-002", "davinci-002", "GPT-4.1",
        )
        assertEquals(listOf("GPT-4.1", "gpt-5", "o4-mini"), chatModelsOnly(ids.map(::model)).map { it.id })
    }

    @Test
    fun accessProblemsHaveTheirOwnWords() {
        assertEquals(R.string.brain_access_key_rejected, accessProblemRes(CloudError.InvalidKey("x")))
        assertEquals(R.string.brain_access_no_permission, accessProblemRes(CloudError.PermissionDenied("x")))
        NetworkProblem.entries.forEach { assertEquals(R.string.brain_access_unreachable, accessProblemRes(CloudError.Network(it, "x"))) }
        assertEquals(R.string.brain_access_limited, accessProblemRes(CloudError.RateLimited(null, "x")))
        assertEquals(R.string.brain_access_limited, accessProblemRes(CloudError.QuotaExceeded("x")))
        assertEquals(R.string.brain_access_server_error, accessProblemRes(CloudError.ServerError(500, false, "x")))
        assertEquals(R.string.brain_access_server_error, accessProblemRes(CloudError.MalformedResponse("x")))
        assertEquals(R.string.brain_access_failed, accessProblemRes(CloudError.BadRequest("x")))
    }
}
