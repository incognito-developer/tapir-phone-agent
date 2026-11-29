package app.tapir.agent.core

import app.tapir.agent.direct.core.DirectResult
import app.tapir.agent.direct.core.StopReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The direct-control way of working: Tapir's accessibility service on the real screen. What it
 * needs: the user's agreement to the accessibility disclosure ([disclosureAgreed]), notifications
 * (the ongoing notification with Stop) and the service turned on by the user in Settings. Tapir never turns the service on itself and never opens a session unless the
 * user's request needs one. Main thread.
 */
internal class DirectBackend(
    private val scope: CoroutineScope,
    private val direct: DirectGateway,
    private val env: CoreEnvironment,
    private val log: CoreLog,
    private val config: CoreConfig,
    private val disclosureAgreed: () -> Boolean,
) : AgentBackend {
    override val mode = AgentMode.DIRECT_CONTROL

    private val _status = MutableStateFlow<BackendStatus>(BackendStatus.Checking)
    override val status: StateFlow<BackendStatus> = _status.asStateFlow()

    init {
        scope.launch { direct.state.collect { refresh(mayConnect = false) } }
    }

    override fun refresh(mayConnect: Boolean) {
        val d = direct.state.value
        val s = when {
            !disclosureAgreed() -> BackendStatus.Needs(SetupNeed.AccessibilityDisclosure)
            !env.notificationsEnabled() -> BackendStatus.Needs(SetupNeed.NotificationPermission)
            !d.enabledInSettings -> BackendStatus.Needs(SetupNeed.AccessibilityOff)
            !d.connected -> BackendStatus.Needs(SetupNeed.AccessibilityNotRunning)
            else -> BackendStatus.Ready
        }
        if (_status.value != s) {
            log.info("direct control: ${_status.value.describe()} -> ${s.describe()}")
            _status.value = s
        }
    }

    override fun connect() = refresh(mayConnect = true)

    override suspend fun prepare(): BackendStatus {
        refresh(mayConnect = true)
        return _status.value
    }

    override suspend fun createSurface(): AgentSurface = when (val r = direct.openSession()) {
        is DirectResult.Ok -> {
            log.info("direct session ${r.value.id} open")
            DirectSurface(r.value, scope, log, config)
        }
        is DirectResult.Refused -> throw SurfaceUnavailableException(problemFor(r.refusal), "refused: ${r.refusal.javaClass.simpleName}")
        is DirectResult.Failed -> throw SurfaceUnavailableException(problemFor(r.failure), "failed: ${r.failure}")
    }

    override fun closeCauseFor(surface: AgentSurface): ScreenCloseCause {
        refresh(mayConnect = false)
        return when (direct.state.value.lastStop) {
            StopReason.STOPPED_BY_USER, StopReason.CLOSED_BY_APP, null -> ScreenCloseCause.STOPPED
            StopReason.SERVICE_DISCONNECTED -> ScreenCloseCause.SERVICE_LOST
            StopReason.OVERLAY_FAILED -> ScreenCloseCause.OVERLAY_FAILED
        }
    }

    /** Nothing runs between sessions: without a session the service reads and does nothing. */
    override fun deselect() = Unit

    override fun tearDown() = Unit
}
