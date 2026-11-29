package app.tapir.agent.ui.settings

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.text.NumberFormat
import java.util.Locale

/**
 * Token counts the user types (the per-task budget, token limits): digits only, shown with the
 * locale's grouping, restated in words ("1M", "100만"). Pure (unit-tested).
 */
internal object TokenAmounts {
    /** The largest count accepted. */
    const val MAX: Long = 1_000_000_000L

    /** The per-task budget when the user has not chosen one. */
    const val DEFAULT_TASK_BUDGET: Long = 1_000_000L

    /** Below this a step with two screenshots may already use more: shown as a warning, still accepted. */
    const val LOW_TASK_BUDGET: Long = 20_000L

    /** The old chip values (`TaskBudget` enum names) → tokens; NONE = no limit. */
    private val LEGACY = mapOf("K500" to 500_000L, "M1" to 1_000_000L, "M3" to 3_000_000L)

    /**
     * What the field keeps after an edit: digits only, no leading zeros, at most [MAX]. An edit
     * that would go past [MAX] keeps [previous].
     */
    fun digits(raw: String, previous: String = ""): String {
        val d = raw.filter { it in '0'..'9' }.trimStart('0')
        if (d.isEmpty()) return ""
        if (d.length > MAX.toString().length || d.toLong() > MAX) return previous
        return d
    }

    /** The field's digits as a count; empty or 0 = no limit (null). */
    fun parse(digits: String): Long? = digits.filter { it in '0'..'9' }.trimStart('0')
        .takeIf { it.isNotEmpty() && it.length <= MAX.toString().length }
        ?.toLong()?.takeIf { it in 1..MAX }

    /** The stored budget: a number in 1..[MAX]; JSON null = no limit; anything else = [fallback]. */
    fun decode(e: JsonElement?, fallback: Long?): Long? = when {
        e == null -> fallback
        e is JsonNull -> null
        e is JsonPrimitive && !e.isString -> when (val v = e.longOrNull) {
            null -> fallback
            0L -> null
            in 1..MAX -> v
            else -> fallback
        }
        else -> fallback
    }

    /** The old enum value ("K500", "M1", "M3", "NONE"), or [fallback] for anything else. */
    fun migrate(legacy: String?, fallback: Long?): Long? = when (legacy) {
        null -> fallback
        "NONE" -> null
        else -> LEGACY[legacy] ?: fallback
    }

    /** e.g. 1000000 → "1,000,000" (en), "1.000.000" (de). */
    fun group(n: Long, locale: Locale): String = NumberFormat.getIntegerInstance(locale).apply { isGroupingUsed = true }.format(n)

    /**
     * The number in words for the hint line: "1M", "1.5M", "500K", "1B" (English and others),
     * "100만", "1억 5000만" (Korean). [approximate] when the short form drops something.
     */
    data class Words(val number: String, val approximate: Boolean)

    fun words(n: Long, locale: Locale): Words = if (locale.language == "ko") korean(n) else latin(n, locale)

    private fun latin(n: Long, locale: Locale): Words {
        val (unit, suffix) = when {
            n >= 1_000_000_000L -> 1_000_000_000L to "B"
            n >= 1_000_000L -> 1_000_000L to "M"
            n >= 1_000L -> 1_000L to "K"
            else -> return Words(group(n, locale), false)
        }
        val tenths = n * 10 / unit
        val exact = tenths * unit == n * 10
        val whole = tenths / 10
        val frac = tenths % 10
        val sep = java.text.DecimalFormatSymbols.getInstance(locale).decimalSeparator
        val num = if (frac == 0L) "$whole" else "$whole$sep$frac"
        return Words(num + suffix, !exact)
    }

    private fun korean(n: Long): Words {
        val eok = n / 100_000_000L
        val man = (n % 100_000_000L) / 10_000L
        val rest = n % 10_000L
        if (eok == 0L && man == 0L) return Words(n.toString(), false)
        val parts = buildList {
            if (eok > 0) add("${eok}억")
            if (man > 0) add("${man}만")
        }
        return Words(parts.joinToString(" "), rest != 0L)
    }

    /**
     * Offset mapping for a grouped display of [digits] ([formatted] = [group] of it): the n-th
     * digit of the field is the n-th digit character of the shown text.
     */
    fun toShown(formatted: String, digitOffset: Int): Int {
        if (digitOffset <= 0) return 0
        var seen = 0
        for (i in formatted.indices) {
            if (formatted[i].isDigit()) {
                seen++
                if (seen == digitOffset) return i + 1
            }
        }
        return formatted.length
    }

    fun toDigits(formatted: String, shownOffset: Int): Int =
        formatted.take(shownOffset.coerceIn(0, formatted.length)).count { it.isDigit() }
}
