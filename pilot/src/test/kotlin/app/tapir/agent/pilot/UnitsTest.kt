package app.tapir.agent.pilot

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoordinatesTest {
    private val px = CoordinateConvention.PIXELS
    private val n = CoordinateConvention.NORMALISED_1000

    @Test
    fun pixelsToFractionsIncludingTheEdges() {
        assertEquals(0f, Coordinates.toFraction(0.0, px, 1080))
        assertEquals(0.5f, Coordinates.toFraction(540.0, px, 1080))
        assertEquals(1f, Coordinates.toFraction(1080.0, px, 1080))
        assertNull(Coordinates.toFraction(1080.01, px, 1080))
        assertNull(Coordinates.toFraction(-0.01, px, 1080))
        assertNull(Coordinates.toFraction(Double.NaN, px, 1080))
        assertNull(Coordinates.toFraction(10.0, px, 0))
    }

    @Test
    fun normalisedToFractionsIncludingTheEdges() {
        assertEquals(0f, Coordinates.toFraction(0.0, n, 1))
        assertEquals(0.25f, Coordinates.toFraction(250.0, n, 99999))
        assertEquals(1f, Coordinates.toFraction(1000.0, n, 1))
        assertNull(Coordinates.toFraction(1000.5, n, 1))
        assertNull(Coordinates.toFraction(Double.POSITIVE_INFINITY, n, 1))
    }

    @Test
    fun fractionsBackToTheModelsConventionRoundHalfUp() {
        assertEquals(540, Coordinates.fromFraction(0.5f, px, 1080))
        assertEquals(1, Coordinates.fromFraction(0.5f / 1080 * 1.0001f, px, 1080)) // 0.50005 px rounds up
        assertEquals(0, Coordinates.fromFraction(0.4f / 1080, px, 1080))
        assertEquals(1000, Coordinates.fromFraction(1.2f, n, 1))
        assertEquals(0, Coordinates.fromFraction(-1f, n, 1))
        assertEquals(333, Coordinates.fromFraction(1f / 3, n, 1))
        assertEquals(667, Coordinates.fromFraction(2f / 3, n, 1))
    }

    @Test
    fun roundTripThroughBothConventions() {
        for (v in listOf(0, 1, 539, 540, 1079, 1080)) {
            assertEquals(v, Coordinates.fromFraction(Coordinates.toFraction(v.toDouble(), px, 1080)!!, px, 1080))
        }
        for (v in listOf(0, 1, 499, 500, 999, 1000)) {
            assertEquals(v, Coordinates.fromFraction(Coordinates.toFraction(v.toDouble(), n, 1)!!, n, 1))
        }
    }

    @Test
    fun screenPixelsStayOnTheScreen() {
        assertEquals(0f, Coordinates.toScreen(0f, 1080))
        assertEquals(540f, Coordinates.toScreen(0.5f, 1080))
        assertEquals(1079f, Coordinates.toScreen(1f, 1080))
    }

    @Test
    fun boxCentreAndItsChecks() {
        assertEquals(Point(0.5f, 0.25f), Coordinates.boxCentre(200.0, 400.0, 300.0, 600.0))
        assertEquals(Point(0f, 1f), Coordinates.boxCentre(1000.0, 0.0, 1000.0, 0.0))
        assertNull(Coordinates.boxCentre(300.0, 400.0, 200.0, 600.0), "ymin > ymax")
        assertNull(Coordinates.boxCentre(200.0, 600.0, 300.0, 400.0), "xmin > xmax")
        assertNull(Coordinates.boxCentre(-1.0, 0.0, 10.0, 10.0))
        assertNull(Coordinates.boxCentre(0.0, 0.0, 10.0, 1000.1))
    }

    @Test
    fun boxSwipeEndsInsideTheScreen() {
        assertEquals(Point(0.5f, 0.4f), Coordinates.swipeEnd(Point(0.5f, 0.8f), "up"))
        assertEquals(Point(0.98f, 0.5f), Coordinates.swipeEnd(Point(0.9f, 0.5f), "RIGHT"))
        assertNull(Coordinates.swipeEnd(Point(0.5f, 0.5f), "diagonal"))
    }
}

