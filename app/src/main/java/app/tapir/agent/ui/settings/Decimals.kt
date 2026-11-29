package app.tapir.agent.ui.settings

import java.math.BigDecimal

/** Decimal input as typed: `.` or `,` as the decimal separator, no sign, no grouping. Pure. */
internal object Decimals {
    /** The largest money limit: $1,000,000.00. */
    const val MAX_CENTS = 100_000_000L

    /**
     * What a field keeps after an edit: digits and at most one separator (shown as typed), at most
     * [maxDecimals] digits after it; anything else keeps [previous].
     */
    fun filter(raw: String, maxDecimals: Int, previous: String = ""): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        if (t.any { !it.isDigit() && it != '.' && it != ',' }) return previous
        val seps = t.count { it == '.' || it == ',' }
        if (seps > 1) return previous
        val decimals = if (seps == 0) 0 else t.length - 1 - t.indexOfFirst { it == '.' || it == ',' }
        if (decimals > maxDecimals || t.length > 16) return previous
        return t
    }

    /** "1.5", "1,5", "0,075" → the number; null for empty, bad or more than [maxDecimals] decimals. */
    fun parse(text: String, maxDecimals: Int): BigDecimal? {
        val t = text.trim().replace(',', '.')
        if (t.isEmpty() || t == "." || !t.all { it.isDigit() || it == '.' } || t.count { it == '.' } > 1) return null
        val v = try {
            BigDecimal(if (t.startsWith('.')) "0$t" else t)
        } catch (e: NumberFormatException) {
            return null
        }
        return v.takeIf { it.scale() <= maxDecimals || it.stripTrailingZeros().scale() <= maxDecimals }
    }

    /** A money amount in cents (up to 2 decimals); empty or 0 = none (null); more than [maxCents] is [maxCents]. */
    fun cents(text: String, maxCents: Long = MAX_CENTS): Long? {
        val v = parse(text, 2) ?: return null
        val c = v.movePointRight(2).setScale(0).toLong()
        return if (c <= 0) null else c.coerceAtMost(maxCents)
    }

    /** "12.5" (no trailing zeros, `.` as separator) for a field's starting text. */
    fun plain(v: Double): String = BigDecimal.valueOf(v).stripTrailingZeros().toPlainString()

    fun plainCents(cents: Long): String = BigDecimal.valueOf(cents, 2).stripTrailingZeros().toPlainString()
}
