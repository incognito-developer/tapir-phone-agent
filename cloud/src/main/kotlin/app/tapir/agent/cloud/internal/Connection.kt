package app.tapir.agent.cloud.internal

import app.tapir.agent.cloud.CloudError
import app.tapir.agent.cloud.ConnectionStatus

/** Maps a failed connection-test call to the status the settings screen shows. */
internal fun CloudError.toConnectionStatus(): ConnectionStatus = when (this) {
    is CloudError.InvalidKey -> ConnectionStatus.KeyRejected(message)
    is CloudError.PermissionDenied -> ConnectionStatus.KeyRejected(message)
    is CloudError.ModelNotFound -> ConnectionStatus.ModelUnknown(message)
    is CloudError.Network -> ConnectionStatus.HostUnreachable(problem, message)
    else -> ConnectionStatus.Failed(this)
}
