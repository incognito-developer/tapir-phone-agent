package app.tapir.agent.hand.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class HandLauncherTest {
    @Test
    fun buildsDetachedAppProcessCommand() {
        val cmd = HandLauncher.buildCommand(
            apkPath = "/data/app/~~a1b2==/app.tapir.agent-x_y==/base.apk",
            packageName = "app.tapir.agent",
            userId = 0,
            token = "0123456789abcdef0123456789abcdef",
        )
        assertEquals(
            "CLASSPATH='/data/app/~~a1b2==/app.tapir.agent-x_y==/base.apk' setsid app_process /system/bin " +
                "--nice-name=tapir_hand app.tapir.agent.hand.server.HandMain " +
                "--package app.tapir.agent --user 0 --token 0123456789abcdef0123456789abcdef " +
                "</dev/null >/dev/null 2>&1 &",
            cmd,
        )
    }

    @Test
    fun quotesApostrophesInPath() {
        val cmd = HandLauncher.buildCommand("/x/it's.apk", "a.b", 10, "00112233445566778899aabbccddeeff")
        assert(cmd.startsWith("CLASSPATH='/x/it'\\''s.apk' "))
        assert(cmd.contains("--user 10 "))
    }

    @Test
    fun appendsIdleTimeout() {
        val cmd = HandLauncher.buildCommand("/a.apk", "a.b", 0, "00112233445566778899aabbccddeeff", 0L)
        assertEquals(
            "CLASSPATH='/a.apk' setsid app_process /system/bin --nice-name=tapir_hand " +
                "app.tapir.agent.hand.server.HandMain --package a.b --user 0 " +
                "--token 00112233445566778899aabbccddeeff --idle-timeout 0 </dev/null >/dev/null 2>&1 &",
            cmd,
        )
        assert(HandLauncher.buildCommand("/a.apk", "a.b", 0, "00112233445566778899aabbccddeeff", 60_000L)
            .contains(" --idle-timeout 60000 </dev/null"))
        assertFailsWith<IllegalArgumentException> {
            HandLauncher.buildCommand("/a.apk", "a.b", 0, "00112233445566778899aabbccddeeff", 5L)
        }
        assertEquals(600_000L, HandLauncher.DEFAULT_IDLE_TIMEOUT_MILLIS)
    }

    @Test
    fun rejectsInjection() {
        assertFailsWith<IllegalArgumentException> { HandLauncher.buildCommand("/a.apk", "a.b; rm", 0, "00112233445566778899aabbccddeeff") }
        assertFailsWith<IllegalArgumentException> { HandLauncher.buildCommand("/a.apk", "a.b", 0, "zz; reboot") }
    }

    @Test
    fun redactsTokenForLogs() {
        val token = "3e2a0cb389ef84ade1b3e395f463068c5a0ef00d76ae933aca5b3c9f981dcc5f"
        val cmd = HandLauncher.buildCommand("/data/app/x/base.apk", "app.tapir.agent.lab.hand", 0, token, 2_000L)
        val logged = HandLauncher.redactForLog(cmd)
        kotlin.test.assertFalse(token in logged)
        kotlin.test.assertTrue("--token <redacted> --idle-timeout 2000" in logged)
        assertEquals("a --token=<redacted> b", HandLauncher.redactForLog("a --token=abc b"))
        assertEquals("no token here", HandLauncher.redactForLog("no token here"))
    }
}
