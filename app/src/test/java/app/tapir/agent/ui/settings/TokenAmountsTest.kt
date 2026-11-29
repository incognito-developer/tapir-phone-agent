package app.tapir.agent.ui.settings

import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TokenAmountsTest {
    @Test
    fun theFieldKeepsDigitsOnlyUpToOneBillion() {
        assertEquals("1000000", TokenAmounts.digits("1,000,000"))
        assertEquals("1234", TokenAmounts.digits("00 1a2b3c4"))
        assertEquals("", TokenAmounts.digits("000"))
        assertEquals("", TokenAmounts.digits(""))
        assertEquals("1000000000", TokenAmounts.digits("1000000000"))
        assertEquals("100000000", TokenAmounts.digits("1000000001", previous = "100000000"))
        assertEquals("5", TokenAmounts.digits("99999999999999999999999", previous = "5"))
    }

    @Test
    fun emptyOrZeroIsNoLimit() {
        assertNull(TokenAmounts.parse(""))
        assertNull(TokenAmounts.parse("0"))
        assertNull(TokenAmounts.parse("000"))
        assertEquals(1L, TokenAmounts.parse("1"))
        assertEquals(19_999L, TokenAmounts.parse("19999"))
        assertEquals(1_000_000_000L, TokenAmounts.parse("1000000000"))
        assertNull(TokenAmounts.parse("1000000001"))
    }

    @Test
    fun groupingFollowsTheLocale() {
        assertEquals("1,000,000", TokenAmounts.group(1_000_000, Locale.US))
        assertEquals("1,000,000", TokenAmounts.group(1_000_000, Locale.KOREA))
        assertEquals("1.000.000", TokenAmounts.group(1_000_000, Locale.GERMANY))
        assertEquals("999", TokenAmounts.group(999, Locale.US))
    }

    @Test
    fun wordsInEnglish() {
        fun w(n: Long) = TokenAmounts.words(n, Locale.US)
        assertEquals(TokenAmounts.Words("1M", false), w(1_000_000))
        assertEquals(TokenAmounts.Words("500K", false), w(500_000))
        assertEquals(TokenAmounts.Words("1.5M", false), w(1_500_000))
        assertEquals(TokenAmounts.Words("1.2M", true), w(1_234_567))
        assertEquals(TokenAmounts.Words("1B", false), w(1_000_000_000))
        assertEquals(TokenAmounts.Words("800", false), w(800))
        assertEquals(TokenAmounts.Words("20K", false), w(20_000))
    }

    @Test
    fun wordsInKorean() {
        fun w(n: Long) = TokenAmounts.words(n, Locale.KOREA)
        assertEquals(TokenAmounts.Words("100만", false), w(1_000_000))
        assertEquals(TokenAmounts.Words("50만", false), w(500_000))
        assertEquals(TokenAmounts.Words("10억", false), w(1_000_000_000))
        assertEquals(TokenAmounts.Words("1억 5000만", false), w(150_000_000))
        assertEquals(TokenAmounts.Words("123만", true), w(1_234_567))
        assertEquals(TokenAmounts.Words("8000", false), w(8_000))
    }

    @Test
    fun cursorMapsBetweenDigitsAndTheGroupedText() {
        val shown = "1,234,567"
        assertEquals(0, TokenAmounts.toShown(shown, 0))
        assertEquals(1, TokenAmounts.toShown(shown, 1))
        assertEquals(3, TokenAmounts.toShown(shown, 2))
        assertEquals(9, TokenAmounts.toShown(shown, 7))
        assertEquals(1, TokenAmounts.toDigits(shown, 2))
        assertEquals(7, TokenAmounts.toDigits(shown, 9))
        assertEquals(0, TokenAmounts.toDigits(shown, 0))
    }
}
