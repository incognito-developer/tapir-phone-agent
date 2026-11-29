package app.tapir.agent.ui.history

import app.tapir.agent.chat.ConversationHeader
import app.tapir.agent.chat.usdText
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** Pure: 950, 1.5k, 182k, 1.2M, 35M. */
internal fun compactTokens(n: Long): String {
    if (n < 1_000) return n.coerceAtLeast(0).toString()
    if (n < 999_500) {
        return if (n < 9_950) oneDecimal(n / 100.0) + "k" else ((n + 500) / 1_000).toString() + "k"
    }
    return if (n < 9_950_000) oneDecimal(n / 100_000.0) + "M" else ((n + 500_000) / 1_000_000).toString() + "M"
}

/** [tenths] rounded to one decimal, without a trailing ".0". */
private fun oneDecimal(tenths: Double): String {
    val t = Math.round(tenths)
    return if (t % 10 == 0L) (t / 10).toString() else "${t / 10}.${t % 10}"
}

/** A moment in the device's language and time zone; null if unknown. Pure. */
internal fun historyDateTime(millis: Long, locale: Locale, zone: ZoneId): String? {
    if (millis <= 0) return null
    return DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
        .withLocale(locale)
        .format(Instant.ofEpochMilli(millis).atZone(zone))
}

/** The words of a conversation's line, from resources in the app and plain in tests. */
internal interface ConversationWords {
    fun tasks(n: Int): String
    fun noTasks(): String
    fun tokens(compact: String): String
    fun estimatedCost(usd: String): String
}

/** The muted line under a conversation's title: "3 tasks · 182k tokens · about $0.42", the cost only when known. Pure. */
internal fun conversationMeta(h: ConversationHeader, words: ConversationWords): String {
    if (h.tasks <= 0) return words.noTasks()
    return listOfNotNull(
        words.tasks(h.tasks),
        words.tokens(compactTokens(h.tokens)),
        h.costUsd?.let { words.estimatedCost(usdText(it)) },
    ).joinToString(" · ")
}
