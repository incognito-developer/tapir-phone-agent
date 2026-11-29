package app.tapir.agent.core

import app.tapir.agent.adb.AdbException
import app.tapir.agent.adb.PairingProblem
import app.tapir.agent.adb.PairingState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The virtual-screen way of working: the phone's own Wireless debugging (adb), pairing, and the
 * shell-privileged hand that creates virtual displays. What it needs, in order: notifications,
 * Wireless debugging, pairing, connect.
 *
 * The hand exits by itself after 10 quiet minutes; that is normal and reads as
 * [BackendStatus.Resting] ("offline, starts again when needed"), never as an error. Main thread.
 */
internal class VirtualScreenBackend(
    private val scope: CoroutineScope,
    private val adb: AdbGateway,
    private val hand: HandGateway,
    private val pairing: PairingGateway,
    private val env: CoreEnvironment,
    private val host: BackendHost,
    private val log: CoreLog,
    private val config: CoreConfig,
) : AgentBackend {
    override val mode = AgentMode.VIRTUAL_SCREEN

    private val _status = MutableStateFlow<BackendStatus>(BackendStatus.Checking)
    override val status: StateFlow<BackendStatus> = _status.asStateFlow()

    private var connectJob: Job? = null
    private var reconnectJob: Job? = null
    private var expectShutdown = false

    private var pairingActive = false
    private var pairingSawActive = false
    private var notPairedReason = NotPairedReason.NEVER_PAIRED
    private var lastPairingProblem: PairingProblem? = null

    init {
        scope.launch {
            hand.status.collect { s -> if (s is HandStatus.Disconnected) onHandDisconnected(s.reason, s.idleExit) }
        }
        scope.launch { pairing.state.collect { onPairingState(it) } }
        env.observeSettings { refresh(host.mayAutoConnect(mode)) }
    }

    // ---- setup / connection ------------------------------------------------------------------

    override fun refresh(mayConnect: Boolean) {
        val s = _status.value
        if (s is BackendStatus.Working || s == BackendStatus.Ready || isPairing(s)) return
        missingPrerequisite()?.let { setStatus(it); return }
        if (hand.currentStatus is HandStatus.Connected) {
            setStatus(BackendStatus.Ready)
            return
        }
        // Resting: the hand went quiet on purpose; it starts again when a task needs it.
        val auto = mayConnect && s != BackendStatus.Resting && (s !is BackendStatus.Error || s.reason.autoRecoverable)
        when {
            auto -> connect()
            s is BackendStatus.Error || s == BackendStatus.Resting -> Unit
            else -> setStatus(BackendStatus.Needs(SetupNeed.Connect))
        }
    }

    override fun connect() {
        if (connectJob?.isActive == true) return
        reconnectJob?.cancel()
        connectJob = scope.launch { connectInternal() }
    }

    override suspend fun prepare(): BackendStatus {
        val s = _status.value
        if (s == BackendStatus.Resting || s is BackendStatus.Error || s is BackendStatus.Working ||
            s == BackendStatus.Needs(SetupNeed.Connect)
        ) {
            connect()
            connectJob?.join()
        }
        return _status.value
    }

    private suspend fun connectInternal() {
        val s = _status.value
        if (s == BackendStatus.Ready || isPairing(s)) return
        missingPrerequisite()?.let { setStatus(it); return }
        if (hand.currentStatus is HandStatus.Connected) {
            setStatus(BackendStatus.Ready)
            return
        }
        setStatus(BackendStatus.Working(WorkingStep.CONNECTING))
        try {
            adb.startHand(onConnected = { setStatus(BackendStatus.Working(WorkingStep.STARTING_HAND)) })
            val attached = withTimeoutOrNull(config.handAttachTimeoutMillis) {
                hand.status.first { it !is HandStatus.Starting }
            }
            when (attached) {
                HandStatus.Connected -> {
                    expectShutdown = false
                    setStatus(BackendStatus.Ready)
                }
                null -> {
                    hand.launchFailed("hand did not attach in time")
                    setStatus(BackendStatus.Error(ErrorReason.HAND_START_FAILED, "hand did not attach within ${config.handAttachTimeoutMillis} ms"))
                }
                is HandStatus.Disconnected -> setStatus(BackendStatus.Error(ErrorReason.HAND_START_FAILED, attached.reason))
                HandStatus.Starting -> Unit // unreachable
            }
        } catch (e: CancellationException) {
            if (_status.value is BackendStatus.Working) setStatus(BackendStatus.Needs(SetupNeed.Connect))
            throw e
        } catch (e: AdbException) {
            log.warn("connect failed: ${e.javaClass.simpleName}")
            setStatus(statusFor(e))
        } catch (e: HandLaunchException) {
            log.warn("hand launch failed: ${e.message}")
            setStatus(BackendStatus.Error(ErrorReason.HAND_START_FAILED, e.message))
        } catch (e: Exception) {
            log.warn("connect failed unexpectedly", e)
            setStatus(BackendStatus.Error(ErrorReason.UNEXPECTED, e.javaClass.name))
        }
    }

    private fun statusFor(e: AdbException): BackendStatus = when (e) {
        is AdbException.NotPaired -> {
            env.setPaired(false)
            notPairedReason = NotPairedReason.KEY_REJECTED
            lastPairingProblem = null
            needs(SetupNeed.NotPaired(NotPairedReason.KEY_REJECTED))
        }
        is AdbException.WirelessDebuggingOff -> needs(SetupNeed.WirelessDebuggingOff(adb.developerOptionsEnabled()))
        is AdbException.ConnectServiceNotFound ->
            if (adb.wirelessDebuggingEnabled() == false) needs(SetupNeed.WirelessDebuggingOff(adb.developerOptionsEnabled()))
            else BackendStatus.Error(ErrorReason.SERVICE_NOT_FOUND, e.message)
        is AdbException.Timeout -> BackendStatus.Error(ErrorReason.CONNECT_TIMEOUT, e.message)
        is AdbException.IdentityUnavailable -> BackendStatus.Error(ErrorReason.IDENTITY_UNAVAILABLE, e.message)
        is AdbException.Unsupported -> BackendStatus.Error(ErrorReason.UNSUPPORTED, e.message)
        else -> BackendStatus.Error(ErrorReason.CONNECT_FAILED, e.javaClass.simpleName)
    }

    private fun missingPrerequisite(): BackendStatus? {
        if (!env.notificationsEnabled()) return needs(SetupNeed.NotificationPermission)
        if (adb.wirelessDebuggingEnabled() == false) return needs(SetupNeed.WirelessDebuggingOff(adb.developerOptionsEnabled()))
        if (!env.isPaired()) return needs(SetupNeed.NotPaired(notPairedReason, lastPairingProblem))
        return null
    }

    private fun onHandDisconnected(reason: String?, idleExit: Boolean) {
        if (expectShutdown) {
            expectShutdown = false
            return
        }
        // While connecting, connectInternal interprets the status itself.
        if (_status.value != BackendStatus.Ready) return
        val surface = host.liveSurface(mode)
        if (idleExit && (surface == null || !surface.alive.value)) {
            // Normal: the hand leaves after 10 quiet minutes and is started again when needed.
            log.info("hand exited after being idle; starts again when needed")
            setStatus(BackendStatus.Resting)
            return
        }
        log.warn("hand lost: $reason")
        setStatus(BackendStatus.Error(ErrorReason.HAND_LOST, reason))
        if (host.mayAutoConnect(mode)) {
            reconnectJob?.cancel()
            reconnectJob = scope.launch {
                delay(config.reconnectDelayMillis)
                val now = _status.value
                if (now is BackendStatus.Error && now.reason == ErrorReason.HAND_LOST) connect()
            }
        }
    }

    override fun closeCauseFor(surface: AgentSurface): ScreenCloseCause {
        if (hand.currentStatus !is HandStatus.Connected) {
            // The screen noticed the hand's death before the status flow delivered it.
            if (_status.value == BackendStatus.Ready) onHandDisconnected("hand process died", idleExit = false)
            return ScreenCloseCause.HAND_LOST
        }
        return ScreenCloseCause.DISPLAY_LOST
    }

    override suspend fun createSurface(): AgentSurface = hand.createSurface(env.screenSpec(), config.alwaysUnlocked)

    // ---- pairing -----------------------------------------------------------------------------

    /** Starts the :adb pairing flow (foreground service + notification). Call while Tapir is visible. */
    fun startPairing() {
        val s = _status.value
        if (s is BackendStatus.Working || s == BackendStatus.Ready || isPairing(s) ||
            s == BackendStatus.Needs(SetupNeed.NotificationPermission)
        ) return
        if (!env.notificationsEnabled()) {
            setStatus(needs(SetupNeed.NotificationPermission))
            return
        }
        pairingActive = true
        pairingSawActive = false
        try {
            pairing.start()
        } catch (e: Exception) {
            pairingActive = false
            log.warn("could not start pairing", e)
            setStatus(BackendStatus.Error(ErrorReason.UNEXPECTED, "pairing service: ${e.javaClass.simpleName}"))
            return
        }
        setStatus(needs(SetupNeed.Pairing(PairingStep.WAITING_FOR_DIALOG)))
    }

    fun stopPairing() {
        if (!pairingActive) return
        pairingActive = false
        pairing.stop()
        setStatus(needs(SetupNeed.NotPaired(notPairedReason, lastPairingProblem)))
        refresh(host.mayAutoConnect(mode))
    }

    /** Forgets the pairing: stops the hand, deletes this app's key; the user pairs again. */
    suspend fun forgetPairing() {
        stopEverything()
        try {
            adb.forgetIdentity()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("could not delete the ADB key: ${e.javaClass.simpleName}")
        }
        env.setPaired(false)
        notPairedReason = NotPairedReason.NEVER_PAIRED
        lastPairingProblem = null
        log.info("pairing forgotten")
        setStatus(missingPrerequisite() ?: BackendStatus.Needs(SetupNeed.Connect))
    }

    private fun onPairingState(ps: PairingState) {
        if (!pairingActive) return
        when (ps) {
            is PairingState.Searching -> {
                pairingSawActive = true
                setStatus(needs(SetupNeed.Pairing(PairingStep.WAITING_FOR_DIALOG, ps.problem)))
            }
            is PairingState.AwaitingCode -> {
                pairingSawActive = true
                setStatus(needs(SetupNeed.Pairing(PairingStep.WAITING_FOR_CODE, ps.problem)))
            }
            is PairingState.Pairing -> {
                pairingSawActive = true
                setStatus(needs(SetupNeed.Pairing(PairingStep.EXCHANGING)))
            }
            // Terminal states count only after this run was seen working: AdbPairing.state keeps
            // the result of an earlier run until the service starts.
            is PairingState.Paired -> if (pairingSawActive) {
                pairingActive = false
                env.setPaired(true)
                notPairedReason = NotPairedReason.NEVER_PAIRED
                lastPairingProblem = null
                log.info("paired")
                setStatus(BackendStatus.Needs(SetupNeed.Connect))
                // Pairing runs only for the selected mode (deselect stops it), so connect now:
                // the user is in Settings and comes back to a ready Tapir.
                connect()
            }
            is PairingState.Failed -> if (pairingSawActive) {
                pairingActive = false
                log.warn("pairing failed: ${ps.problem}")
                notPairedReason = NotPairedReason.PAIRING_TIMED_OUT
                lastPairingProblem = ps.problem
                setStatus(needs(SetupNeed.NotPaired(NotPairedReason.PAIRING_TIMED_OUT, ps.problem)))
            }
            PairingState.Idle -> if (pairingSawActive) {
                pairingActive = false
                notPairedReason = NotPairedReason.PAIRING_CANCELLED
                lastPairingProblem = null
                setStatus(needs(SetupNeed.NotPaired(NotPairedReason.PAIRING_CANCELLED)))
            }
        }
    }

    // ---- lifecycle ---------------------------------------------------------------------------

    override fun deselect() {
        stopEverything()
        setStatus(missingPrerequisite() ?: BackendStatus.Needs(SetupNeed.Connect))
    }

    override fun tearDown() {
        stopEverything()
        setStatus(missingPrerequisite() ?: BackendStatus.Needs(SetupNeed.Connect))
    }

    private fun stopEverything() {
        if (pairingActive) {
            pairingActive = false
            pairing.stop()
        }
        reconnectJob?.cancel()
        connectJob?.cancel()
        if (hand.currentStatus is HandStatus.Connected) {
            expectShutdown = true
            hand.shutdown()
        }
    }

    private fun isPairing(s: BackendStatus) = s is BackendStatus.Needs && s.need is SetupNeed.Pairing

    private fun needs(n: SetupNeed) = BackendStatus.Needs(n)

    private fun setStatus(s: BackendStatus) {
        val old = _status.value
        if (old == s) return
        _status.value = s
        log.info("virtual screen: ${old.describe()} -> ${s.describe()}")
    }
}

internal fun BackendStatus.describe(): String = when (this) {
    is BackendStatus.Error -> "Error($reason${detail?.let { ": $it" } ?: ""})"
    is BackendStatus.Needs -> "Needs(${need.javaClass.simpleName})"
    else -> toString()
}
