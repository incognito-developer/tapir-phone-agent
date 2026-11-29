package app.tapir.agent

import kotlin.test.Test
import kotlin.test.assertEquals

/** The agent screen's frame takes the shape of the virtual display as apps see it now. */
class ScreenAspectTest {
    @Test
    fun theFrameTurnsWithTheDisplay() {
        assertEquals(1080f / 2400f, screenAspect(1080, 2400), 0.0001f)
        // An app holds the display in landscape: the size turns, and so does the frame.
        assertEquals(2400f / 1080f, screenAspect(2400, 1080), 0.0001f)
    }

    @Test
    fun beforeTheSizeIsKnownItIsAPhonesPortraitShape() {
        assertEquals(DEFAULT_SCREEN_ASPECT, screenAspect(null, null))
        assertEquals(DEFAULT_SCREEN_ASPECT, screenAspect(0, 2400))
        assertEquals(DEFAULT_SCREEN_ASPECT, screenAspect(1080, -1))
    }
}
