package org.drivine.cypher

import org.drivine.cypher.sql.PostgresCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#379: on Postgres, an order by a value the statement makes a number, or null, sorts by the
 * number as `jsonb` orders numbers, with no rank of its kind before it (#371's `jsonb_build_array(rank, value)`), which cost such
 * an order a fifth as long again. A value whose kind the statement leaves open, a property's or arithmetic with one, keeps the rank.
 */
class NumberSortKeyTest {

    private fun orderBy(sql: String) = sql.substringAfterLast("ORDER BY ")

    @Test
    fun `an order by a number the statement makes takes no rank of its kind on Postgres`() {
        for (term in listOf(
            "CASE WHEN n.age > 50 THEN 1 ELSE 0 END",
            "CASE WHEN n.age > 50 THEN 1.5 ELSE 2.0 END",
            "-1",
            "toFloat(n.age)",
            "sqrt(4) * 2",
        )) {
            val sql = PostgresCypherCompiler("g").compile("MATCH (n) RETURN n.age ORDER BY $term, n.id").sql
            val first = orderBy(sql).substringBefore(", ")
            assertFalse("jsonb_build_array(5" in first, "$term: ${orderBy(sql)}")
            assertFalse("jsonb_typeof" in first, "$term: ${orderBy(sql)}")
        }
    }

    @Test
    fun `a number a WITH, a DISTINCT or an aggregation carries, or a statement given NaN, sorts by itself on Postgres`() {
        for (statement in listOf(
            "UNWIND [1, 2] AS x WITH x * 2 AS y RETURN y ORDER BY y",
            "UNWIND [1, 2] AS x RETURN DISTINCT x * 2 AS y ORDER BY y",
            "MATCH (n) RETURN DISTINCT toFloat(n.v) AS y ORDER BY y DESC",
            "MATCH (n) WITH toFloat(n.v) AS y RETURN count(*) AS c, y ORDER BY y",
            "MATCH (n) RETURN n.v ORDER BY CASE WHEN n.v > 1.5 THEN 0.0 / 0.0 ELSE toFloat(n.v) END",
        )) {
            val sql = PostgresCypherCompiler("g").compile(statement).sql
            assertTrue(orderBy(sql).startsWith("NULLIF("), "$statement: ${orderBy(sql)}")
        }
    }

    @Test
    fun `an order by a value of open kind keeps its kind's rank on Postgres`() {
        // A property may be any kind, and a duration times a number is a duration: neither is known a number. Nor is an item of a
        // list of several kinds, times a number, a reduce()'s accumulator, a CASE of an integer and a float, or a negated property.
        for (term in listOf(
            "n.v", "n.age * -1", "coalesce(n.v, 1)", "-n.v", "2 * n.v", "n.v / 2", "[1, 'a'][n.i] * 1",
            "reduce(s = 0, x IN n.l | s + x)", "CASE n.v WHEN 1 THEN 1 ELSE 2.0 END",
        )) {
            val sql = PostgresCypherCompiler("g").compile("MATCH (n) RETURN n.v ORDER BY $term").sql
            assertTrue("jsonb_build_array(5" in orderBy(sql), "$term: ${orderBy(sql)}")
        }
    }
}
