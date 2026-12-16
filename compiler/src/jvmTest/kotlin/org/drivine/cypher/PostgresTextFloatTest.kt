package org.drivine.cypher

import org.drivine.cypher.sql.PostgresCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Postgres, `toFloat()` of a text reads it as Neo4j does or gives null, and fails on none (drivine4j#692, drivine4j#696): a
 * plain decimal and Java's names by patterns, and any other text by the store's function, `_to_float`. `CAST` skips
 * ASCII's spaces alone, and Postgres's `\s` takes Unicode's, so each pattern names its spaces; and `numeric` overflows past
 * an exponent near 131072, so a larger one is held to 10000. The patterns are matched here as Java reads them, which reads
 * these as Postgres's ARE does: classes written out with `\xNN` and `\uNNNN` escapes, and `$`, which is the text's end where
 * the match is not newline-sensitive. What each spelling gives on Postgres is the spec's.
 */
class PostgresTextFloatTest {

    private fun sql(cypher: String, parameters: Map<String, Any?> = emptyMap()) = PostgresCypherCompiler("g").compile(cypher, parameters).sql

    /** The patterns the statement's text is matched with by `~`, in turn. */
    private fun patterns(sql: String) = Regex("""~ '([^']*+(?:''[^']*+)*+)'""").findAll(sql).map { it.groupValues[1].replace("''", "'") }.toList()

    /** Which of [patterns] [text] matches first. */
    private fun first(patterns: List<String>, text: String) = patterns.indexOfFirst { Regex(it).containsMatchIn(text) }

    private fun String.codes() = map { "U+%04X".format(it.code) }.toString()

    private val stored = "MATCH (n:A) RETURN toFloat(n.s)"

    @Test
    fun `each pattern names its spaces, and no escape runs into a digit after it`() {
        val patterns = patterns(sql(stored))
        // Java's three names, then a decimal, then a decimal again where the value is no text: any other text is the store
        // function's to read (drivine4j#696).
        assertEquals(5, patterns.size, patterns.toString())
        for (pattern in patterns) {
            assertFalse("\\s" in pattern, pattern)
            // ARE reads `\x` with every hex digit after it: an escape followed by one would name another character.
            assertFalse(Regex("""\\x[0-9a-fA-F]{3}""").containsMatchIn(pattern), pattern)
            assertTrue(pattern.startsWith("^") && pattern.endsWith("$"), pattern)
        }
    }

    @Test
    fun `a decimal is read by CAST only with ASCII's spaces around it, and any other text by the store's function`() {
        val patterns = patterns(sql(stored))
        for (decimal in listOf("1.5", " 1.5 ", "\t1.5\n", "\u000B1.5\u000C", "\r3\r", "5.", "+.5", "-.5e1", "1e400", "1e5000000000")) {
            assertEquals(3, first(patterns, decimal), decimal.codes())
        }
        // Any other text is read by the store's function, which reads it as Neo4j does (drivine4j#696).
        for (other in listOf("\u00A01.5", "1.5\u00A0", "\u20031.5", "\u00A01e400", "\u00A01_000", "0x10", "1.5F", "0x1p3", "\u00A0+1.5", "1.5\n\n1")) {
            assertEquals(-1, first(patterns, other), other.codes())
        }
        assertTrue(sql(stored).contains("WHEN jsonb_typeof((n1.props -> 's')) = 'string' THEN "), sql(stored))
        assertTrue(sql(stored).contains("g_to_float((n1.props -> 's') #>> '{}')"), sql(stored))
    }

    @Test
    fun `toFloat of a value the statement knows is no text names no store function, as a store not yet ensured lacks it`() {
        // Postgres finds a function a statement names as it plans it: named, a store made before drivine:18 fails the
        // statement whatever the row holds (drivine4j#696).
        for ((cypher, parameters) in listOf(
            "RETURN toFloat(1)" to emptyMap(), "RETURN toFloat(1.5)" to emptyMap(), "RETURN toFloat(\$i)" to mapOf("i" to 3L),
            "RETURN toFloat(\$x)" to mapOf("x" to 2.5), "WITH 2 AS i RETURN toFloat(i)" to emptyMap(),
            "UNWIND [1, 2] AS i RETURN toFloat(i)" to emptyMap(), "RETURN toFloat(null)" to emptyMap(),
        )) assertFalse("g_to_float" in sql(cypher, parameters), cypher)
        // A text, given or written, or a value of open kind, may need it.
        for ((cypher, parameters) in listOf(
            stored to emptyMap(), "RETURN toFloat('0x10')" to emptyMap(), "RETURN toFloat(\$s)" to mapOf("s" to "1_000"),
            "WITH \$v AS v RETURN toFloat(v)" to mapOf("v" to null), "UNWIND ['1', 2] AS v RETURN toFloat(v)" to emptyMap(),
            "RETURN toFloat(CASE WHEN \$b THEN 1 ELSE '2' END)" to mapOf("b" to true), "RETURN toFloat(coalesce(\$n, 1))" to mapOf("n" to null),
            "RETURN toFloat([1, '2'][1])" to emptyMap(), "RETURN toFloat({a: '2'}.a)" to emptyMap(),
            "RETURN reduce(s = 0.0, v IN ['1', 2] | s + toFloat(v))" to emptyMap(), "CREATE (n:A {f: toFloat(\$s)})" to mapOf("s" to "1_000"),
        )) assertTrue("g_to_float" in sql(cypher, parameters), cypher)
        // Where the statement may work out NaN or an infinity, the same: a number given or written names none, a text does.
        val nan = mapOf("d" to Double.NaN)
        assertFalse("g_to_float" in sql("RETURN toFloat(1), \$d", nan), sql("RETURN toFloat(1), \$d", nan))
        assertTrue("g_to_float" in sql("MATCH (n:A) RETURN toFloat(n.s), \$d", nan), sql("MATCH (n:A) RETURN toFloat(n.s), \$d", nan))
        // So does a conversion in a statement that writes, which tests the value's kind as well.
        assertFalse("g_to_float" in sql("CREATE (n:A {f: toFloat(\$i)})", mapOf("i" to 3L)))
        // A value given, carried by a WITH, is of the kind it was given.
        assertFalse("g_to_float" in sql("WITH \$i AS i RETURN toFloat(i)", mapOf("i" to 3L)))
        assertFalse("g_to_float" in sql("WITH \$i AS v CALL { WITH v RETURN toFloat(v) AS f } RETURN f", mapOf("i" to 3L)))
        // Not where the value is another, taken from one given, rebound, or of a union of kinds: each may be a text.
        for ((cypher, parameters) in listOf(
            "WITH \$l AS l RETURN toFloat(l[0])" to mapOf("l" to listOf("1_000")), "WITH \$m AS m RETURN toFloat(m.a)" to mapOf("m" to mapOf("a" to "1_000")),
            "WITH \$i AS v WITH \$s AS v RETURN toFloat(v)" to mapOf("i" to 3L, "s" to "1_000"),
            "CALL { RETURN \$i AS v UNION RETURN \$s AS v } RETURN toFloat(v)" to mapOf("i" to 3L, "s" to "1_000"),
            "WITH \$i AS s RETURN reduce(s = '1_000', v IN [1] | s + toString(toFloat(s)))" to mapOf("i" to 3L),
            "WITH \$i AS v FOREACH (v IN ['1_000'] | CREATE (:A {f: toFloat(v)}))" to mapOf("i" to 3L),
        )) assertTrue("g_to_float" in sql(cypher, parameters), cypher)
    }

    @Test
    fun `a name is NaN or an infinity with what Java trims around it, and no Unicode space`() {
        val patterns = patterns(sql(stored))
        assertEquals(0, first(patterns, " NaN "))
        assertEquals(0, first(patterns, "\u0001-NaN\u001F"))
        assertEquals(1, first(patterns, "\tInfinity\n"))
        assertEquals(2, first(patterns, "\u001C-Infinity\u000E"))
        for (none in listOf("\u00A0NaN", "\u3000Infinity", "NaN\u00A0", "\u3000-Infinity", "nan", "- Infinity")) assertEquals(-1, first(patterns, none), none.codes())
    }

    @Test
    fun `toFloat holds an exponent of 10000 or more to 10000, as group 1 and then the bound, and toInteger holds none`() {
        val sql = sql(stored)
        val bound = Regex("""#>> '\{}'\)?, '([^']*)', '\\1([0-9]+)'\)""").find(sql)
        assertTrue(bound != null, sql)
        // Postgres's replacement reads `\1` as group 1, a single digit, and the 0s after it as text: Java's `$1` reads alike here.
        fun held(text: String) = Regex(bound.groupValues[1]).replaceFirst(text, "\$1${bound.groupValues[2]}")
        assertEquals("1e10000", held("1e5000000000"))
        assertEquals(" 1E-10000 ", held(" 1E-0012345 "))
        assertEquals("1.5e+10000", held("1.5e+10000"))
        assertEquals(2, Regex("""regexp_replace\(""").findAll(sql).count(), sql)
        // Nearer 0 than half the least double, 0; else rounded to the places a double has, in few enough digits to read.
        assertEquals(2, Regex("""WHEN abs\([^']*?\) <= 2.4703282292062327209e-324 THEN 0 ELSE round\(.*?, 400\) END""").findAll(sql).count(), sql)
        // From where Java rounds to an infinity, 1.7976931348623159e308 among them, the infinity: numeric's where the statement
        // may work one out, as this one may, so it is written as the number that stands for it and is equal to one given;
        // else 1e309, not written in 10,001 digits.
        val overflow = "1.79769313486231580794e308"
        assertEquals(2, Regex(""" >= $overflow THEN 'Infinity'::numeric WHEN [^']*? <= -$overflow THEN '-Infinity'::numeric WHEN abs\(""").findAll(sql).count(), sql)
        val given = sql("RETURN toFloat(\$s)", mapOf("s" to "1.5"))
        assertEquals(2, Regex(""" >= $overflow THEN 1e309 WHEN [^']*? <= -$overflow THEN -1e309 WHEN abs\(""").findAll(given).count(), given)
        for (kept in listOf("1e9999", "1e09999", "1e400", "-1.5e-400", "10000")) assertEquals(kept, held(kept))
        assertFalse(sql("MATCH (n:A) RETURN toInteger(n.s)").contains("regexp_replace"))
    }

    @Test
    fun `toFloat of a text the statement names no NaN in reads any but a decimal by the store's function too`() {
        val given = sql("RETURN toFloat(\$s)", mapOf("s" to "\u00A01.5"))
        val patterns = patterns(given)
        assertEquals(1, patterns.size, patterns.toString())
        assertEquals(-1, first(patterns, "\u00A01.5"))
        assertTrue(given.contains("g_to_float("), given)
    }
}
