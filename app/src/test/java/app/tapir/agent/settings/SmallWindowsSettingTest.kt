package app.tapir.agent.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmallWindowsSettingTest {
    @Test
    fun onUntilTheUserChangesIt_andNothingIsWrittenBefore() {
        val store = MemoryFlagStore()
        val s = SmallWindowsSetting(store)
        assertTrue(s.on.value)
        assertNull(store.value)
    }

    @Test
    fun theChoiceIsStoredAndReadBackByTheNextInstance() {
        val store = MemoryFlagStore()
        SmallWindowsSetting(store).set(false)
        assertEquals(false, store.value)
        assertFalse(SmallWindowsSetting(store).on.value)
        SmallWindowsSetting(store).set(true)
        assertTrue(SmallWindowsSetting(store).on.value)
    }

    @Test
    fun theFlowFollowsTheSwitch() {
        val s = SmallWindowsSetting(MemoryFlagStore(true))
        s.set(false)
        assertFalse(s.on.value)
        s.set(true)
        assertTrue(s.on.value)
    }
}
