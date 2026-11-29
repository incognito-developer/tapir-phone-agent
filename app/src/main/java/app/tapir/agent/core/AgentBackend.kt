package app.tapir.agent.core

import kotlinx.coroutines.flow.StateFlow

/**
 * One way of working, as the core sees it: it says what it needs ([status]), gets itself ready
 * ([prepare]) and makes [AgentSurface]s. Sessions (driver, agent action, stop, idle end) belong
 * to the core and are the same for every backend. Main thread only.
 */
internal interface AgentBackend {
    val mode: AgentMode

    /** Where this backend stands; computed for both backends (the picker shows both). */
    val status: StateFlow<BackendStatus>

    /**
     * Re-reads the prerequisites. [mayConnect]: Tapir is visible and this backend is the selected
     * one, so it may start what it needs (virtual screen: connect and start the hand).
     */
    fun refresh(mayConnect: Boolean)

    /** The user asked to connect / retry (setup card button). Selected backend only. */
    fun connect()

    /** Gets ready for a session if it can without the user, and returns where it stands then. */
    suspend fun prepare(): BackendStatus

    /** Creates the surface. Only called when [status] is Ready. Throws on failure. */
    suspend fun createSurface(): AgentSurface

    /** [surface] reported itself gone; why? May update [status] (e.g. the hand died). */
    fun closeCauseFor(surface: AgentSurface): ScreenCloseCause

    /** The user chose the other way of working: stop whatever this backend keeps running. */
    fun deselect()

    /** Stops everything this backend runs. */
    fun tearDown()
}

/** What a backend may ask of the core. */
internal interface BackendHost {
    /** Tapir is visible and this backend is selected: automatic (re)connection is allowed. */
    fun mayAutoConnect(mode: AgentMode): Boolean

    /** The surface the core currently holds for [mode], if any. */
    fun liveSurface(mode: AgentMode): AgentSurface?
}
