package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.DrivineInternalApi
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#811: NaN worked out of finite numbers, `(-2.0) ^ 0.5` and an infinity past a double's
 * range taken from itself (`x * 10 - x * 10` of 1e308), is NaN, as Java's doubles and Neo4j give it, where SQLite gave null:
 * its `power` gives null for NaN, and its float math null for `∞ - ∞`, and the statement wasn't compiled as one that may work
 * NaN out. What each store gives is the spec's (queries.yaml, "NaN worked out of finite numbers"; writes.yaml, "NaN worked
 * out of finite numbers and stored"): this runs SQLite's steps, and checks what each store compiles.
 */
class FiniteNaNSqliteTest {

    private val nan = "'{\"\$numberDouble\":\"NaN\"}'"

    private fun sqlite(cypher: String, parameters: Map<String, Any?> = emptyMap()) = SqliteCypherCompiler("g").compile(cypher, parameters)

    /** [value], a spec row, as SQLite's rows give it: NaN as its tag, an infinity as a real past any double, which `power` writes `9.0e+999`. */
    private fun sqliteJson(value: Any?): String = when {
        value is Map<*, *> && value.keys == setOf("\$float") -> when (value["\$float"]) {
            "NaN" -> "{\"\$numberDouble\":\"NaN\"}"
            "Infinity" -> "9e999"
            else -> "-9e999"
        }
        value is List<*> -> value.joinToString(",", "[", "]") { sqliteJson(it) }
        else -> ObjectMapper().writeValueAsString(value)
    }

    @Test
    fun `the spec's steps give Neo4j's rows on SQLite, or fail where they fail`() {
        val queries = CypherSpec.load("queries.yaml").cases
        val cases = listOf(
            queries.single { it.name == "NaN worked out of finite numbers" }.steps,
            CypherSpec.load("writes.yaml").cases.single { it.name == "NaN worked out of finite numbers and stored" }.steps,
            // The power steps that name this issue, which SQLite was left out of before.
            queries.single { it.name == "Float arithmetic as the statement runs" }.steps.filter { "(#811)" in it.note.orEmpty() },
        )
        val checked = cases.sumOf { steps ->
            SqliteStore().use { store ->
                steps.filter { it.runsOn("sqlite") }.onEach { step ->
                    if (step.error != null) {
                        assertTrue(runCatching { store.rows(step.cypher, step.parameters) }.isFailure, step.cypher)
                    } else {
                        // A row of more than one column as the list of its values, as the spec writes it.
                        val rows = store.table(step.cypher, step.parameters)
                            .map { row -> (row.singleOrNull() ?: row.joinToString(",", "[", "]")).replace("9.0e+999", "9e999") }
                        if (step.rows != null) assertEquals(step.rows.map(::sqliteJson), rows, step.cypher)
                    }
                }.size
            }
        }
        assertEquals(18, checked)
    }

