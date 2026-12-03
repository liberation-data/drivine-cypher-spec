package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.sql.TemporalArithmeticFunction
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Postgres, a `+` or `-` of temporal values is the store's function's call, `g_temporal_arith`, where its kinds are known
 * too: inline, the planner costs that SQL high enough to compile it with JIT, which took minutes and gigabytes over a thousand
 * rows (drivine-cypher-spec#448). A value that calls it is worked out once for each row: bound however short it is, and kept
 * apart where an aggregate, a sort or a `WHERE` reads it, which copied it into each place it read the value and called the
 * function about seven times a row (#511). A `WITH` whose value nothing after it reads so is not kept apart, so a condition
 * on another of its values is still met first and a `LIMIT` still works the value out only for the rows it keeps. So is
 * `duration.between`, `inMonths`, `inDays` and `inSeconds`, which the function works out too.
 */
class PostgresStoredArithmeticTest {
    private val postgres = PostgresCypherCompiler("g")
    private fun sql(cypher: String) = postgres.compile(cypher).sql
    private fun calls(sql: String) = Regex("g_temporal_arith\\(").findAll(sql).count()
    private val keptApart = "kept OFFSET 0"

    @Test
    fun `temporal values added or taken away are the store's function's call, once`() {
        listOf(
            "MATCH (n:T) RETURN n.born + duration('P1DT2H')",
            "MATCH (n:T) RETURN n.born - duration('P1M')",
            "MATCH (n:T) RETURN n.d + duration('PT1H')",
            "MATCH (n:T) RETURN duration('PT1H') + n.born",
            "MATCH (n:T) RETURN date(n.s) + duration('P1D')",
            "MATCH (n:T) RETURN n.born + n.d",
            "RETURN date('2024-01-31') + duration('P1M')",
            "MATCH (n:T) RETURN duration.between(n.born, n.other)",
            "MATCH (n:T) RETURN duration.between(date(n.s), localdatetime('2025-01-01T00:00'))",
            "MATCH (n:T) RETURN duration.inMonths(n.born, n.other), 1",
            "MATCH (n:T) RETURN duration.inDays(n.born, date('2025-01-01'))",
            "MATCH (n:T) RETURN duration.inSeconds(n.born, n.other)",
        ).forEach { cypher -> assertEquals(1, calls(sql(cypher)), cypher) }
    }

    @Test
    fun `the store's function's own bodies are the inline SQL, and call no function`() {
        val function = TemporalArithmeticFunction.postgres("g")
        assertEquals(0, calls(function.substringAfter(" AS ")))
        assertTrue("make_interval" in function)
        listOf("between", "months", "days", "seconds").forEach { assertTrue("IF cy_op = ''$it'' THEN" in function, it) }
    }

    @Test
    fun `an aggregate, a sort or a WHERE that reads a value of the call reads it kept apart`() {
        listOf(
            "MATCH (n:T) RETURN toString(min(n.born + n.d))",
            "MATCH (n:T) RETURN toString(min(n.born + duration('P1DT2H')))",
            "MATCH (n:T) WITH n.born + duration('P1DT2H') AS x RETURN toString(min(x)) + ' ' + toString(max(x))",
            "MATCH (n:T) WITH n.born + n.d AS x RETURN size(collect(x))",
            "MATCH (n:T) WITH n.born + n.d AS x RETURN toString(x) ORDER BY x LIMIT 1",
            "MATCH (n:T) WITH n, n.born + n.d AS x RETURN n.k, toString(x) ORDER BY x DESC LIMIT 3",
            "MATCH (n:T) RETURN toString(n.born + n.d) AS s ORDER BY s LIMIT 3",
            "MATCH (n:T) WITH n.born + n.d AS x WHERE x > localdatetime('2024-03-12') RETURN count(*)",
            "MATCH (n:T) RETURN toString(min(duration.between(n.born, n.other)))",
            "MATCH (n:T) RETURN max(duration.inSeconds(n.born, n.other).seconds)",
            "MATCH (n:T) WITH duration.between(n.born, n.other) AS b RETURN toString(b) ORDER BY b LIMIT 1",
        ).forEach { cypher ->
            val sql = sql(cypher)
            assertEquals(1, calls(sql), cypher)
            assertTrue(keptApart in sql, cypher)
        }
    }

    @Test
    fun `a WITH whose value is read only after a condition or a LIMIT on another, or beside a condition on another, is not kept apart`() {
        listOf(
            "MATCH (n:T) WITH n, n.born + n.d AS x WHERE n.k = 5 RETURN toString(x)",
            "MATCH (n:T) WITH n, n.born + n.d AS x ORDER BY n.k LIMIT 3 RETURN toString(x)",
            "MATCH (n:T) WITH n, n.born + n.d AS x RETURN toString(x) ORDER BY n.k LIMIT 3",
            "MATCH (n:T) RETURN toString(n.born + duration('P1D')) ORDER BY n.k LIMIT 3",
            "MATCH (n:T) WITH n, n.born + n.d AS x WHERE x > localdatetime('2024-03-12') AND n.k = 5 RETURN toString(x)",
        ).forEach { cypher ->
            val sql = sql(cypher)
            assertEquals(1, calls(sql), cypher)
            assertFalse(keptApart in sql, cypher)
        }
    }

    @Test
    fun `reads, aggregates and sorts of no temporal arithmetic compile as they did`() {
        listOf(
            "MATCH (n:T) RETURN n",
            "MATCH (n:T) RETURN min(n.born), max(n.born)",
            "MATCH (n:T) RETURN n.born ORDER BY n.born",
            "MATCH (n:T)-[r]->(m) WITH n, count(r) AS c, sum(m.x) AS s, avg(m.y) AS a RETURN n.k, c, s, a ORDER BY c DESC LIMIT 20",
            "MATCH (n:T) RETURN n.born.year, n.d.days, date(n.born) < date('2025-01-01')",
        ).forEach { cypher ->
            val sql = sql(cypher)
            assertEquals(0, calls(sql), cypher)
            assertFalse(keptApart in sql, cypher)
        }
    }

    @Test
    fun `a write that moves a temporal value calls the store's function`() {
        val sql = sql("MATCH (n:T) SET n.later = n.born + duration('P1D')")
        assertTrue(sql.startsWith("CREATE OR REPLACE FUNCTION pg_temp.drivine_cypher_"))
        assertEquals(1, calls(sql))
    }

    @Test
    fun `Oracle and SQLite work temporal arithmetic out as they did, kept apart nowhere`() {
        val cypher = "MATCH (n:T) WITH n.born + duration('P1DT2H') AS x RETURN min(x)"
        listOf(OracleCypherCompiler("g").compile(cypher).sql, SqliteCypherCompiler("g").compile(cypher).sql).forEach { sql ->
            assertFalse(keptApart in sql)
            assertTrue("make_interval" !in sql)
        }
        assertFalse("drivine_temporal_arithmetic(" in SqliteCypherCompiler("g").compile("RETURN date('2024-01-31') + duration('P1M')").sql)
    }
}
