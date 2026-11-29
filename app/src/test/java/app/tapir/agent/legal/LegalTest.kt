package app.tapir.agent.legal

import java.io.File
import java.io.StringReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LegalTest {
    private val ko = "https://example.com/ko/privacy"
    private val en = "https://example.com/en/privacy"

    @Test
    fun koreanUsesTheKoreanPage_othersTheEnglishOne_fallingBackToKorean() {
        assertEquals(ko, LegalLinks.pick("ko", ko, en))
        assertEquals(en, LegalLinks.pick("en", ko, en))
        assertEquals(en, LegalLinks.pick("ja", ko, en))
        assertEquals(ko, LegalLinks.pick("en", ko, ""))
        assertEquals(ko, LegalLinks.pick("de", ko, "  "))
        // Korean never falls back to the English page.
        assertNull(LegalLinks.pick("ko", "", en))
        assertNull(LegalLinks.pick("en", "", ""))
    }

    @Test
    fun onlyHttpsAddressesWithAHostCount() {
        assertTrue(LegalLinks.usable("https://example.com/terms"))
        assertTrue(LegalLinks.usable(" HTTPS://example.com "))
        assertFalse(LegalLinks.usable(""))
        assertFalse(LegalLinks.usable("http://example.com/terms"))
        assertFalse(LegalLinks.usable("example.com/terms"))
        assertFalse(LegalLinks.usable("https://"))
        assertFalse(LegalLinks.usable("https:///path"))
        assertFalse(LegalLinks.usable("javascript:alert(1)"))
        assertFalse(LegalLinks.usable("file:///sdcard/terms.html"))
        assertFalse(LegalLinks.usable("https://exa mple.com"))
        // A non-https English address counts as not set: the Korean one is used.
        assertEquals(ko, LegalLinks.pick("en", ko, "http://example.com/en"))
        assertNull(LegalLinks.pick("ko", "ftp://example.com", en))
    }

    @Test
    fun eachPageHasItsOwnAddresses() {
        val a = LegalLinks.Addresses(privacyKo = ko, privacyEn = en, termsKo = "https://t.example/ko", termsEn = "")
        assertEquals(en, LegalLinks.address(LegalPage.PRIVACY_POLICY, "en", a))
        assertEquals("https://t.example/ko", LegalLinks.address(LegalPage.TERMS, "en", a))
        assertEquals("https://t.example/ko", LegalLinks.address(LegalPage.TERMS, "ko", a))
    }

    @Test
    fun theOpenSourceListIsReadSortedWithLicencesAndNotices() {
        val tsv = """
            org.jetbrains.kotlin:kotlin-stdlib:2.4.21	Apache-2.0
            com.google.ai.edge.litertlm:litertlm-android:0.19.1	Apache-2.0	oss/notices/a/LICENSE,oss/notices/a/THIRD_PARTY_NOTICE.txt
            androidx.core:core:1.18.0	Apache-2.0
            com.example:new-thing:1.0	?
            not a line
            broken::1.0	Apache-2.0
        """.trimIndent()
        val list = OssLicences.parse(tsv)
        assertEquals(
            listOf("androidx.core:core", "com.example:new-thing", "com.google.ai.edge.litertlm:litertlm-android", "org.jetbrains.kotlin:kotlin-stdlib"),
            list.map { it.coordinate },
        )
        val unreviewed = list.first { it.name == "new-thing" }
        assertNull(unreviewed.licence)
        assertEquals("1.0", unreviewed.version)

        val groups = OssLicences.licences(list)
        assertEquals(listOf("Apache-2.0"), groups.map { it.licence })
        assertEquals(3, groups.single().components.size) // the unreviewed one is under none
        assertEquals("Apache License 2.0", OssLicences.licenceName("Apache-2.0"))
        assertEquals("MIT", OssLicences.licenceName("MIT"))
        assertEquals("oss/licences/Apache-2.0.txt", OssLicences.licenceAsset("Apache-2.0"))

        val notices = OssLicences.notices(list)
        assertEquals(listOf("LICENSE", "THIRD_PARTY_NOTICE.txt"), notices.map { it.fileName })
        assertTrue(notices.all { it.component.name == "litertlm-android" })
    }

    @Test
    fun licencesAreOrderedByHowManyComponentsUseThem() {
        val list = OssLicences.parse("a:x:1\tMIT\nb:y:1\tApache-2.0\nc:z:1\tApache-2.0\nd:w:1\tBSD-3-Clause\n")
        assertEquals(listOf("Apache-2.0", "BSD-3-Clause", "MIT"), OssLicences.licences(list).map { it.licence })
    }

    @Test
    fun longTextsComeInBlocksThatEndAtBlankLines_andLoseNothing() {
        val text = (1..250).joinToString("\n") { i -> if (i % 50 == 0) "" else "line $i" }
        val blocks = mutableListOf<String>()
        TextBlocks.read(StringReader(text), softLines = 40, hardLines = 120) { blocks += it }
        // Breaks at the blank lines 50, 100, 150, 200 (each after at least 40 lines), then the rest.
        assertEquals(5, blocks.size)
        assertEquals("line 1", blocks[0].lines().first())
        assertEquals("line 49", blocks[0].lines().last())
        val kept = blocks.flatMap { it.lines() }.filter { it.isNotBlank() }
        assertEquals((1..250).filter { it % 50 != 0 }.map { "line $it" }, kept)
    }

    @Test
    fun aTextWithoutBlankLinesIsCutAtTheHardLimit() {
        val blocks = mutableListOf<String>()
        TextBlocks.read(StringReader((1..300).joinToString("\n") { "x$it" }), softLines = 40, hardLines = 120) { blocks += it }
        assertEquals(listOf(120, 120, 60), blocks.map { it.lines().size })
        val none = mutableListOf<String>()
        TextBlocks.read(StringReader("\n\n  \n")) { none += it }
        assertTrue(none.isEmpty())
    }

    @Test
    fun theBundledApacheTextAndTheRulesFileAgree() {
        // Every licence a rule names has its full text next to the rules (the build also checks).
        val oss = File("oss")
        val ids = oss.resolve("licence-rules.txt").readLines()
            .map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }
            .map { it.split(Regex("\\s+"))[1] }.toSet()
        assertTrue(ids.isNotEmpty())
        for (id in ids) assertTrue(oss.resolve("licences/$id.txt").isFile, "missing text for $id")
        assertTrue("Apache License" in oss.resolve("licences/Apache-2.0.txt").readText())
    }
}
