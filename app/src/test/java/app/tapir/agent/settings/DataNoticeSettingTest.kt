package app.tapir.agent.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DataNoticeSettingTest {
    @Test
    fun aNewInstall_andAnInstallFromBeforeTheNotice_seeIt() {
        val store = MemoryFlagStore()
        assertFalse(DataNoticeSetting(store).accepted.value)
        assertNull(store.value, "showing it records nothing")
        // Leaving the app (a new process) without tapping the button: still there.
        assertFalse(DataNoticeSetting(store).accepted.value)
    }

    @Test
    fun onlyTheButtonRecordsIt_andItIsNeverAskedAgain() {
        val store = MemoryFlagStore()
        val s = DataNoticeSetting(store)
        s.accept()
        assertTrue(s.accepted.value)
        assertEquals(true, store.value)
        assertTrue(DataNoticeSetting(store).accepted.value)
        s.accept()
        assertTrue(DataNoticeSetting(store).accepted.value)
    }

    @Test
    fun newTasksWaitForIt_aTaskAlreadyInFlightIsNotBlocked() {
        assertFalse(DataNoticeSetting.mayStartTask(accepted = false, taskInFlight = false))
        assertTrue(DataNoticeSetting.mayStartTask(accepted = false, taskInFlight = true))
        assertTrue(DataNoticeSetting.mayStartTask(accepted = true, taskInFlight = false))
    }
}
