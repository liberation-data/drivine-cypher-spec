package org.drivine.cypher

import org.drivine.cypher.sql.PostgresCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Postgres a float is worked out in `float8`, as Neo4j works it out in doubles, and an integer exactly in `numeric` (#793).
 * The rows are queries.yaml's and writes.yaml's, run on each store by each library: this pins what each form compiles to.
 */
class PostgresFloatArithmeticTest {

    private fun sql(cypher: String, parameters: Map<String, Any?> = emptyMap()) = PostgresCypherCompiler("g").compile(cypher, parameters).sql

    @Test
    fun `integers the statement makes are worked out exactly, with no double`() {
        listOf(
            "RETURN 2 * 3", "RETURN 7 - 3", "RETURN 1 + 2", "RETURN 7 % 3", "MATCH (n) RETURN count(*) + 1", "MATCH (n) RETURN size(n.l) * 2",
            "RETURN \$a * \$b", "UNWIND [1] AS x RETURN -x", "MATCH (n) RETURN count(*) / 2", "MATCH (n) RETURN size(n.l) % \$b",
        ).forEach { cypher ->
            assertFalse("float8" in sql(cypher, mapOf("a" to 2L, "b" to 3L)), "$cypher:\n${sql(cypher, mapOf("a" to 2L, "b" to 3L))}")
        }
    }

    @Test
    fun `integers the statement makes are divided exactly where it is given NaN or an infinity too`() {
        // Given NaN, a quotient by a float zero is worked out as Java's: a quotient of integers is never a float's still.
        val sql = sql("MATCH (n) RETURN size(n.l) / size(n.m) AS q, \$n AS n", mapOf("n" to Double.NaN))
        assertFalse("float8" in sql, sql)
    }

    @Test
    fun `a float written is known as it is compiled, and a value read is told by its scale as the statement runs`() {
        val written = sql("RETURN 3 * 0.1")
        val scale = Regex("""\bscale\(""")
        assertTrue("float8" in written && !scale.containsMatchIn(written), written)
        val read = sql("MATCH (n) RETURN n.f * n.g")
        assertTrue("float8" in read && scale.containsMatchIn(read), read)
        // Of a float, ^ and % too, and a sum.
        listOf("RETURN 2.0 ^ 0.5", "RETURN 0.3 % 0.1", "UNWIND [0.1] AS x RETURN sum(x)").forEach { assertTrue("float8" in sql(it), it) }
    }

    @Test
    fun `each side float8 reads is null unless it is within a double's range, so Postgres works out none past it as it plans`() {
        // Postgres works a CASE's branches out as it plans, where their sides are constants: 1e308 * 10 in float8 fails
        // ("value out of range: overflow"), where the CASE would not take it.
        listOf("RETURN 1e308 * 10", "RETURN 1e-200 * 1e-200", "RETURN \$a * \$b", "RETURN 1e300 % 0.7").forEach { cypher ->
            val sql = sql(cypher, mapOf("a" to 1e308, "b" to 10.0))
            // Each side read as `float8` is a CASE that gives null unless the test holds: none is cast as it is, bound or written.
            assertTrue(Regex("""END AS float8\)""").findAll(sql).count() >= 2, "$cypher:\n$sql")
            assertFalse(Regex("""CAST\((sh[0-9]+\.v[0-9]+|CASE WHEN jsonb_typeof\([^()]*\) = 'number' THEN [^()]*\([^()]*\)[^()]* END) AS float8\)""").containsMatchIn(sql), "$cypher:\n$sql")
        }
    }

    @Test
    fun `an aggregate known an integer is so only in the term it stands in for, not in another term, nor in a variable so named`() {
        // The probe of `count(*) + 1` reads count(*) as `#over1`; a later item that names a variable `#over1` reads a float.
        val sql = sql("WITH 0.1 AS `#over1` RETURN count(*) + 1 AS a, `#over1` * 3 AS b")
        // Worked out in doubles, bound once ([inDoubles]), not as `numeric`'s product of the two.
        assertFalse(Regex("""to_jsonb\(\(CASE WHEN jsonb_typeof\(w[0-9]+\.c1\) = 'number'""").containsMatchIn(sql), sql)
    }

    @Test
    fun `toFloat of a number past 2^53 is the double nearest it, as an integer worked out with a float is`() {
        // 9007199254740993 * 1.0 is 9007199254740992.0 in doubles: toFloat(9007199254740993) kept the integer's digits.
        listOf("UNWIND [9007199254740993] AS x RETURN toFloat(x)", "UNWIND ['9007199254740993'] AS x RETURN toFloat(x)").forEach { cypher ->
            val sql = sql(cypher)
            assertTrue(Regex("""CASE WHEN abs\((\S+)\) BETWEEN 9007199254740992 AND 1e308 THEN CAST\(CAST\(CAST\(CASE WHEN abs\(\1\) BETWEEN 9007199254740992 AND 1e308 THEN \1 END AS float8\) AS text\) AS numeric\)""").containsMatchIn(sql), "$cypher:\n$sql")
        }
    }

    @Test
    fun `a sum's doubles are rounded to a double's least places, so a number float8 would read as no double is read as 0`() {
        // float8 fails a text that strtod rounds to 0 ("out of range"): 1e-326, the exact product of 1e-163 * 1e-163, under 330 places.
        val sql = sql("UNWIND [1e-163] AS x RETURN sum(x * x)")
        assertTrue(", 323) AS float8)" in sql && ", 330)" !in sql, sql)
    }
}
