package app.tapir.agent.pilot

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

/** The point-tool coordinate fields name the right edge for each axis. */
class ToolAxisTest {
    private fun description(convention: CoordinateConvention, field: String): String {
        val tap = Tools.specs(convention).single { it.name == ToolNames.TAP }
        val props = tap.inputSchema["properties"]!!.jsonObject
        return props[field]!!.jsonObject["description"]!!.jsonPrimitive.content
    }

    @Test
    fun pixelsXSaysLeftAndYSaysTop() {
        assertEquals(
            "Horizontal position in pixels of the current screenshot (0 = left edge).",
            description(CoordinateConvention.PIXELS, "x"),
        )
        assertEquals(
            "Vertical position in pixels of the current screenshot (0 = top edge).",
            description(CoordinateConvention.PIXELS, "y"),
        )
    }

    @Test
    fun normalisedXSaysLeftRightAndYSaysTopBottom() {
        assertEquals(
            "Horizontal position on a 0-1000 scale of the current screenshot (0 = left edge, 1000 = right edge).",
            description(CoordinateConvention.NORMALISED_1000, "x"),
        )
        assertEquals(
            "Vertical position on a 0-1000 scale of the current screenshot (0 = top edge, 1000 = bottom edge).",
            description(CoordinateConvention.NORMALISED_1000, "y"),
        )
    }
}
