package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Postgres keys a group, a `DISTINCT` and a `count(DISTINCT …)` whose key may be a number, or a list or a map that holds one,
 * by its exact value, as Neo4j's `=` compares it (drivine-cypher-spec#683): its rows grouped first by the key's `jsonb` text,
 * which no two values Cypher finds unequal share, then those groups by their values, each aggregate worked out again over its
 * group's parts. Not where the statement knows the key's kind, nor where a value may be NaN, which is equal to nothing.
 */
class TextGroupedFirstTest {

    private val postgres = PostgresCypherCompiler("g")

    /** Whether [sql] groups its rows first by a key's text: a `GROUP BY` or a `SELECT DISTINCT` of it. */
    private fun textGrouped(sql: String) = Regex("""(GROUP BY|SELECT DISTINCT) CAST\(NULLIF\(CAST\(""").containsMatchIn(sql)

    private fun compiled(cypher: String, parameters: Map<String, Any?> = emptyMap()) = postgres.compile(cypher, parameters).sql

    @Test
    fun `a key that may be a number, a list or a map is grouped by its text first, under each aggregate`() {
        listOf(
            "MATCH (a:A) WITH a.n AS k, count(*) AS c RETURN k, c",
            "MATCH (a:A) WITH a.n AS k, count(a.w) AS c, sum(a.w) AS s RETURN k, c, s",
            "MATCH (a:A) WITH a.n AS k, min(a.w) AS mn, max(a.w) AS mx RETURN k, mn, mx",
            "MATCH (a:A) WITH a.n AS k, avg(a.w) AS v RETURN k, v",
            "MATCH (a:A) WITH a.n AS k, collect(a.w) AS ws RETURN k, size(ws)",
            "MATCH (a:A) WITH a.l AS k, count(*) AS c RETURN c",
            "MATCH (a:A) WITH {a: a.n} AS k, count(*) AS c RETURN c",
            "MATCH (a:A) WITH a.g AS k, count(DISTINCT a.n) AS c RETURN k, c",
            "MATCH (a:A) RETURN count(DISTINCT a.n)",
            "MATCH (a:A) RETURN count(DISTINCT a.l)",
            "MATCH (a:A) RETURN DISTINCT a.n",
            "MATCH (a:A) WITH DISTINCT a.l AS l RETURN count(*)",
            "MATCH (a:A) RETURN a.n AS k, count(*) AS c ORDER BY a.n + count(*)",
            // An order term's aggregate that no item is, worked out over each group's parts too.
            "MATCH (a:A) RETURN a.n AS k, count(*) AS c ORDER BY sum(a.w) DESC",
            "MATCH (a:A) RETURN DISTINCT a.n AS k ORDER BY count(*)",
            // An order its aggregates don't see.
            "MATCH (a:A) WITH a ORDER BY a.w WITH a.n AS k, count(*) AS c, sum(a.w) AS s RETURN k, c, s",
        ).forEach { cypher -> assertTrue(textGrouped(compiled(cypher)), "$cypher\n${compiled(cypher)}") }
        // A key held first, a parameter's, read by its column in an order term that names it too ([heldFirst]).
        val held = compiled("MATCH (a:A) RETURN a.n + \$p AS k, count(*) AS c ORDER BY a.n + \$p + count(*)", mapOf("p" to 1))
        assertTrue(textGrouped(held), held)
    }

    @Test
    fun `a key whose kind the statement knows is grouped as before, at one level`() {
        listOf(
            "MATCH (a:A) WITH toString(a.n) AS k, count(*) AS c RETURN k, c",
            "MATCH (a:A) WITH a.n > 1 AS k, count(*) AS c RETURN k, c",
            "MATCH (a:A) WITH id(a) AS k, count(*) AS c RETURN k, c",
            "UNWIND [1, 2, 1] AS x WITH x, count(*) AS c RETURN x, c",
            "MATCH (a:A) RETURN count(DISTINCT toString(a.n))",
            "MATCH (a:A) RETURN DISTINCT toString(a.n)",
        ).forEach { cypher -> assertFalse(textGrouped(compiled(cypher)), "$cypher\n${compiled(cypher)}") }
    }

    @Test
    fun `a value that may be NaN, a DISTINCT whose order is seen and a collect of nodes or in an order are keyed as each row comes`() {
        val nan = mapOf("l" to listOf(Double.NaN, 1.0))
        // By its text two NaNs were one; NaN is equal to nothing.
        assertFalse(textGrouped(compiled("UNWIND \$l AS x RETURN count(DISTINCT x)", nan)))
        assertFalse(textGrouped(compiled("UNWIND \$l AS x WITH x, count(*) AS c RETURN c", nan)))
        // Each row kept where the first of its kind came, its order seen by the LIMIT.
        assertFalse(textGrouped(compiled("MATCH (a:A) WITH a ORDER BY a.w WITH DISTINCT a.n AS n LIMIT 2 RETURN n")))
        // A list of nodes is read otherwise than a JSON value its groups' parts could be joined from.
        assertFalse(textGrouped(compiled("MATCH (a:A) WITH a.n AS k, collect(a) AS c RETURN k, size(c)")))
        // A collect of rows that come in an order: each group's list keeps it, the lists joined in no order would not.
        assertFalse(textGrouped(compiled("MATCH (a:A) WITH a ORDER BY a.w WITH a.n AS k, collect(a.w) AS ws RETURN k, ws")))
        assertFalse(textGrouped(compiled("MATCH (a:A) WITH a ORDER BY a.w RETURN a.n AS k, collect(a.w) AS ws")))
        // An aggregate of an aggregate's group, a DISTINCT one but count's, is worked out over each row's exact key.
        assertFalse(textGrouped(compiled("MATCH (a:A) WITH a.n AS k, collect(DISTINCT a.w) AS ws, sum(DISTINCT a.w) AS s RETURN k, ws, s")))
        // An aggregate of an aggregate has no parts to join.
        assertFalse(textGrouped(compiled("MATCH (a:A) RETURN a.n AS k, sum(count(*)) AS c")))
        // So is one whose order term holds such an aggregate.
        assertFalse(textGrouped(compiled("MATCH (a:A) RETURN a.n AS k, count(*) AS c ORDER BY sum(DISTINCT a.w)")))
    }

    @Test
    fun `only Postgres groups by the text first`() {
        val cypher = "MATCH (a:A) WITH a.n AS k, count(*) AS c RETURN k, c"
        assertFalse(textGrouped(OracleCypherCompiler("g").compile(cypher).sql))
        assertFalse(textGrouped(SqliteCypherCompiler("g").compile(cypher).sql))
    }
}
