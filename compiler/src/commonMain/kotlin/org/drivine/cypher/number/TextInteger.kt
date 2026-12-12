package org.drivine.cypher.number

import org.drivine.DrivineInternalApi

/**
 * A decimal text read as Neo4j's `toInteger()` reads it (liberation-data/drivine-cypher-spec#668), the text with ASCII's
 * spaces taken off its ends. Neo4j reads it with Java's `Long.parseLong`, else with `new BigDecimal(text)`, else with
 * `Double.parseDouble`, and so this has two branches past a long's digits, kept apart so neither drifts into the other:
 *
 * - **[exactOrTooLarge]**, where `BigDecimal` reads the text: its exact value, cut toward zero, so
 *   `'-0.99999999999999999999'` is 0 and `'9007199254740993.5'` 9007199254740993, where a double is a whole number off.
 *   Past a long's ends, by a fraction too, it fails the statement ([TooLarge]): `'9223372036854775807.0'` is the long's
 *   greatest, and `'9223372036854775807.5'` fails. A whole number in a long's range, `Long.parseLong`'s, is read here
 *   too, alike.
 * - **[doubleFallback]**, where `BigDecimal` reads no number, its scale (the places of the fraction less the exponent)
 *   past an `Int`'s range (`'1e999999999999'`): Java's `(long) Double.parseDouble(text)`, which fails nothing, the long's
 *   ends past them, 0 below 1.
 *
 * Java 21's `BigDecimal`, Neo4j's, tests the scale alone, not the exponent: `'1e2147483648'`, scale -2^31, is read, and
 * fails as past a long; Java 17's failed an exponent past an `Int`'s too.
 *
 * It works on the digits, the point moved by the exponent, so `'1e400'` or a text of 10,000 digits makes no number of
 * that size: only a whole part of 19 digits, a long's, is compared with the long's ends. The texts it reads are those
 * SQLite's compiled SQL matches as a whole number or a decimal (`SqliteCypherCompiler.WHOLE_TEXT`, `DECIMAL_TEXT`); any
 * other is none. The spec's queries.yaml ("toInteger() of a decimal text, as Neo4j reads it") pins what each gives,
 * measured on Neo4j; the SQLite host function `drivine_to_integer` gives this.
 */
@DrivineInternalApi
object TextInteger {

    /** Neo4j's failure of a text past a long's range: `integer, <text>, is too large`, the text as trimmed. */
    class TooLarge(val text: String) : RuntimeException("integer, $text, is too large")

    /** [text] as Neo4j's `toInteger()` reads a decimal, or null where it is no decimal; throws [TooLarge] past a long. */
    fun of(text: String): Long? {
        val trimmed = text.trim { it in ASCII_SPACES }
        val match = DECIMAL.matchEntire(trimmed) ?: return null
        val (sign, whole, fraction, exponentText) = match.destructured
        val exponent = if (exponentText.isEmpty()) 0L else exponent(exponentText) ?: return doubleFallback(trimmed)
        // The places of the fraction, less the exponent: BigDecimal's scale, which it holds in an Int.
        val scale = fraction.length.toLong() - exponent
        if (scale !in Int.MIN_VALUE..Int.MAX_VALUE) return doubleFallback(trimmed)
        return exactOrTooLarge(trimmed, sign == "-", (whole + fraction).trimStart('0'), scale)
    }

    /**
     * A text `BigDecimal` reads no number in, its scale past an Int's range: Neo4j reads it as Java's
     * `(long) Double.parseDouble(text)` does, which fails nothing, the long's ends past them and 0 below 1. Never
     * [TooLarge]: `'1e999999999999'` is the long's greatest, where `'1e400'`, which `BigDecimal` reads, fails.
     */
    private fun doubleFallback(trimmed: String): Long = DoubleParse.parseOrNull(trimmed)!!.toLong()

    /**
     * `BigDecimal`'s exact value, [digits] (no 0 first) × 10^-[scale], cut toward zero: past a long's ends, by
     * any fraction, it fails the statement with the text, [trimmed].
     */
    private fun exactOrTooLarge(trimmed: String, negative: Boolean, digits: String, scale: Long): Long {
        // The whole part is all but the last [scale] digits, or the digits and -[scale] zeros.
        val wholeLength = digits.length - scale
        if (digits.isEmpty() || wholeLength <= 0) return 0
        if (wholeLength > LONG_DIGITS) throw TooLarge(trimmed)
        val whole = if (scale <= 0) digits + "0".repeat(-scale.toInt()) else digits.substring(0, wholeLength.toInt())
        val cut = scale > 0 && digits.substring(wholeLength.toInt()).any { it != '0' }
        if (whole.length == LONG_DIGITS) {
            // At the long's end, by its digits: one past it, or a fraction past it, fails.
            val order = whole.compareTo(if (negative) LONG_MIN_DIGITS else LONG_MAX_DIGITS)
            if (order > 0 || order == 0 && cut) throw TooLarge(trimmed)
            if (order == 0 && negative) return Long.MIN_VALUE
        }
        val value = whole.toLong()
        return if (negative) -value else value
    }

    /**
     * The exponent's digits, signed, or null where they are too many for a long, and so for a scale in an Int's range.
     * BigDecimal holds the scale in an Int, not the exponent: `'1e2147483648'`, scale -2^31, is read, and is past a long.
     */
    private fun exponent(text: String): Long? {
        val negative = text.startsWith('-')
        val digits = text.trimStart('+', '-').trimStart('0')
        if (digits.length > 18) return null
        return (digits.ifEmpty { "0" }).toLong().let { if (negative) -it else it }
    }

    /** ASCII's spaces, which the compiled SQL's patterns allow around a decimal: tab to CR and the space. */
    private val ASCII_SPACES = charArrayOf('\t', '\n', '\u000B', '\u000C', '\r', ' ')

    /** A decimal, as `BigDecimal` reads one: a sign, digits with a point among or around them, and an exponent. */
    private val DECIMAL = Regex("([+-]?)(?=\\.?[0-9])([0-9]*)(?:\\.([0-9]*))?(?:[eE]([+-]?[0-9]+))?")

    private const val LONG_DIGITS = 19

    private const val LONG_MAX_DIGITS = "9223372036854775807"

    private const val LONG_MIN_DIGITS = "9223372036854775808"
}
