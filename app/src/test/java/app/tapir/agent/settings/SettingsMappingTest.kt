package app.tapir.agent.settings

import app.tapir.agent.R
import app.tapir.agent.cloud.BaseUrlProblem
import app.tapir.agent.cloud.BaseUrlVerdict
import app.tapir.agent.cloud.CloudError
import app.tapir.agent.cloud.ConnectionStatus
import app.tapir.agent.cloud.NetworkProblem
import app.tapir.agent.llm.core.FailureKind
import app.tapir.agent.llm.core.MemoryFit
import app.tapir.agent.pilot.AppLevel
import app.tapir.agent.ui.settings.AppLevelRow
import app.tapir.agent.ui.settings.LocalModelFit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import app.tapir.agent.ui.settings.AppLevel as UiLevel

class SettingsMappingTest {
    @Test
    fun compatibleAddressVerdicts() {
        assertEquals(BaseUrlVerdict.Secure, compatibleVerdict("https://llm.example.com/v1"))
        assertEquals(BaseUrlVerdict.Cleartext, compatibleVerdict("http://192.168.0.10:8080/v1"))
        assertEquals(BaseUrlVerdict.Cleartext, compatibleVerdict("http://localhost:11434/v1"))
        val public = compatibleVerdict("http://llm.example.com/v1")
        assertIs<BaseUrlVerdict.Rejected>(public)
        assertEquals(R.string.url_cleartext_private, addressNoteRes(public))
        assertEquals(R.string.url_scheme, addressNoteRes(compatibleVerdict("llm.example.com")))
        assertEquals(R.string.url_empty, addressNoteRes(compatibleVerdict("")))
    }

    @Test
    fun addressNotes() {
        assertNull(addressNoteRes(BaseUrlVerdict.Secure))
        assertEquals(R.string.brain_address_cleartext, addressNoteRes(BaseUrlVerdict.Cleartext))
        // Every problem has its own words.
        BaseUrlProblem.entries.forEach { assertNotNull(addressNoteRes(BaseUrlVerdict.Rejected("x", it))) }
        assertEquals(BaseUrlProblem.entries.size, BaseUrlProblem.entries.map { addressNoteRes(BaseUrlVerdict.Rejected("x", it)) }.toSet().size)
    }

    @Test
    fun connectionCheckMessages() {
        assertNull(checkMessageRes(ConnectionStatus.Works))
        assertEquals(R.string.brain_check_key_rejected, checkMessageRes(ConnectionStatus.KeyRejected("no")))
        assertEquals(R.string.brain_check_unreachable, checkMessageRes(ConnectionStatus.HostUnreachable(NetworkProblem.Tls, "tls")))
        assertEquals(R.string.brain_check_quota, checkMessageRes(ConnectionStatus.Failed(CloudError.QuotaExceeded("q"))))
        assertEquals(R.string.brain_check_rate, checkMessageRes(ConnectionStatus.Failed(CloudError.RateLimited(null, "r"))))
        assertEquals(R.string.brain_check_failed, checkMessageRes(ConnectionStatus.Failed(CloudError.BadRequest("b"))))
    }

    @Test
    fun levelMappingAndCounts() {
        AppLevel.entries.forEach { assertEquals(it, it.toUi().toPilot()) }
        val rows = listOf(UiLevel.Allowed, UiLevel.Forbidden, UiLevel.Forbidden, UiLevel.AskEveryTime)
            .mapIndexed { i, l -> AppLevelRow("p$i", "App $i", l) }
        assertEquals(listOf(1, 0, 1, 2), levelCounts(rows))
    }

    @Test
    fun localProblemsAndFit() {
        assertNull(localProblemRes(FailureKind.CANCELLED))
        assertEquals(R.string.local_problem_metered, localProblemRes(FailureKind.METERED_NETWORK))
        assertEquals(R.string.local_problem_space, localProblemRes(FailureKind.NO_SPACE))
        FailureKind.entries.forEach { localProblemRes(it) }
        assertEquals(LocalModelFit.NotAdvised, MemoryFit.NOT_ADVISED.toRowFit())
        assertEquals(LocalModelFit.Comfortable, MemoryFit.COMFORTABLE.toRowFit())
    }
}
