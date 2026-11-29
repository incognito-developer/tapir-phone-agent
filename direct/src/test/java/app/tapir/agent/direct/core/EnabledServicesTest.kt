package app.tapir.agent.direct.core

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EnabledServicesTest {
    private val pkg = "app.tapir.agent"
    private val cls = "app.tapir.agent.direct.DirectAccessibilityService"

    @Test
    fun parsesFullAndShortComponentNames() {
        assertTrue(EnabledServices.contains("com.a/com.a.S:$pkg/$cls", pkg, cls))
        assertTrue(EnabledServices.contains("$pkg/.direct.DirectAccessibilityService", pkg, cls))
        assertFalse(EnabledServices.contains("com.a/com.a.S", pkg, cls))
        assertFalse(EnabledServices.contains(null, pkg, cls))
        assertFalse(EnabledServices.contains("", pkg, cls))
        assertFalse(EnabledServices.contains("garbage:/:x/", pkg, cls))
        assertFalse(EnabledServices.contains("$pkg.lab/$cls", pkg, cls))
    }
}
