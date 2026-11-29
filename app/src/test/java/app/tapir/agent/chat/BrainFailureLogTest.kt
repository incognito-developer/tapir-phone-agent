package app.tapir.agent.chat

import app.tapir.agent.brain.CloudMapping
import app.tapir.agent.cloud.CloudError
import app.tapir.agent.cloud.NetworkProblem
import app.tapir.agent.pilot.BrainFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class BrainFailureLogTest {
    @Test
    fun onlyTheKindTheStatusAndTheNetworkProblemAreLogged() {
        val body = "Your key sk-ant-REDACTED for user Kim: please check the request about the photo of my passport"
        assertEquals(
            "task paused: brain BAD_REQUEST BadRequest http=400",
            BrainFailureLog.line(BrainFailure.BAD_REQUEST, CloudMapping.detail(CloudError.BadRequest(body, 400))),
        )
        assertEquals(
            "task paused: brain OVERLOADED ServerError http=529",
            BrainFailureLog.line(BrainFailure.OVERLOADED, CloudMapping.detail(CloudError.ServerError(529, true, body))),
        )
        assertEquals(
            "task paused: brain NETWORK Network Timeout",
            BrainFailureLog.line(BrainFailure.NETWORK, CloudMapping.detail(CloudError.Network(NetworkProblem.Timeout, "Timed out: api.example.com"))),
        )
        assertEquals("task paused: brain AUTH", BrainFailureLog.line(BrainFailure.AUTH, null))
        assertEquals("task paused: brain NOT_CONFIGURED", BrainFailureLog.line(BrainFailure.NOT_CONFIGURED, "client: IllegalStateException"))
        for (e in listOf(CloudError.BadRequest(body, 400), CloudError.QuotaExceeded(body, 402), CloudError.MalformedResponse(body))) {
            val line = BrainFailureLog.line(BrainFailure.BAD_REQUEST, CloudMapping.detail(e))
            assertFalse("Kim" in line || "passport" in line || "sk-" in line || ":" in line.removePrefix("task paused:"), line)
        }
    }
}
