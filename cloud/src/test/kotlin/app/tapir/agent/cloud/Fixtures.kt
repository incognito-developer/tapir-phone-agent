package app.tapir.agent.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

object Fixtures {
    val TAP_SCHEMA: JsonObject = Json.parseToJsonElement(
        """{"type":"object","properties":{"x":{"type":"integer"},"y":{"type":"integer"}},"required":["x","y"],"additionalProperties":false}""",
    ).jsonObject

    val TAP = ToolSpec("tap", "Tap the screen at a point.", TAP_SCHEMA)

    /** Two tiny fake "images" (contents are irrelevant to the clients). */
    val PNG = Part.Image(byteArrayOf(1, 2, 3), ImageMediaType.Png, 1080, 2400)
    val JPEG = Part.Image(byteArrayOf(4, 5, 6), ImageMediaType.Jpeg, 540, 1200)

    /** System, one tool, stable goal text, volatile step text and two images. */
    fun request(reasoning: String? = null) = CloudRequest(
        system = "You operate a phone.",
        tools = listOf(TAP),
        turns = listOf(
            Turn(
                Role.User,
                listOf(
                    Part.Text("Goal: open settings.", endsStablePrefix = true),
                    Part.Text("Step 3. Previous screen, then current screen:"),
                    PNG,
                    JPEG,
                ),
            ),
        ),
        reasoning = reasoning,
        maxOutputTokens = 4096,
    )

    fun simple(text: String = "Hi") = CloudRequest(
        system = "",
        tools = emptyList(),
        turns = listOf(Turn(Role.User, listOf(Part.Text(text)))),
        maxOutputTokens = 64,
    )

    /** Normalises JSON text so a golden string can be compared byte-for-byte (key order kept). */
    fun canonical(json: String): String = Json.parseToJsonElement(json).toString()
}
