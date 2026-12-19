package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A chain of `WITH`s, each reading the two before it, compiles to a query each store works out in time linear in its length
 * (drivine-cypher-spec#854): merged into the query that reads it, a step's values were written out again at each read, and the
 * plan doubled at each step. A step whose value is read more than once is kept apart; an ordinary `WITH` is not.
 */
class ChainFenceTest {

    private fun chain(n: Int) = buildString {
        append("WITH rand() > 2 AS x, 0 AS a0, 1 AS a1")
        for (i in 2..n) append(" WITH x, ${(0 until i).joinToString(", ") { "a$it" }}, CASE WHEN x THEN a${i - 1} ELSE a${i - 2} END + $i AS a$i")
        append(" RETURN a$n AS v")
    }

    private fun lists(n: Int) = buildString {
        append("WITH rand() AS r, [1] AS a0, [2] AS a1")
        for (i in 2..n) append(" WITH r, ${(0 until i).joinToString(", ") { "a$it" }}, CASE WHEN r > 2 THEN a${i - 1} + a${i - 2} ELSE [$i] END AS a$i")
        append(" RETURN size(a$n) = 1 AS ok")
    }

    @Test
    fun `a chain of twelve WITHs each reading the two before it runs on SQLite in well under a second`() {
        val compiler = SqliteCypherCompiler("g")
        SqliteHost.connection().use { c ->
            for ((cypher, expected) in listOf(chain(12) to "42", lists(12) to "true")) {
                val sql = compiler.compile(cypher).sql
                val started = System.nanoTime()
                val value = c.createStatement().use { s -> s.executeQuery(sql).use { r -> r.next(); r.getString(1) } }
                val ms = (System.nanoTime() - started) / 1_000_000
                assertEquals(expected, value)
                assertTrue(ms < 1_000, "$ms ms")
            }
        }
    }

    @Test
    fun `each store keeps the chain's steps apart, and its SQL grows with the chain, not exponentially`() {
        listOf(PostgresCypherCompiler("g", null, listTextStored = true), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            val (eight, twelve) = listOf(8, 12).map { compiler.compile(chain(it)).sql }
            assertTrue(twelve.length < 2 * eight.length, "${compiler::class.simpleName}: ${eight.length}, then ${twelve.length}")
            assertFalse("/*chain" in twelve, twelve)
        }
    }

    @Test
    fun `an ordinary WITH, and a WITH that groups, are kept apart by none of it`() {
        val ordinary = listOf(
            "MATCH (n:P) WITH n, n.v + 1 AS y WHERE y > 500 RETURN y, y + 1",
            "MATCH (n:P) WITH n.v AS v WITH v, v + 1 AS w RETURN w, w * 2",
            "UNWIND [1, 2, 3] AS i WITH i % 2 AS k, sum(i) AS s WITH k, s * 2 AS t RETURN t, t + k",
        )
        val sqlite = SqliteCypherCompiler("g")
        ordinary.forEach { cypher -> assertFalse("once AS MATERIALIZED" in sqlite.compile(cypher).sql, cypher) }
    }
}
