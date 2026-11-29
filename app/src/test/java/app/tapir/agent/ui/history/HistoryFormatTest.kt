package app.tapir.agent.ui.history

import app.tapir.agent.ui.notices.noticeTimeText
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HistoryFormatTest {
    @Test
    fun compactTokenCounts() {
        assertEquals("0", compactTokens(0))
        assertEquals("950", compactTokens(950))
        assertEquals("1k", compactTokens(1_000))
        assertEquals("1.5k", compactTokens(1_500))
        assertEquals("9.9k", compactTokens(9_949))
        assertEquals("10k", compactTokens(9_950))
        assertEquals("182k", compactTokens(182_400))
        assertEquals("999k", compactTokens(999_499))
        assertEquals("1M", compactTokens(999_500))
        assertEquals("1.2M", compactTokens(1_234_567))
        assertEquals("10M", compactTokens(9_950_000))
        assertEquals("35M", compactTokens(35_200_000))
    }

    @Test
    fun dateAndTimeFollowTheDevice() {
        val zone = ZoneId.of("Asia/Seoul")
        assertNull(historyDateTime(0, Locale.US, zone))
        val en = historyDateTime(1_700_000_000_000, Locale.US, zone)!!
        assertTrue("2023" in en && "Nov" in en, en)
        val ko = historyDateTime(1_700_000_000_000, Locale.KOREA, zone)!!
        assertTrue("2023" in ko && "11" in ko, ko)
    }

    @Test
    fun noticeTimeIsTheTimeTodayAndTheDateBefore() {
        val zone = ZoneId.of("Asia/Seoul")
        val now = ZonedDateTime.of(2026, 11, 22, 18, 0, 0, 0, zone).toInstant().toEpochMilli()
        val morning = ZonedDateTime.of(2026, 11, 22, 9, 5, 0, 0, zone).toInstant().toEpochMilli()
        val yesterday = ZonedDateTime.of(2026, 11, 21, 23, 0, 0, 0, zone).toInstant().toEpochMilli()
        val today = noticeTimeText(morning, now, Locale.US, zone)
        assertTrue("9:05" in today && "2026" !in today, today)
        val before = noticeTimeText(yesterday, now, Locale.US, zone)
        assertTrue("Nov" in before && "21" in before, before)
    }

    private object ConvWords : ConversationWords {
        override fun tasks(n: Int) = "$n tasks"
        override fun noTasks() = "No tasks yet"
        override fun tokens(compact: String) = "$compact tokens"
        override fun estimatedCost(usd: String) = "about $$usd"
    }

    @Test
    fun aConversationsLineSaysItsTasksTokensAndTheCostOnlyWhenKnown() {
        val h = app.tapir.agent.chat.ConversationHeader("c1", "t", 1, 2, messages = 2, tasks = 3, tokens = 182_400, costUsd = 0.42)
        assertEquals("3 tasks · 182k tokens · about $0.42", conversationMeta(h, ConvWords))
        assertEquals("3 tasks · 182k tokens", conversationMeta(h.copy(costUsd = null), ConvWords))
        assertEquals("No tasks yet", conversationMeta(h.copy(tasks = 0, tokens = 0), ConvWords))
    }
}