class ActionParserTest {
    private val pixels = ActionParser(CoordinateConvention.PIXELS, ScreenSize(1080, 2400))
    private val boxes = ActionParser(CoordinateConvention.BOX_1000, ScreenSize(1080, 2400))

    private fun problem(p: ActionParser, c: ToolCall) = assertIs<Parsed.Invalid>(p.parse(c)).problem
    private fun ok(p: ActionParser, c: ToolCall) = assertIs<Parsed.Ok>(p.parse(c)).action

    @Test
    fun fullMetaIsRead() {
        val a = ok(
            pixels,
            tap(
                540, 1200, "Tap it",
                "expected" to "a menu", "previous_outcome" to "FAILED", "previous_note" to "nothing happened",
                "risky" to "true", "risk_reason" to "pays", "memo" to listOf(" price 5 ", ""),
            ),
        )
        assertEquals(Meta("Tap it", "a menu", Outcome.FAILED, "nothing happened", true, "pays", listOf("price 5")), a.meta)
        assertEquals("tap(540, 1200)", a.label)
    }

    @Test
    fun numbersMayArriveAsStringsAndFractionsAreShortened() {
        val a = ok(pixels, call("tap", "x" to "540.25", "y" to 7, "intent" to "t"))
        assertEquals("tap(540.3, 7)", a.label)
    }

    @Test
    fun malformedShapesAreExplained() {
        assertTrue("\"x\" must be a number" in problem(pixels, call("tap", "x" to "left", "y" to 1, "intent" to "t")))
        assertTrue("\"x\" has the wrong type" in problem(pixels, call("tap", "x" to listOf(1), "y" to 1, "intent" to "t")))
        assertTrue("\"intent\" is empty" in problem(pixels, call("back", "intent" to "  ")))
        assertTrue("\"text\" is empty" in problem(pixels, call("type_text", "text" to "", "intent" to "t")))
        assertTrue("\"success\" must be true or false" in problem(pixels, call("finish", "success" to "maybe", "summary" to "s", "intent" to "t")))
        assertTrue("at most 6 choices" in problem(pixels, call("ask_user", "question" to "q", "choices" to List(7) { "c$it" }, "intent" to "t")))
        assertTrue("duration_ms = 9000" in problem(pixels, call("swipe", "x1" to 1, "y1" to 1, "x2" to 2, "y2" to 2, "duration_ms" to 9000, "intent" to "t")))
    }

    /** Without strict tool use nothing guarantees the shape: every tool explains every bad shape. */
    @Test
    fun everyToolExplainsMissingAndWrongTypedArgumentsWithoutThrowing() {
        val valid = mapOf(
            "tap" to args("x" to 1, "y" to 1, "intent" to "t"),
            "long_press" to args("x" to 1, "y" to 1, "intent" to "t"),
            "swipe" to args("x1" to 1, "y1" to 1, "x2" to 2, "y2" to 2, "intent" to "t"),
            "type_text" to args("text" to "hi", "intent" to "t"),
            "edit_text" to args("find" to "a", "replace_with" to "b", "intent" to "t"),
            "select_all" to args("intent" to "t"),
            "move_cursor" to args("to" to "left", "intent" to "t"),
            "delete_text" to args("count" to 1, "intent" to "t"),
            "press_enter" to args("intent" to "t"),
            "back" to args("intent" to "t"),
            "home" to args("intent" to "t"),
            "open_app" to args("app" to "Maps", "intent" to "t"),
            "wait" to args("seconds" to 2, "intent" to "t"),
            "ask_user" to args("question" to "q", "intent" to "t"),
            "hand_over" to args("message" to "m", "intent" to "t"),
            "finish" to args("success" to true, "summary" to "s", "intent" to "t"),
            "reply" to args("text" to "hi"),
        )
        assertEquals(Tools.specs(CoordinateConvention.PIXELS).map { it.name }.toSet(), valid.keys)
        val wrong = listOf<Any?>(null, true, listOf(1), args("a" to 1), "NaN", "Infinity", "")
        for ((name, good) in valid) {
            // Valid, also with an unknown extra property (ignored).
            assertIs<Parsed.Ok>(pixels.parse(ToolCall("c", name, JsonObject(good + ("surprise" to JsonPrimitive(1))))), name)
            for (key in good.keys) {
                // Missing: a sentence naming the field (never an exception).
                val missing = problem(pixels, ToolCall("c", name, JsonObject(good - key)))
                assertTrue(key in missing && name in missing, "$name without $key: $missing")
                for (w in wrong) {
                    val r = pixels.parse(ToolCall("c", name, JsonObject(good + (key to json(w)))))
                    // Some odd values are fine for text fields (a number is its text); none may throw.
                    if (r is Parsed.Invalid) assertTrue(name in r.problem, r.problem)
                }
            }
        }
        // The optional screen fields: wrong types are explained, absent ones are harmless defaults.
        assertTrue("\"risky\" must be true or false" in problem(pixels, tap(1, 1, "t", "risky" to 1)))
        assertTrue("\"memo\" must be a list of strings" in problem(pixels, tap(1, 1, "t", "memo" to args("a" to 1))))
        assertTrue("\"duration_ms\" must be a number" in problem(pixels, call("swipe", "x1" to 1, "y1" to 1, "x2" to 2, "y2" to 2, "duration_ms" to "NaN", "intent" to "t")))
        assertTrue("\"seconds\" must be a number" in problem(pixels, call("wait", "seconds" to "Infinity", "intent" to "t")))
        assertEquals(Meta("t", "", Outcome.NONE, "", false, "", emptyList()), ok(pixels, tap(1, 1, "t")).meta)
    }

