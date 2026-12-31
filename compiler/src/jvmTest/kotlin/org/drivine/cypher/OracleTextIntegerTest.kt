package org.drivine.cypher

import org.drivine.cypher.number.TextInteger
import org.drivine.cypher.sql.OracleCypherCompiler
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * On Oracle, `toInteger()` of a decimal text is worked out on its digits, as Neo4j reads it ([TextInteger]), never by
 * `TO_NUMBER` of the text, which keeps 38 digits and rounds a longer one (liberation-data/drivine-cypher-spec#668). The
 * module runs no Oracle, so [oracle] works the compiled SQL's steps out in Kotlin, each as its SQL function does, an empty
 * text null as Oracle's is, and is checked against [TextInteger] on a sweep; the compiled SQL is pinned to hold those steps.
 * What each spelling gives on the store is the spec's queries.yaml, "toInteger() of a decimal text, as Neo4j reads it".
 */
class OracleTextIntegerTest {

    private fun sql(cypher: String, parameters: Map<String, Any?> = emptyMap()) = OracleCypherCompiler("g").compile(cypher, parameters).sql

    /**
     * What the compiled SQL gives for [text]: the long, `fails: <message>`, or null. Each step is the SQL's: the text with
     * ASCII's spaces taken off (`LTRIM`/`RTRIM`), matched as a decimal (`REGEXP_LIKE`), its digits, 0s first left off, its
     * whole part's count of digits `k` with the exponent's 20 digits at most (`REGEXP_REPLACE`), and the number of 21 digits
     * at most that stands for it, range-checked and cut (`TO_NUMBER`, `TRUNC`).
     */
    private fun oracle(text: String): String? {
        val s = text.trim { it in ASCII_SPACES }.ifEmpty { return null }
        if (!Regex(PLAIN_DECIMAL).containsMatchIn(s)) return null
        val mantissa = Regex("[0-9.]+").find(s)!!.value
        val digits = mantissa.replace(".", "")
        val d = digits.trimStart('0').ifEmpty { null } ?: return "0"
        val exponent = BigDecimal(Regex(EXPONENT).replace(s) { it.groupValues[2] + "0" + it.groupValues[3] })
        val k = BigDecimal(d.length - digits.length + ("$mantissa.".indexOf('.') + 1) - 1) + exponent
        if (k < BigDecimal.ONE) return "0"
        val places = k.min(BigDecimal(20)).toInt()
        val cut = BigDecimal((if (s[0] == '-') "-" else "") + d.take(places).padEnd(places, '0') + (if (d.drop(places).any { it in '1'..'9' }) ".5" else ""))
        if (cut < BigDecimal(Long.MIN_VALUE) || cut > BigDecimal(Long.MAX_VALUE)) return "fails: integer, $s, is too large"
        return cut.setScale(0, RoundingMode.DOWN).toPlainString()
    }

    /**
     * What Oracle is to give for [text]: [TextInteger]'s, but where Java's `BigDecimal` reads no number, its exponent too
     * great, and Neo4j reads its double as a long's end, a failure, by design (queries.yaml pins it).
     */
    private fun expected(text: String): String? {
        val trimmed = text.trim { it in ASCII_SPACES }
        val value = try {
            TextInteger.of(text) ?: return null
        } catch (e: TextInteger.TooLarge) {
            return "fails: ${e.message}"
        }
        val read = runCatching { BigDecimal(trimmed) }.isSuccess
        return if (!read && (value == Long.MAX_VALUE || value == Long.MIN_VALUE)) "fails: integer, $trimmed, is too large" else value.toString()
    }

    private fun check(text: String) = assertEquals(expected(text), oracle(text), "toInteger('$text')")

    @Test
    fun `the compiled SQL reads a text by its digits, with the steps the check works out`() {
        for (read in listOf(sql("RETURN toInteger(\$s)", mapOf("s" to "1.5")), sql("MATCH (n:A) RETURN toInteger(n.s)"))) {
            // The text, trimmed, is bound once, and read by name.
            assertEquals(1, Regex("""LTRIM\(RTRIM\(""").findAll(read).count(), read)
            assertContains(read, "REGEXP_LIKE(sh1.v1, '$PLAIN_DECIMAL', 'c')")
            assertContains(read, "REGEXP_SUBSTR(sh1.v1, '[0-9.]+')")
            assertContains(read, "TO_NUMBER(REGEXP_REPLACE(sh1.v1, '$EXPONENT', '\\20\\3'))")
            assertContains(read, "RPAD(SUBSTR(sh2.v1, 1, LEAST(sh2.v2, 20)), LEAST(sh2.v2, 20), '0') || CASE WHEN REGEXP_LIKE(SUBSTR(sh2.v1, LEAST(sh2.v2, 20) + 1), '[1-9]') THEN '.5' END)")
            assertContains(read, "NOT BETWEEN ${Long.MIN_VALUE} AND ${Long.MAX_VALUE} THEN TO_NUMBER('22003>22N03;Neo.ClientError.Statement.TypeError|integer, ' || sh1.v1 || ', is too large')")
            // No TO_NUMBER of the text itself, which rounds past 38 digits: of a number's JSON alone, past the text's arm.
            val textArm = read.substringAfter("= 'string' THEN ").substringBefore("<> 'double' THEN")
            assertFalse("TO_NUMBER(JSON_VALUE" in textArm, read)
        }
        // Of a value the statement knows is a number, nothing of a text is written.
        assertFalse("REGEXP_LIKE" in sql("RETURN toInteger(\$n)", mapOf("n" to 1.5)))
    }

    @Test
    fun `past 38 digits, a text is read as Neo4j reads it, where TO_NUMBER rounded it`() {
        assertEquals("fails: integer, 9223372036854775807.00000000000000000001, is too large", oracle("9223372036854775807.00000000000000000001"))
        assertEquals("0", oracle("0." + "9".repeat(40)))
        assertEquals("0", oracle("-0." + "9".repeat(40)))
        assertEquals("fails: integer, ${"9".repeat(40)}, is too large", oracle("9".repeat(40)))
        assertEquals("fails: integer, 1e400, is too large", oracle("1e400"))
        assertEquals("fails: integer, -1e400, is too large", oracle("-1e400"))
        assertEquals("0", oracle("0.0e400"))
        assertEquals("0", oracle("1e-400"))
        assertEquals("1234567890", oracle("123456789012345678901234567890e-20"))
        assertEquals("9007199254740993", oracle("  9007199254740993.5\t"))
        assertEquals("-9007199254740993", oracle("\u000B-9007199254740993\r"))
        for (text in listOf("9223372036854775807.00000000000000000001", "0." + "9".repeat(40), "-0." + "9".repeat(40), "9".repeat(40), "1e400", "-1e400", "0.0e400")) check(text)
    }

    @Test
    fun `an exponent past what BigDecimal reads fails, where Neo4j saturates, and below 1 is 0 as on Neo4j`() {
        assertEquals("fails: integer, 1e999999999999, is too large", oracle("1e999999999999"))
        assertEquals(Long.MAX_VALUE, TextInteger.of("1e999999999999"))
        assertEquals("fails: integer, -1e2147483649, is too large", oracle("-1e2147483649"))
        assertEquals("0", oracle("1e-999999999999"))
        assertEquals("0", oracle("0e999999999999"))
        // An exponent of more than 20 digits is read by its first 20, past any text's whole part either way.
        assertEquals("fails: integer, 1e123456789012345678901234567890, is too large", oracle("1e123456789012345678901234567890"))
        assertEquals("0", oracle("1e-123456789012345678901234567890"))
        assertEquals("1000", oracle("1e" + "0".repeat(100) + "3"))
    }

    @Test
    fun `a text that is no decimal is null`() {
        for (text in listOf("", " ", ".", "e1", "1e", "+", "1_000", "0x10", "1.2.3", "NaN", "Infinity", " 1.5", "5 ", "1 2")) {
            assertEquals(null, oracle(text), text)
            check(text)
        }
    }

    @Test
    fun `it reads as Neo4j does, on thousands of decimals`() {
        val random = Random(6680)
        fun digits(n: Int) = (1..n).map { '0' + random.nextInt(10) }.joinToString("")
        repeat(50_000) {
            val sign = listOf("", "-", "+").random(random)
            val text = when (random.nextInt(7)) {
                // Near a long's ends, with a fraction or without, and past 38 digits.
                0 -> {
                    val end = if (random.nextBoolean()) "922337203685477580" else "92233720368547758"
                    sign + end + digits(random.nextInt(0, 3)) + (if (random.nextBoolean()) "." + digits(random.nextInt(0, 45)) else "")
                }
                // Long fractions, and nines.
                1 -> sign + digits(random.nextInt(0, 22)) + "." + digits(random.nextInt(1, 60))
                2 -> sign + "0".repeat(random.nextInt(3)) + "." + "9".repeat(random.nextInt(1, 50)) + (if (random.nextBoolean()) "e" + random.nextInt(-3, 25) else "")
                // Exponents, small and large, on long mantissas too.
                3 -> sign + digits(random.nextInt(1, 50)) + (if (random.nextBoolean()) "." + digits(random.nextInt(0, 45)) else "") +
                    listOf("e", "E").random(random) + listOf("", "+", "-").random(random) + "0".repeat(random.nextInt(3)) + random.nextInt(0, 450)
                // 0s first, and spaces around.
                4 -> " ".repeat(random.nextInt(3)) + sign + "0".repeat(random.nextInt(40)) + digits(random.nextInt(1, 21)) +
                    (if (random.nextBoolean()) "." + digits(random.nextInt(0, 5)) else "") + "\t".repeat(random.nextInt(2))
                // Exponents about an Int's ends, and of 18 to 25 digits.
                5 -> sign + digits(random.nextInt(1, 4)) + (if (random.nextBoolean()) "." + digits(random.nextInt(0, 4)) else "") + "e" +
                    listOf("", "-").random(random) + (2147483640L + random.nextInt(0, 16))
                else -> sign + digits(random.nextInt(1, 4)) + "e" + listOf("", "-", "+").random(random) + digits(random.nextInt(18, 26))
            }
            check(text)
        }
        check("1" + "0".repeat(3_000))
        check("0." + "9".repeat(3_000))
        check("9" + "0".repeat(3_000) + "e-3000")
    }

    private companion object {
        /** OracleCypherCompiler's: a decimal, as Java's `BigDecimal` and the compiled SQL read one. */
        const val PLAIN_DECIMAL = "^[+-]?([0-9]+\\.?[0-9]*|\\.[0-9]+)([eE][+-]?[0-9]+)?\\z"

        /** The compiled SQL's reading of an exponent: its sign and 20 digits at most, 0s first left off. */
        const val EXPONENT = "^[^eE]*([eE]([+-]?)0*([0-9]{1,20})[0-9]*)?$"

        val ASCII_SPACES = charArrayOf('\t', '\n', '\u000B', '\u000C', '\r', ' ')
    }
}
