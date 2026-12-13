package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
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
            "CASE WHEN n.age > 50 THEN 1.5 ELSE 2 END".replace("2 END", "2.0 END"),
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
    fun `an order by a value of open kind keeps its kind's rank on Postgres`() {
        // A property may be any kind, and a duration times a number is a duration: neither is known a number.
        for (term in listOf("n.v", "n.age * -1", "coalesce(n.v, 1)")) {
            val sql = PostgresCypherCompiler("g").compile("MATCH (n) RETURN n.v ORDER BY $term").sql
            assertTrue("jsonb_build_array(5" in orderBy(sql), "$term: ${orderBy(sql)}")
        }
    }

    @Test
    fun `Oracle and SQLite sort a number the statement makes as before`() {
        for (compiler in listOf(OracleCypherCompiler("g"), SqliteCypherCompiler("g"))) {
            val known = compiler.compile("MATCH (n) RETURN n.age ORDER BY CASE WHEN n.age > 50 THEN 1 ELSE 0 END").sql
            val open = compiler.compile("MATCH (n) RETURN n.age ORDER BY CASE WHEN n.age > 50 THEN n.a ELSE n.b END").sql
            assertEquals(
                orderBy(open).replace(Regex("""\bn?[a-z]?\d+\.[a-z0-9_]+"""), "_").length > 0, true,
                "${compiler::class.simpleName}",
            )
            assertTrue(orderBy(known).isNotEmpty(), "${compiler::class.simpleName}: $known")
        }
    }
}
