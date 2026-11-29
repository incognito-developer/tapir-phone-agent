package app.tapir.agent.llm.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** When the model hold (foreground service) runs: exactly while a model is loading or loaded. */
class ModelHoldTest {
    private class Starter : HoldStarter {
        var allow = true
        val log = ArrayList<String>()
        var lastGen = -1
        override fun start(generation: Int): Boolean {
            lastGen = generation
            log += if (allow) "start" else "refused"
            return allow
        }
        override fun stop() { log += "stop" }
    }

    private val starter = Starter()
    private val c = ModelHoldController(starter)

    private val loaded = LoadedModel(
        "m",
        ModelCapabilities(Accelerator.GPU, null, false, false, false, 4096, null, ReasoningCapability.NONE, true, false),
        10, emptyList(), emptyList(), null,
    )
    private val loading = EngineState.Loading("m", Accelerator.GPU)
    private val ready = EngineState.Ready(loaded, generating = false)

    @Test
    fun followsALoadAndItsRelease() {
        c.setEnabled(true)
        assertEquals(HoldStatus.IDLE, c.status.value)
        assertTrue(starter.log.isEmpty(), "nothing loaded: nothing starts")
        c.onEngineState(loading)
        assertEquals(listOf("start"), starter.log)
        assertEquals(HoldStatus.STARTING, c.status.value)
        c.onServiceStarted(starter.lastGen)
        assertEquals(HoldStatus.HELD, c.status.value)
        c.onEngineState(ready)
        c.onEngineState(ready.copy(generating = true))
        c.onEngineState(EngineState.Releasing)
        assertEquals(listOf("start"), starter.log, "one start for the whole load")
        c.onEngineState(EngineState.Idle)
        assertEquals(listOf("start", "stop"), starter.log)
        assertEquals(HoldStatus.IDLE, c.status.value)
        c.onServiceGone(starter.lastGen)
        assertEquals(HoldStatus.IDLE, c.status.value)
    }

    @Test
    fun stopsWhenTheLoadFails() {
        c.setEnabled(true)
        c.onEngineState(loading)
        c.onEngineState(EngineState.LoadFailed("m", LlmFailure(FailureKind.ACCELERATORS_FAILED)))
        assertEquals(listOf("start", "stop"), starter.log)
        assertFalse(c.shouldRun)
    }

    @Test
    fun offMeansNeverAndTurningOnFollowsTheLoadedModel() {
        c.onEngineState(loading)
        c.onEngineState(ready)
        assertTrue(starter.log.isEmpty())
        assertEquals(HoldStatus.OFF, c.status.value)
        c.setEnabled(true) // a model is loaded: hold it now
        assertEquals(listOf("start"), starter.log)
        c.setEnabled(false)
        assertEquals(listOf("start", "stop"), starter.log)
        assertEquals(HoldStatus.OFF, c.status.value)
    }

    @Test
    fun aRefusedStartFailsSoftAndWaitsForTheNextLoad() {
        c.setEnabled(true)
        starter.allow = false
        c.onEngineState(loading)
        assertEquals(HoldStatus.BLOCKED, c.status.value)
        starter.allow = true
        c.onEngineState(ready) // same load: no retry
        assertEquals(listOf("refused"), starter.log)
        assertEquals(HoldStatus.BLOCKED, c.status.value)
        c.onEngineState(EngineState.Idle)
        assertEquals(HoldStatus.IDLE, c.status.value)
        c.onEngineState(loading) // next explicit load
        assertEquals(listOf("refused", "start"), starter.log)
    }

    @Test
    fun aServiceStoppedFromOutsideIsReportedAndNotRestarted() {
        c.setEnabled(true)
        c.onEngineState(loading)
        c.onServiceStarted(starter.lastGen)
        c.onServiceGone(starter.lastGen) // system or user stopped it
        assertEquals(HoldStatus.LOST, c.status.value)
        c.onEngineState(ready)
        assertEquals(listOf("start"), starter.log)
        assertEquals(HoldStatus.LOST, c.status.value)
    }

    @Test
    fun lateReportsOfAnOlderServiceAreIgnored() {
        c.setEnabled(true)
        c.onEngineState(loading)
        val first = starter.lastGen
        c.onEngineState(EngineState.Idle)
        c.onEngineState(loading)
        val second = starter.lastGen
        c.onServiceGone(first) // the stopped instance's onDestroy arrives late
        c.onServiceStarted(second)
        assertEquals(HoldStatus.HELD, c.status.value)
        c.onServiceStarted(first)
        assertEquals(HoldStatus.HELD, c.status.value)
    }

    @Test
    fun aStaleServiceStartIsNotHeld() {
        // E.g. a new process: the engine is idle, so a service start that arrives is told to stop.
        c.setEnabled(true)
        assertFalse(c.shouldRun)
        c.onServiceStarted(0)
        assertEquals(HoldStatus.IDLE, c.status.value)
    }
}