    @Test
    fun argumentsTheBrainCouldNotReadAreExplained() {
        val broken = ToolCall("c", "tap", JsonObject(emptyMap()), "the arguments were not a complete JSON object (cut off or malformed)")
        val p = problem(pixels, broken)
        assertTrue(p.startsWith("tap: the arguments were not a complete JSON object"), p)
        assertTrue("Send the call again" in p)
    }

    @Test
    fun aimedActionsNeedAScreenshot() {
        val blind = ActionParser(CoordinateConvention.PIXELS, null)
        assertTrue("no current screenshot" in problem(blind, tap(1, 1)))
        assertIs<Parsed.Ok>(blind.parse(back()))
        assertIs<Parsed.Ok>(blind.parse(openApp("Maps")))
    }

    @Test
    fun boxTargetsUseTheirCentre() {
        val a = assertIs<Action.Tap>(ok(boxes, call("tap", "box" to listOf(400, 80, 470, 920), "intent" to "t")))
        assertEquals(Point(0.5f, 0.435f), a.at)
        assertEquals("tap([400, 80, 470, 920])", a.label)
        assertTrue("must be [ymin, xmin, ymax, xmax]" in problem(boxes, call("tap", "box" to listOf(1, 2, 3), "intent" to "t")))
        assertTrue("must lie within 0-1000" in problem(boxes, call("tap", "box" to listOf(1, 2, 3, 1001), "intent" to "t")))
        assertTrue("ymin <= ymax" in problem(boxes, call("tap", "box" to listOf(500, 2, 3, 4), "intent" to "t")))
        assertTrue("\"box\" is missing" in problem(boxes, call("long_press", "x" to 1, "y" to 1, "intent" to "t")))
    }

    @Test
    fun boxSwipeIsABoxAndADirection() {
        val s = assertIs<Action.Swipe>(ok(boxes, call("swipe", "box" to listOf(700, 400, 800, 600), "direction" to "up", "intent" to "t")))
        assertEquals(Point(0.5f, 0.75f), s.from)
        assertEquals(0.35f, s.to.y, 1e-6f)
        assertEquals(300, s.durationMillis.toInt())
        assertTrue("direction must be one of" in problem(boxes, call("swipe", "box" to listOf(1, 1, 2, 2), "direction" to "around", "intent" to "t")))
    }
}

class ToolsTest {
    private val allowedKeys = setOf("type", "description", "properties", "required", "additionalProperties", "enum", "items")

