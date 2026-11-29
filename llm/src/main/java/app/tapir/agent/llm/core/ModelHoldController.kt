package app.tapir.agent.llm.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Where the "keep the model loaded" hold (a foreground service on Android) stands. */
enum class HoldStatus {
    /** Turned off by the app. */
    OFF,
    /** On, nothing loaded: no service. */
    IDLE,
    /** Asked Android to start the service; waiting for it to come up. */
    STARTING,
    /** The service runs in the foreground while the model is loading or loaded. */
    HELD,
    /** Android did not allow the start (app not in the foreground, or a policy). Not retried until the next load. */
    BLOCKED,
    /** The service went away while the model was still loaded (stopped by the system or the user). */
    LOST,
}

/**
 * Starts and stops the platform's hold. [start] returns false when the platform refuses now;
 * [generation] identifies this start so late reports from an older service instance are ignored.
 */
interface HoldStarter {
    fun start(generation: Int): Boolean
    fun stop()
}

/**
 * Decides when the hold runs: exactly while a model is loading, loaded or being released, and
 * only while enabled. It never starts on its own: every start follows a change of the engine to
 * loading (an explicit load) or the app turning the hold on while a model is loaded. A refused
 * start is not retried until the next such change. Thread-safe.
 */
class ModelHoldController(private val starter: HoldStarter) {
    private val _status = MutableStateFlow(HoldStatus.OFF)
    val status: StateFlow<HoldStatus> = _status.asStateFlow()

    private var enabled = false
    private var modelPresent = false
    /** A start was requested and not yet stopped. */
    private var requested = false
    private var generation = 0

    /** Whether the service should keep running now (asked by the service when it starts). */
    @get:Synchronized val shouldRun: Boolean get() = enabled && modelPresent

    @Synchronized
    fun setEnabled(on: Boolean) {
        if (on == enabled) return
        enabled = on
        reconcile(newDemand = on)
    }

    /** Feed every engine state; transitions decide. */
    @Synchronized
    fun onEngineState(state: EngineState) {
        val present = when (state) {
            is EngineState.Loading, is EngineState.Ready, EngineState.Releasing -> true
            EngineState.Idle, is EngineState.LoadFailed -> false
        }
        val newDemand = present && !modelPresent
        modelPresent = present
        reconcile(newDemand)
    }

    /** The service reached the foreground for start [gen]. */
    @Synchronized
    fun onServiceStarted(gen: Int) {
        if (gen == generation && requested && shouldRun) _status.value = HoldStatus.HELD
    }

    /** The service instance last started for [gen] was destroyed (by us, the system or the user). */
    @Synchronized
    fun onServiceGone(gen: Int) {
        if (gen != generation) return
        val wasRequested = requested
        requested = false
        _status.value = when {
            !enabled -> HoldStatus.OFF
            !modelPresent -> HoldStatus.IDLE
            wasRequested -> HoldStatus.LOST
            else -> _status.value
        }
    }

    private fun reconcile(newDemand: Boolean) {
        if (shouldRun) {
            if (requested) return
            val s = _status.value
            if ((s == HoldStatus.BLOCKED || s == HoldStatus.LOST) && !newDemand) return
            generation++
            if (runCatching { starter.start(generation) }.getOrDefault(false)) {
                requested = true
                _status.value = HoldStatus.STARTING
            } else {
                _status.value = HoldStatus.BLOCKED
            }
        } else {
            if (requested) {
                requested = false
                runCatching { starter.stop() }
            }
            _status.value = if (enabled) HoldStatus.IDLE else HoldStatus.OFF
        }
    }
}
