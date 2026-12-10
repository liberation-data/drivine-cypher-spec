package org.drivine.cypher.number

import com.ionspin.kotlin.bignum.integer.BigInteger

/**
 * A text read as Neo4j's `toFloat()` reads it (drivine4j#696), in two stages:
 *
 * 1. **As Java's `Double.parseDouble`** ([DoubleParse]), on the text with the characters up to U+0020 taken off its ends:
 *    NaN and the infinities by Java's names alone, a decimal that may end in `f`, `F`, `d` or `D`, and a hexadecimal float
 *    with its power of 2 (`0x1p3`).
 * 2. **Else as a number Cypher writes**, with Cypher's spaces ([SPACES]) and comments (`//…` to a line's end, `/*…*/`)
 *    around it, and between a `-` and the number:
 *    - a decimal, whole or with a point or an exponent, with one `_` before any digit but its first, but not after a `0`
 *      that is a whole number's first digit (`1_000`, `1_0e1_0`, `.5_0`): its double, an infinity or 0.0 past a double's
 *      range, rounded as Java rounds it;
 *    - a whole number in hexadecimal (`0x10`, `0x_1_0`) or octal (`0o17`), lower case, with one `_` before any digit;
 *    - a whole number of any of those forms up to a long's ends: past them, it is none.
 *
 * Anything else is no number, and null: `'+'`, `'1+1'`, `'0X10'`, `'0b1'`, an unclosed comment, and digits of other scripts.
 * The spec's queries.yaml ("toFloat() of a text, as Neo4j reads it") pins what each spelling gives, measured on Neo4j; the
 * SQLite host function `drivine_to_float` gives this, and the functions Postgres and Oracle keep are tested against it.
 */
object TextFloat {

    /**
     * Cypher's spaces, as Neo4j's lexer reads them: tab to CR, U+001C–U+001F, the space, U+0085, U+00A0, U+1680,
     * U+2000–U+200A, U+2028, U+2029, U+202F, U+205F and U+3000.
     */
    fun space(c: Char): Boolean = c in '\t'..'\r' || c in '\u001C'..'\u001F' || c == ' ' || c == '\u0085' || c == ' ' ||
        c == ' ' || c in ' '..' ' || c == ' ' || c == ' ' || c == ' ' || c == ' ' || c == '　'

    /** [text] as Neo4j's `toFloat()` reads it, or null where it reads no number. */
    fun of(text: String): Double? = DoubleParse.parseOrNull(text) ?: cypher(text)

    /** [text] as a number Cypher writes, with Cypher's spaces and comments around it: stage 2 of [of]. */
    fun cypher(text: String): Double? {
        val reader = Reader(text)
        reader.skip()
        val negative = reader.at('-')
        if (negative) {
            reader.i++
            reader.skip()
        }
        val start = reader.i
        while (reader.i < text.length && !space(text[reader.i]) && !text.startsWith("//", reader.i) && !text.startsWith("/*", reader.i)) reader.i++
        val number = text.substring(start, reader.i)
        reader.skip()
        if (reader.failed || reader.i != text.length || number.isEmpty()) return null
        val value = unsigned(number, negative) ?: return null
        return if (negative) -value else value
    }

    /** The unsigned number [number] Cypher writes, as a double; a whole number past a long's range, [negative] or not, is none. */
    private fun unsigned(number: String, negative: Boolean): Double? {
        val bound = if (negative) LONG_MIN_MAGNITUDE else LONG_MAX
        if (number.startsWith("0x")) return whole(number.substring(2), 16, bound)
        if (number.startsWith("0o")) return whole(number.substring(2), 8, bound)
        val match = DECIMAL.matchEntire(number) ?: return null
        val (whole, fraction, exponent) = match.destructured
        if (fraction.isEmpty() && exponent.isEmpty()) {
            // A whole number's first digit 0 is the whole number: 0_1 is none.
            if (whole.length > 1 && whole[0] == '0') return null
            return whole(whole, 10, bound)
        }
        return DoubleParse.parseOrNull(number.replace("_", ""))
    }

    /** The digits [digits] of base [base], one `_` before any of them, as a double where they write at most [bound]. */
    private fun whole(digits: String, base: Int, bound: BigInteger): Double? {
        if (digits.isEmpty() || digits.endsWith("_") || "__" in digits) return null
        var value = BigInteger.ZERO
        for (c in digits) {
            if (c == '_') continue
            val d = c.digitToIntOrNull(base)?.takeIf { c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' } ?: return null
            value = value * base + d
        }
        if (value > bound) return null
        // Read as Java reads its decimal digits, the nearest double: Kotlin/Wasm's own toDouble is an ulp off for some.
        return DoubleParse.parseOrNull(value.toString())
    }

    /** A position in a text, past Cypher's spaces and comments; [failed] where a comment is left open. */
    private class Reader(private val text: String) {
        var i = 0
        var failed = false

        fun at(c: Char) = i < text.length && text[i] == c

        fun skip() {
            while (i < text.length) {
                when {
                    space(text[i]) -> i++
                    text.startsWith("//", i) -> {
                        i += 2
                        while (i < text.length && text[i] != '\n' && text[i] != '\r') i++
                    }
                    text.startsWith("/*", i) -> {
                        val close = text.indexOf("*/", i + 2)
                        if (close < 0) {
                            failed = true
                            i = text.length
                            return
                        }
                        i = close + 2
                    }
                    else -> return
                }
            }
        }
    }

    /**
     * A decimal Cypher writes, unsigned: its whole digits, its point and fraction, and its exponent, each digit but a
     * part's first with one `_` before it at most. A part's first digit has none: `_1`, `1_e5` and `1._5` are none.
     */
    private val DECIMAL = Regex("([0-9](?:_?[0-9])*)?(\\.[0-9](?:_?[0-9])*)?([eE][+-]?[0-9](?:_?[0-9])*)?")
        .let { Regex("(?=[0-9.])(?!\\.(?:[eE]|$))" + it.pattern) }

    private val LONG_MAX = BigInteger.fromLong(Long.MAX_VALUE)

    private val LONG_MIN_MAGNITUDE = LONG_MAX + BigInteger.ONE
}
