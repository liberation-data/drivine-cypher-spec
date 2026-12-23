package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#824: on Oracle, NaN worked out of finite numbers in `BINARY_DOUBLE`, `(-2.0) ^ 0.5` and
 * `x * 10 - x * 10` of 1e308, is kept apart by `DISTINCT` and by grouping, as Neo4j keeps each NaN apart, being equal to
 * nothing. Oracle finds a `BINARY_DOUBLE` NaN equal to itself, and kept them once: the statement wasn't compiled as one that
 * may work NaN out ([OracleCypherCompiler.bareNaN]). What each store gives is the spec's (queries.yaml, "NaN worked out of
 * finite numbers"): this pins the form Oracle compiles each to.
 */
class OracleFiniteNaNApartTest {

    private fun sql(cypher: String, parameters: Map<String, Any?> = emptyMap()) = OracleCypherCompiler("g").compile(cypher, parameters).sql

    /** `count(DISTINCT …)` counts each NaN apart, as one more for each. */
    private val countedApart = "IS NAN THEN 1 END"

    /** `collect(DISTINCT …)`, and grouping, partition each NaN by its own row. */
    private val partitionedApart = Regex("""PARTITION BY [^\n]*?, CASE WHEN \([^\n]*? IS NAN\) THEN [a-z0-9_]+\.item_no END""")

    @Test
    fun `count and collect DISTINCT of a power of a base that may be negative keep each NaN apart`() {
        val sql = sql("UNWIND [-2.0, -3.0, 4.0] AS x RETURN [count(DISTINCT x ^ 0.5), size(collect(DISTINCT x ^ 0.5))]")
        assertTrue(countedApart in sql, sql)
        assertTrue(partitionedApart.containsMatchIn(sql), sql)
    }

    @Test
    fun `count DISTINCT of a power bound by WITH keeps each NaN apart`() {
        val sql = sql("UNWIND [-2.0, -3.0] AS x WITH x ^ 0.5 AS n RETURN count(DISTINCT n)")
        assertTrue(countedApart in sql, sql)
    }

    @Test
    fun `a power grouped by keeps each NaN a group of its own`() {
        val sql = sql("UNWIND [-2.0, -3.0] AS x RETURN x ^ 0.5 AS n, count(*) AS c")
        assertTrue(Regex("""GROUP BY [^\n]*IS NAN\)\) THEN """).containsMatchIn(sql), sql)
    }

    @Test
    fun `DISTINCT rows, UNION, collect DISTINCT in a list comprehension and grouping in CALL keep each NaN of a power apart`() {
        val distinctRow = Regex("""IS NAN\)\) THEN ROWNUM END AS d1""")
        val grouped = Regex("""GROUP BY [^\n]*IS NAN\)\) THEN """)
        listOf(
            "UNWIND [-2.0, -3.0] AS x RETURN DISTINCT x ^ 0.5 AS n" to distinctRow,
            "UNWIND [-2.0, -3.0] AS x WITH DISTINCT x ^ 0.5 AS n RETURN n" to distinctRow,
            "UNWIND [1, 2] AS z CALL (z) { UNWIND [-2.0, -3.0] AS x RETURN DISTINCT x ^ 0.5 AS n } RETURN z, n" to distinctRow,
            "UNWIND [1, 2] AS z CALL (z) { UNWIND [-2.0, -3.0] AS x RETURN x ^ 0.5 AS n, count(*) AS c } RETURN z, n, c" to grouped,
            "UNWIND [-2.0, -3.0] AS x RETURN [y IN collect(DISTINCT x ^ 0.5) | y]" to partitionedApart,
            "UNWIND [-2.0, -3.0] AS x RETURN x ^ 0.5 AS k UNION RETURN (-2.0) ^ 0.5 AS k" to Regex("""THEN u\.part \* 1000000000\.0 \+ u\.n END"""),
        ).forEach { (cypher, apart) -> sql(cypher).let { assertTrue(apart.containsMatchIn(it), "$cypher: $it") } }
    }

    @Test
    fun `a statement that works NaN out of finite numbers divides by an integer zero written as before`() {
        // Where the statement may work NaN out, Oracle works a float written divided by an integer written out as a float, as Neo4j
        // plans it (foldsWrittenDivisor, drivine4j#686). Only a divisor zero gives another answer so, and a statement that
        // divides by a zero written was compiled so already (worksOutNonFinite): a float written by 0 is an infinity, a write
        // too, and pi() by 0, not folded, is tested as it runs for a float, which is an infinity so too (#899).
        val folded = Regex("""JSON_SCALAR\(TO_BINARY_DOUBLE\(CASE WHEN DECODE\(JSON_VALUE\(JSON\('0'\)""")
        listOf("UNWIND [-2.0] AS x RETURN [x ^ 0.5, 1.0 / 0]", "UNWIND [-2.0] AS x CREATE (w:W {a: 1.0 / 0, b: x ^ 0.5}) RETURN w.a").forEach { cypher ->
            sql(cypher).let { assertTrue(folded.containsMatchIn(it), "$cypher: $it") }
        }
        sql("UNWIND [-2.0] AS x RETURN [x ^ 0.5, pi() / 0]").let { assertTrue("THEN TRUNC(1 / " in it && !folded.containsMatchIn(it), it) }
    }

    @Test
    fun `count DISTINCT of an infinity a product past a double's range makes, taken from itself, keeps each NaN apart`() {
        listOf(
            "UNWIND [1e308, 1e308] AS x RETURN count(DISTINCT x * 10 - x * 10)" to emptyMap(),
            "UNWIND [1e308] AS x WITH x * 10 AS i RETURN count(DISTINCT i - i)" to emptyMap(),
            "UNWIND \$l AS x RETURN count(DISTINCT x * 2 - x * 2)" to mapOf("l" to listOf(1e308, 1e308)),
        ).forEach { (cypher, parameters) -> assertTrue(countedApart in sql(cypher, parameters), cypher) }
    }

    @Test
    fun `a statement that can't work NaN out of finite numbers counts as it did, with no NaN test`() {
        listOf(
            // A power of a base given as no negative number, or to a whole exponent.
            "UNWIND [2.0, 3.0] AS x RETURN count(DISTINCT 2.0 ^ x)", "UNWIND [-2.0, -3.0] AS x RETURN count(DISTINCT x ^ 2)",
            // Integers, which fail past a long's range rather than make an infinity, and floats given whose result is finite.
            "UNWIND [1, 2] AS x RETURN count(DISTINCT x * 2 - x * 3)", "RETURN count(DISTINCT 1e300 * 10 - 1e300 * 10)",
            "UNWIND [1.5, 2.5] AS x RETURN count(DISTINCT x + 1)",
        ).forEach { cypher ->
            val sql = sql(cypher)
            assertFalse("IS NAN" in sql, "$cypher: $sql")
        }
    }
}
