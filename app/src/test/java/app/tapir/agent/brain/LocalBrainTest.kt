package app.tapir.agent.brain

import app.tapir.agent.llm.core.ChatMessage
import app.tapir.agent.llm.core.FailureKind
import app.tapir.agent.llm.core.GenerationEvent
import app.tapir.agent.llm.core.GenerationParams
import app.tapir.agent.llm.core.LlmResult
import app.tapir.agent.llm.core.LoadOptions
import app.tapir.agent.llm.core.LoadedModel
import app.tapir.agent.llm.core.SessionOptions
import app.tapir.agent.pilot.BrainFailure
import app.tapir.agent.pilot.PilotState
import app.tapir.agent.pilot.WaitReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class LocalMappingTest {
    @Test
    fun outputIsClampedToWhatTheContextLeaves() {
        // 4096 context, 3000 chars (~1000 tokens), 2 images at 280: 4096 - 1000 - 560 - 128 = 2408.
        assertEquals(2_408, LocalMapping.outputTokens(4_096, 4_096, 3_000, 2, 280))
        assertEquals(1_024, LocalMapping.outputTokens(1_024, 4_096, 3_000, 2, 280))
        // A full context still leaves a minimum to answer in.
        assertEquals(LocalMapping.MIN_OUTPUT_TOKENS, LocalMapping.outputTokens(4_096, 4_096, 30_000, 2, 280))
        assertEquals(100, LocalMapping.outputTokens(100, 4_096, 30_000, 2, 280))
    }

    @Test
    fun usageFallsBackToTheEstimate() {
        val u = LocalMapping.usage(null, promptChars = 300, images = 1, imageTokens = 280)
        assertEquals(380L, u.input)
        assertEquals(0L, u.output)
    }

    @Test
    fun failures() {
        assertEquals(BrainFailure.NOT_CONFIGURED, LocalMapping.failure(FailureKind.MODEL_NOT_INSTALLED))
        assertEquals(BrainFailure.MODEL_UNAVAILABLE, LocalMapping.failure(FailureKind.VISION_NOT_AVAILABLE))
        assertEquals(BrainFailure.CONTEXT_TOO_LONG, LocalMapping.failure(FailureKind.CONTEXT_FULL))
        assertEquals(BrainFailure.OVERLOADED, LocalMapping.failure(FailureKind.ENGINE_BUSY))
        assertEquals(BrainFailure.CANCELLED, LocalMapping.failure(FailureKind.RELEASED))
        // Every kind maps to something (no crash on new kinds).
        FailureKind.entries.forEach { LocalMapping.failure(it) }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class LocalModelKeeperTest {
    private class FakeAccess : LocalModelAccess {
        val holds = mutableListOf<Boolean>()
        var releases = 0
        override suspend fun ensureLoaded(options: LoadOptions): LlmResult<LoadedModel> = error("not used")
        override fun generate(messages: List<ChatMessage>, params: GenerationParams, options: SessionOptions): Flow<GenerationEvent> = emptyFlow()
        override suspend fun release() {
            releases++
        }
        override fun hold(enabled: Boolean) {
            holds += enabled
        }
    }

    private val working = PilotState.Working(1, "Tap")

    @Test
    fun holdsWhileATaskRunsAndReleasesThreeMinutesAfter() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val access = FakeAccess()
        val keeper = LocalModelKeeper(scope, access) { true }
        keeper.onState(working)
        keeper.onState(PilotState.WaitingForUser(WaitReason.USER_IN_CONTROL))
        assertEquals(listOf(true), access.holds)
        keeper.onState(PilotState.Finished("done", true))
        advanceTimeBy(LocalModelKeeper.RELEASE_DELAY_MILLIS - 1)
        runCurrent()
        assertEquals(0, access.releases)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(listOf(true, false), access.holds)
        assertEquals(1, access.releases)
        scope.cancel()
    }

    @Test
    fun aNewTaskInTimeKeepsTheModel() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val access = FakeAccess()
        val keeper = LocalModelKeeper(scope, access) { true }
        keeper.onState(working)
        keeper.onState(PilotState.Idle)
        advanceTimeBy(60_000)
        keeper.onState(working)
        advanceTimeBy(LocalModelKeeper.RELEASE_DELAY_MILLIS * 2)
        runCurrent()
        assertEquals(listOf(true), access.holds)
        assertEquals(0, access.releases)
        scope.cancel()
    }

    @Test
    fun nothingHeldForCloudProviders() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val access = FakeAccess()
        val keeper = LocalModelKeeper(scope, access) { false }
        keeper.onState(working)
        keeper.onState(PilotState.Finished("done", true))
        advanceTimeBy(LocalModelKeeper.RELEASE_DELAY_MILLIS * 2)
        runCurrent()
        assertEquals(emptyList(), access.holds)
        assertEquals(0, access.releases)
        scope.cancel()
    }

    @Test
    fun theDelayIsThreeMinutes() = assertEquals(180_000L, LocalModelKeeper.RELEASE_DELAY_MILLIS)
}
