package app.tapir.agent.ui.settings

import app.tapir.agent.R
import app.tapir.agent.brain.BrainSettings
import kotlin.test.Test
import kotlin.test.assertEquals

class LoginMethodTest {
    @Test
    fun onlyTheLoginAppIsMarkedLabs() {
        assertEquals(listOf(LoginMethod.LoginApp), LoginMethod.entries.filter { it.labs })
    }

    @Test
    fun theTagChangesNeitherTheChoicesNorWhatIsStored() {
        assertEquals(listOf("LoginApp", "Manual"), LoginMethod.entries.map { it.name })
        assertEquals(R.string.login_app_title, LoginMethod.LoginApp.title)
        assertEquals(R.string.login_app_body, LoginMethod.LoginApp.body)
        LoginMethod.entries.forEach { m ->
            assertEquals(m, BrainSettings.decode(BrainSettings().copy(loginMethod = m).encode()).loginMethod)
        }
    }
}