    @Test
    fun `SQLite gives NaN where its power of two numbers is null, and Postgres and Oracle compile nothing more`() {
        val cypher = "RETURN (-2.0) ^ 0.5"
        val compiled = sqlite(cypher)
        assertTrue(compiled.nonFinite)
        assertTrue("'null') IS NULL THEN $nan ELSE NULLIF(json_quote((power(" in compiled.sql, compiled.sql)
        assertEquals("[$nan]".replace("'", ""), SqliteStore().use { it.run(cypher) })
        // Null where an operand is null, as Neo4j gives it: only the power of two numbers is NaN.
        assertEquals("[${nan.replace("'", "")}, null]", SqliteStore().use { it.run("UNWIND [-2.0, null] AS x RETURN x ^ 0.5") })
        assertFalse(PostgresCypherCompiler("g").compile(cypher).nonFinite)
        assertFalse(OracleCypherCompiler("g").compile(cypher).nonFinite)
    }

    @Test
    fun `a statement that may work NaN out of finite numbers is found`() {
        listOf(
            "RETURN (-2.0) ^ 0.5", "RETURN (-8.0) ^ (1.0 / 3)", "RETURN (-2) ^ \$e", "UNWIND [(-2.0), 4.0] AS x RETURN count(x ^ 0.5)",
            "UNWIND \$l AS x RETURN x ^ 0.5", "UNWIND [2.0] AS x RETURN (-x) ^ 1.5", "RETURN \$b ^ 0.5", "UNWIND [0.5] AS y RETURN \$b ^ y",
            "RETURN (-(-(-2.0))) ^ 0.5",
            // An infinity past a double's range, which a product, sum or difference of finite floats may be, taken from itself.
            "RETURN 1e308 * 10 - 1e308 * 10", "RETURN 1e308 - (-1e308) - 1e308 * 10", "RETURN 1e308 * 10 * 0",
            "UNWIND [1e308] AS x RETURN x * 10 - x * 10", "UNWIND [1e308] AS x WITH x * 10 AS i RETURN i - i",
            "UNWIND [1.5] AS x RETURN (x + x) - (x + x)", "UNWIND \$l AS x RETURN x * 2 - x * 2",
        ).forEach { cypher ->
            val compiled = sqlite(cypher, mapOf("e" to 0.5, "l" to listOf(-2.0, 1e308), "b" to -2.0))
            assertTrue(compiled.nonFinite, cypher)
            assertTrue(nan in compiled.sql, "$cypher: ${compiled.sql}")
        }
    }

    @Test
    fun `a statement that can't work NaN out of finite numbers compiles as it did`() {
        listOf(
            // A power of a base given as no negative number, or to a whole exponent, or of numbers given whose power is a number.
            "RETURN 2.0 ^ 0.5", "RETURN (-8.0) ^ 3", "RETURN (-2) ^ \$w", "UNWIND [2.0] AS x RETURN x ^ 2", "UNWIND [2.0] AS x RETURN 2 ^ x",
            "RETURN \$p ^ 0.5", "UNWIND [0.5] AS y RETURN \$p ^ y", "RETURN (-(-2.0)) ^ 0.5",
            // Integers, which fail past a long's range rather than make an infinity, and floats given whose result is finite.
            "UNWIND [1, 2] AS x RETURN x * 2 - x * 3", "UNWIND range(1, 3) AS x RETURN x * x - x * x", "UNWIND \$i AS x RETURN x + x - (x + x)",
            "RETURN 1e300 * 10 - 1e300 * 10", "RETURN (1e300 + 1e300) - (1e300 + 1e300)", "RETURN (1e300 - 1e10) * 0",
            "UNWIND [1, 2] AS x WITH x * 2 AS y RETURN y - y", "RETURN reduce(t = 0, x IN [1, 2] | t * x) - 1",
            "MATCH (n:A) RETURN size(n.l) * 2 - size(n.k) * 2", "MATCH (n:A) WITH count(n) AS c RETURN c * 2 - c * 2",
            "UNWIND [x IN [1, 2] | x * 2] AS y RETURN y * 3 - y * 3",
        ).forEach { cypher ->
            val compiled = sqlite(cypher, mapOf("w" to 2L, "i" to listOf(1L, 2L), "p" to 2.0))
            assertFalse(compiled.nonFinite, cypher)
            assertFalse("'\$.\"\$numberDouble\"')" in compiled.sql, "$cypher: ${compiled.sql}")
        }
    }

    @Test
    @OptIn(DrivineInternalApi::class)
    fun `a fragment that may work NaN out of finite numbers is compiled as one that may, on SQLite alone`() {
        val cypher = "\$a * 10 - \$a * 10"
        val sqliteFragment = SqliteCypherCompiler("g").value(cypher, emptyMap(), mapOf("a" to 1e308))
        assertTrue(sqliteFragment.nonFinite)
        assertTrue(nan in sqliteFragment.sql, sqliteFragment.sql)
        assertFalse(SqliteCypherCompiler("g").value(cypher, emptyMap(), mapOf("a" to 1.5)).nonFinite)
        assertFalse(OracleCypherCompiler("g").value(cypher, emptyMap(), mapOf("a" to 1e308)).nonFinite)
        // Postgres keeps the exact 1e309 a double has no room for, and reads it again as the infinity it is (#809).
        assertTrue(PostgresCypherCompiler("g").value(cypher, emptyMap(), mapOf("a" to 1e308)).nonFinite)
    }

    @Test
    fun `a statement that writes finite values it may take for an infinity stores them, refused only where it works NaN out`() {
        SqliteStore().use { store ->
            val written = "UNWIND [1.5, 2.5] AS x WITH x * 2 AS y CREATE (n:CyWrite {v: y - y, w: [y * 3, y + y], r: y ^ 0.5}) RETURN n.v"
            assertTrue(sqlite(written).nonFinite)
            assertEquals(listOf("0.0", "0.0"), store.rows(written))
            store.rows("CREATE (:CyStored {x: 1.5})")
            assertEquals(listOf("0.75"), store.rows("MATCH (s:CyStored) SET s.y = s.x * s.x - s.x RETURN s.y"))
            // Failed with the words writes.yaml's step quotes, of NaN an overflow or a power works out.
            listOf("UNWIND [1e308] AS x CREATE (n:CyWrite {v: x * 10 - x * 10})", "CREATE (n:CyWrite {v: (-2.0) ^ 0.5})").forEach {
                assertTrue(SqliteCypherCompiler.NAN_WRITTEN in store.run(it), it)
            }
            val quoted = CypherSpec.load("writes.yaml").cases.single { it.name == "NaN worked out of finite numbers and stored" }
                .steps.single { it.error != null }
            assertTrue(SqliteCypherCompiler.NAN_WRITTEN in quoted.note.orEmpty())
        }
    }
}
