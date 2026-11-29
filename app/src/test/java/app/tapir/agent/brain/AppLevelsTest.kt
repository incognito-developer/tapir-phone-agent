package app.tapir.agent.brain

import app.tapir.agent.pilot.AppLevel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FinancialAppsTest {
    @Test
    fun knownAppsAndKeywords() {
        assertTrue(FinancialApps.isFinancial("viva.republica.toss", "토스"))
        assertTrue(FinancialApps.isFinancial("com.kakaobank.channel", null))
        assertTrue(FinancialApps.isFinancial("com.example.mybank", null))
        assertTrue(FinancialApps.isFinancial("com.example.app", "우리은행"))
        assertTrue(FinancialApps.isFinancial("com.example.app", "미래에셋증권"))
        assertTrue(FinancialApps.isFinancial("com.example.app", "네이버페이"))
        assertTrue(FinancialApps.isFinancial("com.example.app", "My Wallet"))
        assertTrue(FinancialApps.isFinancial("com.example.wallet.app", null))
    }

    @Test
    fun ordinaryAppsAreNot() {
        assertFalse(FinancialApps.isFinancial("com.facebook.katana", "페이스북"))
        assertFalse(FinancialApps.isFinancial("com.google.android.apps.maps", "Maps"))
        assertFalse(FinancialApps.isFinancial("com.example.notes", "Notes"))
        // "pay" only as a word or an ending, not inside another word.
        assertFalse(FinancialApps.isFinancial("com.example.payload", "Payload"))
    }
}

class AndroidAppPolicyTest {
    private class Facts(
        override val ownPackage: String = "app.tapir.agent",
        val labels: Map<String, String> = emptyMap(),
        val home: Set<String> = setOf("com.sec.android.app.launcher"),
        val admins: Set<String> = emptySet(),
    ) : AppFacts {
        override fun label(packageName: String) = labels[packageName]
        override fun homePackages() = home
        override fun deviceAdmins() = admins
    }

    private fun policy(facts: Facts = Facts(), store: LevelStore = MemoryLevelStore()) = AndroidAppPolicy(facts, store)

    @Test
    fun defaults() {
        val p = policy(Facts(labels = mapOf("com.example.app" to "우리은행")))
        assertEquals(AppLevel.ASK_EVERY_TIME, p.effective("com.example.notes"))
        assertEquals(AppLevel.FORBIDDEN, p.effective("viva.republica.toss"))
        assertEquals(AppLevel.FORBIDDEN, p.effective("com.example.app"))
        assertEquals(AppLevel.ALLOWED, p.effective("com.sec.android.app.launcher"))
    }

    @Test
    fun sensitiveAppsStartForbiddenAndCanBeChanged() {
        val p = policy(Facts(admins = setOf("com.example.mdm"), labels = mapOf("com.example.app" to "우리은행")))
        val expected = mapOf(
            "com.android.settings" to Sensitivity.SYSTEM_SETTINGS,
            "com.samsung.android.settings.intelligence" to Sensitivity.SYSTEM_SETTINGS,
            "com.android.packageinstaller" to Sensitivity.INSTALLS,
            "com.android.vending" to Sensitivity.INSTALLS,
            "com.sec.android.app.samsungapps" to Sensitivity.INSTALLS,
            "com.google.android.permissioncontroller" to Sensitivity.SYSTEM,
            "com.android.managedprovisioning" to Sensitivity.SYSTEM,
            "com.example.mdm" to Sensitivity.SYSTEM,
            "com.android.systemui" to Sensitivity.SYSTEM,
            "viva.republica.toss" to Sensitivity.FINANCE,
            "com.example.app" to Sensitivity.FINANCE,
        )
        for ((pkg, kind) in expected) {
            assertEquals(kind, p.sensitivity(pkg), pkg)
            assertFalse(p.locked(pkg), pkg)
            assertEquals(AppLevel.FORBIDDEN, p.effective(pkg), pkg)
            assertFalse(p.isChosen(pkg), pkg)
        }
        for (level in AppLevel.entries) {
            p.choose("com.android.settings", level)
            assertEquals(level, p.effective("com.android.settings"))
        }
        p.choose("com.example.mdm", AppLevel.EXTRA_CONFIRM)
        assertEquals(AppLevel.EXTRA_CONFIRM, p.effective("com.example.mdm"))
        assertTrue(p.isChosen("com.example.mdm"))
        assertNull(p.sensitivity("com.example.notes"))
    }

    @Test
    fun onlyTapirIsLocked() {
        val p = policy()
        for (pkg in listOf("app.tapir.agent", "app.tapir.agent.lab.hand")) {
            assertTrue(p.locked(pkg), pkg)
            assertEquals(AppLevel.FORBIDDEN, p.effective(pkg), pkg)
            p.choose(pkg, AppLevel.ALLOWED)
            assertEquals(AppLevel.FORBIDDEN, p.effective(pkg), pkg)
            assertFalse(p.isChosen(pkg), pkg)
        }
        assertFalse(p.locked("com.android.settings"))
        assertFalse(p.locked("app.tapir.agentx"))
    }

    @Test
    fun theUsersChoiceWinsAndIsKept() = runTest {
        val store = MemoryLevelStore()
        val p = policy(store = store)
        p.choose("viva.republica.toss", AppLevel.EXTRA_CONFIRM)
        assertEquals(AppLevel.EXTRA_CONFIRM, p.effective("viva.republica.toss"))
        assertEquals(AppLevel.EXTRA_CONFIRM, p.level("viva.republica.toss"))
        // A new policy over the same store reads it back.
        assertEquals(AppLevel.EXTRA_CONFIRM, policy(store = store).effective("viva.republica.toss"))
        assertEquals(mapOf("viva.republica.toss" to AppLevel.EXTRA_CONFIRM), p.chosen.value)
    }

    @Test
    fun pilotPortAnswers() = runTest {
        val p = policy()
        assertNull(p.level("com.example.notes"))
        assertEquals(AppLevel.ALLOWED, p.level("com.sec.android.app.launcher"))
        assertTrue(p.isFinancial("com.kakaobank.channel"))
        assertTrue(p.isSensitive("com.android.settings"))
        assertFalse(p.isSensitive("com.kakaobank.channel"), "financial apps are answered by isFinancial")
        assertFalse(p.isSensitive("com.example.notes"))
        p.setLevel("com.android.settings", AppLevel.ALLOWED)
        assertEquals(AppLevel.ALLOWED, p.level("com.android.settings"))
        p.setLevel("com.example.notes", AppLevel.ALLOWED)
        assertEquals(AppLevel.ALLOWED, p.level("com.example.notes"))
    }
}