    private fun check(schema: JsonObject) {
        assertTrue(schema.keys.all { it in allowedKeys }, "only basic schema features: ${schema.keys}")
        val type = schema["type"]!!.jsonPrimitive.content
        assertTrue(type in setOf("object", "string", "integer", "number", "boolean", "array"))
        if (type == "object") {
            val props = schema["properties"] as JsonObject
            assertEquals(props.keys, (schema["required"] as JsonArray).map { it.jsonPrimitive.content }.toSet(), "all required (strict)")
            assertEquals(JsonPrimitive(false), schema["additionalProperties"])
            props.values.forEach { check(it as JsonObject) }
        }
        (schema["items"] as? JsonObject)?.let(::check)
    }

    @Test
    fun everyConventionUsesOnlyBasicStrictSchemas() {
        for (c in CoordinateConvention.entries) {
            val specs = Tools.specs(c)
            assertEquals(
                listOf("tap", "long_press", "swipe", "type_text", "edit_text", "select_all", "move_cursor", "delete_text", "press_enter", "back", "home", "open_app", "wait", "ask_user", "hand_over", "finish", "reply"),
                specs.map { it.name },
            )
            specs.forEach { check(it.inputSchema) }
        }
    }

    @Test
    fun screenActionsCarryTheCommonFields() {
        val tap = Tools.specs(CoordinateConvention.PIXELS).first { it.name == "tap" }.inputSchema["properties"] as JsonObject
        assertEquals(setOf("x", "y", "intent", "expected", "previous_outcome", "previous_note", "risky", "risk_reason", "memo"), tap.keys)
        val finish = Tools.specs(CoordinateConvention.PIXELS).first { it.name == "finish" }.inputSchema["properties"] as JsonObject
        assertEquals(setOf("success", "summary", "rationale", "intent", "previous_outcome", "previous_note", "memo"), finish.keys)
    }
}

class RiskWordsTest {
    @Test
    fun englishMatchesWholeWords() {
        val w = RiskWords.CONFIRM
        assertEquals("pay(s|ing|ment|ments)?", w.match("Tap Pay now"))
        assertEquals("send(s|ing)?", w.match("Tap SEND"))
        assertNull(w.match("Open the spaying guide"), "pay inside a word")
        assertNull(w.match("Scroll in order to see more"))
        assertTrue(w.match("Place the order") != null)
        assertTrue(w.match("Delete the photo") != null)
    }

    @Test
    fun koreanMatchesInsideWords() {
        val w = RiskWords.CONFIRM
        assertTrue(w.match("결제하기 누르기") != null)
        assertTrue(w.match("메시지 보내기") != null)
        assertTrue(w.match("앱 설치") != null)
        assertNull(w.match("검색창 누르기"))
    }

    @Test
    fun secretsAndExtension() {
        assertTrue(RiskWords.VALUE.match("Type the PIN") != null)
        assertTrue(RiskWords.VALUE.match("인증번호 입력") != null)
        assertNull(RiskWords.VALUE.match("Open the shopping list"))
        assertTrue(RiskWords(listOf("reserve")).match("Reserve a table") != null)
    }
}

class AppResolverTest {
    private val apps = listOf(
        LaunchableApp("com.google.android.apps.maps", "Maps"),
        LaunchableApp("com.kakao.map", "카카오맵"),
        LaunchableApp("com.naver.map", "네이버 지도"),
        LaunchableApp("com.example.mail", "Mail"),
        LaunchableApp("com.example.gmail", "Gmail"),
    )

    @Test
    fun resolvesPackagesLabelsAndUniqueParts() {
        assertEquals("com.kakao.map", (AppResolver.resolve("com.kakao.map", apps) as AppResolver.Result.Found).app.packageName)
        assertEquals("com.example.mail", (AppResolver.resolve("mail", apps) as AppResolver.Result.Found).app.packageName)
        assertEquals("com.kakao.map", (AppResolver.resolve("카카오", apps) as AppResolver.Result.Found).app.packageName)
    }

    @Test
    fun ambiguousAndMissingAreExplained() {
        val amb = assertIs<AppResolver.Result.Problem>(AppResolver.resolve("ma", apps)).problem
        assertTrue("Several apps match" in amb && "카카오맵" !in amb && "Maps (com.google.android.apps.maps)" in amb)
        assertTrue("No installed app matches" in assertIs<AppResolver.Result.Problem>(AppResolver.resolve("Uber", apps)).problem)
    }
}
