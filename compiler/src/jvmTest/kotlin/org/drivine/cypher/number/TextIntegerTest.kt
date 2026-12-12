package org.drivine.cypher.number

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * [TextInteger] beside what Neo4j does with a decimal text, in Java (liberation-data/drivine-cypher-spec#668): `Long.parseLong`,
 * else `new BigDecimal(text)`, failing past a long's ends and cut toward zero within them, else, where BigDecimal reads no
 * number for its scale past an Int's range, `(long) Double.parseDouble(text)`.
 */
class TextIntegerTest {

    /** What Neo4j gives: the long, or `fails: <message>`. */
    private fun neo4j(text: String): String {
        val trimmed = text.trim()
        runCatching { return java.lang.Long.parseLong(trimmed).toString() }
        val decimal = try {
            BigDecimal(trimmed)
        } catch (e: NumberFormatException) {
            return trimmed.toDouble().toLong().toString()
        }
        if (decimal > BigDecimal.valueOf(Long.MAX_VALUE) || decimal < BigDecimal.valueOf(Long.MIN_VALUE)) return "fails: integer, $trimmed, is too large"
        // Below 1 it is 0, which toBigInteger would work out by 10 to the scale's power, a billion digits.
        if (decimal.precision() - decimal.scale() <= 0) return "0"
        return decimal.toBigInteger().toLong().toString()
    }

    private fun ours(text: String): String = try {
        TextInteger.of(text).toString()
    } catch (e: TextInteger.TooLarge) {
        "fails: ${e.message}"
    }

    private fun check(text: String) = assertEquals(neo4j(text), ours(text), "toInteger('$text')")

    @Test
    fun `the texts measured on Neo4j give what it gave`() {
        val measured = mapOf(
            "1e3" to 1000L, "1.5e3" to 1500L, "12345e-2" to 123L, "-1.9" to -1L, "-0.99999999999999999999" to 0L,
            "9007199254740993.5" to 9007199254740993L, "1e-400" to 0L, "123456789012345678901234567890e-20" to 1234567890L, ".5e1" to 5L,
            "5." to 5L, "00000000000000000000000000012.7" to 12L, " 7.9 " to 7L, "+.5" to 0L, "-0.5" to 0L,
            "00000000000000000000000000000000000001" to 1L, "1E2" to 100L, "9223372036854775807.0" to Long.MAX_VALUE,
            "-9223372036854775808.0" to Long.MIN_VALUE, "9223372036854775807e0" to Long.MAX_VALUE, "92233720368547758070e-1" to Long.MAX_VALUE,
            "0.0e400" to 0L,
        )
        for ((text, value) in measured) {
            assertEquals(value, TextInteger.of(text), text)
            check(text)
        }
    }

    @Test
    fun `an exact value past a long's ends fails, with the text trimmed`() {
        for (text in listOf(
            "9223372036854775807.9", "9223372036854775807.00000000000000000001", "9223372036854775808", "-9223372036854775808.9",
            "-9223372036854775808.5", "-9223372036854775809", "1e19", "1e400", "-1e400", "4611686018427387905.5e1",
        )) {
            assertEquals("integer, $text, is too large", assertFailsWith<TextInteger.TooLarge> { TextInteger.of(text) }.message)
            check(text)
        }
        assertEquals("integer, 9223372036854775808, is too large", assertFailsWith<TextInteger.TooLarge> { TextInteger.of("  9223372036854775808\t") }.message)
    }

    @Test
    fun `at the exact branch's boundary, the long's ends hold and one past them fails`() {
        assertEquals(Long.MAX_VALUE, TextInteger.of("9223372036854775807.000"))
        assertEquals(Long.MIN_VALUE, TextInteger.of("-922337203685477580.8e1"))
        assertFailsWith<TextInteger.TooLarge> { TextInteger.of("9223372036854775807.0000000000000000000000000000000000000001") }
        assertFailsWith<TextInteger.TooLarge> { TextInteger.of("922337203685477580.8e1") }
        assertFailsWith<TextInteger.TooLarge> { TextInteger.of("-9223372036854775808.0000000000000000000000000000000000000001") }
        // At an Int's exponent and scale the exact branch is taken still, and fails past a long; past them, the double's.
        assertFailsWith<TextInteger.TooLarge> { TextInteger.of("1e2147483647") }
        assertFailsWith<TextInteger.TooLarge> { TextInteger.of("1.5e2147483647") }
        // BigDecimal holds the scale in an Int, not the exponent: an exponent of 2^31, scale -2^31, is read, and fails.
        assertFailsWith<TextInteger.TooLarge> { TextInteger.of("1e2147483648") }
        assertFailsWith<TextInteger.TooLarge> { TextInteger.of("1.5e2147483649") }
        assertEquals(0L, TextInteger.of("1e-2147483647"))
    }

    @Test
    fun `past an Int's scale, the double's branch saturates and fails nothing`() {
        assertEquals(Long.MAX_VALUE, TextInteger.of("1e999999999999"))
        assertEquals(0L, TextInteger.of("1e-999999999999"))
        assertEquals(0L, TextInteger.of("0e999999999999"))
        assertEquals(Long.MAX_VALUE, TextInteger.of("1e2147483649"))
        assertEquals(Long.MIN_VALUE, TextInteger.of("-1e2147483649"))
        assertEquals(0L, TextInteger.of("1e-2147483649"))
        // A scale past an Int's, from places of the fraction less an exponent within one.
        assertEquals(0L, TextInteger.of("1e-2147483648"))
        assertEquals(0L, TextInteger.of("1.5e-2147483647"))
        // Zeros before an exponent's digits count for nothing.
        assertEquals(1000L, TextInteger.of("1e00000000000000000003"))
        // An exponent of more than 18 digits, past a long's, is the double's: BigDecimal reads none past 10.
        assertEquals(Long.MAX_VALUE, TextInteger.of("1e123456789012345678901234567890"))
        assertEquals(Long.MIN_VALUE, TextInteger.of("-1.5e+1234567890123456789"))
        assertEquals(0L, TextInteger.of("1e-1234567890123456789"))
        assertEquals(0L, TextInteger.of("0e1234567890123456789"))
        for (text in listOf("1e123456789012345678901234567890", "-1.5e+1234567890123456789", "1e-1234567890123456789", "0e1234567890123456789")) check(text)
        for (text in listOf("1e999999999999", "1e-999999999999", "0e999999999999", "1e2147483648", "1e2147483649", "-1e2147483649", "1.5e2147483649", "1e-2147483649",
            "1.5e-2147483647", "1.5e2147483647", "1e2147483647", "1e-2147483648", "1e-2147483647", "1e00000000000000000003", "123e-2147483647")) check(text)
    }

    @Test
    fun `a text that is no decimal is none`() {
        for (text in listOf("", " ", ".", "e1", "1e", "+", "1_000", "0x10", " 1", "1.2.3", "NaN", "Infinity")) assertNull(TextInteger.of(text), text)
    }

    @Test
    fun `it reads as Java does, on thousands of decimals`() {
        val random = Random(668)
        fun digits(n: Int) = (1..n).map { '0' + random.nextInt(10) }.joinToString("")
        repeat(50_000) {
            val sign = listOf("", "-", "+").random(random)
            val text = when (random.nextInt(5)) {
                // Near a long's ends, with a fraction or without.
                0 -> {
                    val end = if (random.nextBoolean()) "922337203685477580" else "92233720368547758"
                    sign + end + digits(random.nextInt(0, 3)) + (if (random.nextBoolean()) "." + digits(random.nextInt(0, 25)) else "")
                }
                // Long fractions.
                1 -> sign + digits(random.nextInt(0, 22)) + "." + digits(random.nextInt(1, 60))
                // Exponents, small and large.
                2 -> sign + digits(random.nextInt(1, 25)) + (if (random.nextBoolean()) "." + digits(random.nextInt(0, 10)) else "") +
                    listOf("e", "E").random(random) + listOf("", "+", "-").random(random) + random.nextInt(0, 45)
                // 0s first, and spaces around.
                3 -> " ".repeat(random.nextInt(3)) + sign + "0".repeat(random.nextInt(40)) + digits(random.nextInt(1, 21)) +
                    (if (random.nextBoolean()) "." + digits(random.nextInt(0, 5)) else "") + "\t".repeat(random.nextInt(2))
                // Exponents about an Int's ends.
                else -> sign + digits(random.nextInt(1, 4)) + (if (random.nextBoolean()) "." + digits(random.nextInt(0, 4)) else "") + "e" +
                    listOf("", "-").random(random) + (2147483640L + random.nextInt(0, 16))
            }
            check(text)
        }
        // A text of thousands of digits makes no number of that size, and fails, or cuts to its whole part.
        check("1" + "0".repeat(10_000))
        check("0." + "9".repeat(10_000))
        check("9" + "0".repeat(10_000) + "e-10000")
    }
}
