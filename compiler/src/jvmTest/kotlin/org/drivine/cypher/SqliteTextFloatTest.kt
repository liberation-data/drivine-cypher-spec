package org.drivine.cypher

import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import java.util.regex.Pattern
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * On SQLite, `toFloat()` of a text reads it as Neo4j does or gives null (drivine4j#693): `CAST` skips ASCII's spaces alone,
 * and read a text with a Unicode space before its number as 0.0. Each pattern names its spaces, as `\s` is each host's
 * `REGEXP`'s: drivine4j's matches Unicode's spaces with it. A text that is no plain decimal or Java's name of NaN or an
 * infinity is read by the host's `drivine_to_float` (drivine4j#696), and so is a decimal of more than 17 digits (#635).
 * What each spelling gives on SQLite is the spec's.
 */
class SqliteTextFloatTest {

    private fun sql(cypher: String, parameters: Map<String, Any?> = emptyMap()) = SqliteCypherCompiler("g").compile(cypher, parameters).sql

    /** The patterns the statement's text is matched with, in turn. */
    private fun patterns(sql: String) = Regex("""REGEXP '([^']*+(?:''[^']*+)*+)'""").findAll(sql).map { it.groupValues[1].replace("''", "'") }.toList()

    /** Which of [patterns] [text] matches first, as drivine4j's `REGEXP` reads them, with Unicode's classes, and as plain Java does. */
    private fun first(patterns: List<String>, text: String): Int {
        val unicode = patterns.indexOfFirst { Pattern.compile(it, Pattern.UNICODE_CHARACTER_CLASS).matcher(text).find() }
        val plain = patterns.indexOfFirst { Pattern.compile(it).matcher(text).find() }
        assertEquals(unicode, plain, "each host's REGEXP reads ${text.codes()} alike")
        return unicode
    }

    private fun String.codes() = map { "U+%04X".format(it.code) }.toString()

    @Test
    fun `a decimal is read by CAST only with ASCII's spaces around it`() {
        val sql = sql("MATCH (n:A) RETURN toFloat(n.s)")
        val patterns = patterns(sql)
        // A decimal, one of more than 17 digits, which is the host's (#635), and Java's three names: any other text is the
        // host's to read (drivine4j#696).
        assertEquals(5, patterns.size, sql)
        for (decimal in listOf("1.5", " 1.5 ", "\t1.5\n", "\u000B1.5\u000C", "\r3\r", "5.", "+.5", "-.5e1", "1e400", "9223372036854775808")) {
            assertEquals(0, first(patterns, decimal), decimal.codes())
        }
        assertTrue(sql.contains("WHEN 'text' THEN CASE WHEN ((n1.props -> '\$.\"s\"') ->> '\$') REGEXP '^[\\t\\n\\x0B\\f\\r ]*[+-]?"), sql)
    }

    @Test
    fun `a decimal of more than 17 digits is the host's to read, as CAST may round it to the double beside Java's`() {
        val sql = sql("MATCH (n:A) RETURN toFloat(n.s)")
        val (decimal, long) = patterns(sql).take(2).map { Pattern.compile(it) }
        fun long(text: String) = decimal.matcher(text).find() && long.matcher(text).find()
        for (text in listOf("1.00000000000000011102230246251565404236316680908203126", " -123456789012345678 ", "\t.123456789012345678e5",
            "12345678901234567.8", "0.00000000000000000001", "+1.00000000000000000\n", "1234567890123456789012.5e-3 ")) assertTrue(long(text), text.codes())
        for (text in listOf("1.5", "12345678901234567", "1234567890123456.7", " -.12345678901234567e-300 ", "1.e400", "12345678901234567.")) {
            assertTrue(decimal.matcher(text).find() && !long(text), text.codes())
        }
        // Only a text of 18 characters or more, which may hold 18 digits, is matched against it: a short decimal costs one REGEXP.
        assertTrue(sql.contains("AND (length(((n1.props -> '\$.\"s\"') ->> '\$')) < 18 OR NOT ((n1.props -> '\$.\"s\"') ->> '\$') REGEXP '^[\\t\\n\\x0B\\f\\r ]*[+-]?\\.?([0-9]\\.?){18}[0-9]*\\.?[0-9]*([eE][+-]?[0-9]+)?[\\t\\n\\x0B\\f\\r ]*\\z') THEN json_quote(CAST(trim("), sql)
    }

    @Test
    fun `a name is NaN or an infinity with what Java trims around it, and no Unicode space`() {
        val patterns = patterns(sql("MATCH (n:A) RETURN toFloat(n.s)"))
        assertEquals(2, first(patterns, " NaN "))
        assertEquals(2, first(patterns, "\u0001-NaN\u001F"))
        assertEquals(3, first(patterns, "\tInfinity\n"))
        assertEquals(4, first(patterns, "\u001C-Infinity\u000E"))
        for (none in listOf("\u00A0NaN", "\u3000Infinity", "NaN\u00A0", "\u3000-Infinity", "nan", "inf", "- Infinity")) assertEquals(-1, first(patterns, none), none.codes())
    }

    @Test
    fun `any other text is read by the host's drivine_to_float, as Neo4j reads it`() {
        val sql = sql("MATCH (n:A) RETURN toFloat(n.s)")
        val patterns = patterns(sql)
        for (other in listOf("\u00A01.5", "1.5\u00A0", "\u00A01e400", "\u00A0-0", "\u00A01_000", "0x10", "1d", "0x1p3", "- 1.5", "1+1", "\u00A0NaN")) {
            assertEquals(-1, first(patterns, other), other.codes())
        }
        assertTrue(sql.contains("ELSE json(drivine_to_float(((n1.props -> '\$.\"s\"') ->> '\$'))) END END"), sql)
    }

    @Test
    fun `toInteger reads a number Cypher writes alike, a whole number as itself and a float cut`() {
        val sql = sql("MATCH (n:A) RETURN toInteger(n.s)")
        val patterns = patterns(sql)
        assertEquals(3, patterns.size, sql)
        assertEquals(2, first(patterns, " 1.5"))
        assertEquals(-1, first(patterns, " +1.5"))
        val t = "((n1.props -> '\$.\"s\"') ->> '\$')"
        assertTrue(sql.contains("THEN json_quote(CASE WHEN $t GLOB '*[.eE]*' THEN CAST(CAST(ltrim($t, char(9, "), sql)
        assertTrue(sql.contains(" AS REAL) AS INTEGER) ELSE CAST(ltrim($t, char(9, "), sql)
    }

    @Test
    fun `a line break that ends a text is no space where a pattern takes none, as each host reads the text's end`() {
        // Java's `$`, and Python's as drivine-python writes it, matches before a line break that ends the text, and
        // JavaScript's does not: each pattern ends at `\z`, the text's end, as `=~`'s does.
        val float = patterns(sql("MATCH (n:A) RETURN toFloat(n.s)"))
        for (none in listOf("5.\u0085", "+1.5 ", "NaN ", "Infinity\u0085", "-Infinity ")) {
            assertEquals(-1, first(float, none), none.codes())
        }
        val integer = patterns(sql("MATCH (n:A) RETURN toInteger(n.s)"))
        for (none in listOf("+5 ", "5.\u0085", "+1.5 ")) assertEquals(-1, first(integer, none), none.codes())
        assertEquals(2, first(integer, "5 "))
        assertTrue((float + integer).all { it.endsWith("\\z") }, (float + integer).toString())
    }

    @Test
    fun `toInteger reads a whole number with ASCII's spaces around it as itself`() {
        val sql = sql("MATCH (n:A) RETURN toInteger(n.s)")
        val integer = patterns(sql)
        for (whole in listOf("9007199254740993", " 9007199254740993\n", "\t-5\r", "\u000B+5\u000C")) assertEquals(0, first(integer, whole), whole.codes())
        assertTrue(sql.contains("THEN json_quote(CAST(((n1.props -> '\$.\"s\"') ->> '\$') AS INTEGER))"), sql)
    }

    @Test
    fun `a name is NaN or an infinity with U+0000 around it, as Java trims it`() {
        val patterns = patterns(sql("MATCH (n:A) RETURN toFloat(n.s)"))
        assertEquals(2, first(patterns, "\u0000NaN"))
        assertEquals(3, first(patterns, "Infinity\u0000"))
        assertEquals(4, first(patterns, "\u0000-Infinity\u0000"))
    }

    @Test
    fun `a statement given no NaN or infinity names none`() {
        val patterns = patterns(sql("RETURN toFloat(\$s)", mapOf("s" to "1.5")))
        assertEquals(2, patterns.size)
        assertEquals(-1, first(patterns, "\u00A01.5"))
    }

    @Test
    fun `toFloat of toFloat compiles to a statement that grows with each, not exponentially`() {
        fun nested(times: Int) = "MATCH (n:A) RETURN " + "toFloat(".repeat(times) + "n.s" + ")".repeat(times)
        val (two, four) = listOf(2, 4).map { sql(nested(it)).length }
        assertTrue(four < 3 * two, "$two, then $four characters")
    }
}
