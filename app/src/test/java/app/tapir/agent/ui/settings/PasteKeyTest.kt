package app.tapir.agent.ui.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PasteKeyTest {
    @Test
    fun clipboardTextIsCleanedToOneKey() {
        assertEquals("sk-ant-abc123", cleanPastedKey("  sk-ant-abc123 \n"))
        assertEquals("sk-ant-abc123", cleanPastedKey("\n\n sk-ant-abc123\nsecond line"))
        assertEquals("sk-ant-abc123", cleanPastedKey("sk-ant- abc\t123"))
        assertEquals("sk-ant-abc123", cleanPastedKey("sk-ant-abc123\r\nmore"))
        assertNull(cleanPastedKey(null))
        assertNull(cleanPastedKey(""))
        assertNull(cleanPastedKey("  \n\t "))
    }
}
