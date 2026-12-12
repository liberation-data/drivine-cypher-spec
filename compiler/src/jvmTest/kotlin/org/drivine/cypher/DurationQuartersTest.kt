package org.drivine.cypher

import org.drivine.cypher.host.HostFunctions
import org.drivine.cypher.host.callHost
import org.drivine.cypher.sql.SqlCypherCompiler
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.store.SqliteFunctions
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * drivine-cypher-spec#533: a duration's map took `quarters` on the SQL stores, as three months, where Neo4j 2026.10.1 refuses
 * it (`Unknown field: quarters`), written or worked out as the statement runs. A map the statement writes is refused as it
 * compiles, on each store; one a parameter or an expression gives is refused as any such map is, and one only read as the
 * statement runs fails it; SQLite's host function, which works out a written map's fields, has no field `quarters`. A field
 * that is null is left out, as Neo4j leaves out `quarters: null`, and a duration's `quarters` field, a date's `quarter` and a
 * truncation to a quarter are read as before.
 */
class DurationQuartersTest {

    private val compilers: List<SqlCypherCompiler> = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    private val refusal = "duration() takes no field quarters, as in Neo4j: give three months for each, as in duration({months: 3})."

    /** What [cypher] gives on SQLite in memory: its first row's value, or `fails: <message>`. */
    private fun sqlite(cypher: String, parameters: Map<String, Any?> = emptyMap()): String = SqliteHost.connection().use { c ->
        runCatching {
            val compiled = SqliteCypherCompiler("g").compile(cypher, parameters)
            c.prepareStatement(compiled.sql).use { s ->
                compiled.parameters.values.forEachIndexed { i, v -> s.setObject(i + 1, v) }
                s.executeQuery().use { r -> r.next(); r.getString(1) ?: "null" }
            }
        }.getOrElse { e -> "fails: ${e.message}" }
    }

    @Test
    fun `a map the statement writes with quarters is refused on each store as Neo4j refuses it`() {
        compilers.forEach { compiler ->
            listOf(
                "RETURN duration({quarters: 1})",
                "RETURN duration({quarters: 1, months: 1})",
                "RETURN duration({quarters: 0})",
                "WITH 1 AS x RETURN duration({quarters: x})",
                "CREATE (x:T {d: duration({quarters: 1})}) RETURN x.d",
                "RETURN duration({years: 1, quarters: \$q})",
            ).forEach { cypher ->
                val message = assertFailsWith<CompilerException>("$cypher on ${compiler::class.simpleName}") { compiler.compile(cypher, mapOf("q" to 1L)) }.message
                assertEquals(refusal, message, "$cypher on ${compiler::class.simpleName}")
            }
            // A name of no field, as Neo4j fails it too, is refused as before.
            assertFailsWith<CompilerException> { compiler.compile("RETURN duration({Quarters: 1})") }
            assertFailsWith<CompilerException> { compiler.compile("RETURN duration({foo: 1})") }
        }
    }

    @Test
    fun `a map a parameter or an expression gives with quarters is refused on each store`() {
        compilers.forEach { compiler ->
            listOf(
                "WITH {quarters: 1} AS m RETURN duration(m)" to emptyMap(),
                "UNWIND [{quarters: 1}] AS m RETURN duration(m)" to emptyMap(),
                "RETURN duration(\$m)" to mapOf("m" to mapOf("quarters" to 1L)),
            ).forEach { (cypher, parameters) ->
                assertFailsWith<CompilerException>("$cypher on ${compiler::class.simpleName}") { compiler.compile(cypher, parameters) }
            }
        }
        // Read only as the statement runs, it fails it, where it gave three months.
        assertContains(sqlite("UNWIND \$l AS m RETURN duration(m) AS r", mapOf("l" to listOf(mapOf("quarters" to 1L)))), "fails: ")
    }

    @Test
    fun `quarters that is null is left out as Neo4j leaves it out`() {
        assertContains(sqlite("RETURN toString(duration({years: 1, quarters: null})) AS r"), "P1Y")
        compilers.forEach { it.compile("RETURN duration({years: 1, quarters: null}) AS r") }
        // A parameter that is null too, as Neo4j makes one map of either.
        val q = mapOf("q" to null)
        assertEquals("\"P1Y\"", sqlite("RETURN toString(duration({years: 1, quarters: \$q})) AS r", q))
        assertEquals("\"P1Y\"", sqlite("RETURN toString(duration({years: \$y, quarters: \$q})) AS r", q + ("y" to 1L)))
        compilers.forEach { it.compile("RETURN duration({years: 1, quarters: \$q}) AS r", q) }
        // Alone, it is no field, as a map of nulls is none.
        compilers.forEach { compiler ->
            assertEquals("duration() takes a field that isn't null, as in Neo4j.", assertFailsWith<CompilerException> { compiler.compile("RETURN duration({quarters: \$q})", q) }.message)
        }
    }

    @Test
    fun `a quarter is read where Neo4j reads one`() {
        assertEquals("\"2020-04-01\"", sqlite("RETURN toString(date.truncate('quarter', date('2020-05-05'))) AS r"))
        assertEquals("2", sqlite("RETURN date('2020-05-05').quarter AS r"))
        assertEquals("\"2020-04-01\"", sqlite("RETURN toString(date({year: 2020, quarter: 2})) AS r"))
        assertEquals("0", sqlite("RETURN duration('P1D').quarters AS r"))
        assertEquals("2", sqlite("RETURN duration('P7M').quartersOfYear AS r"))
    }

    @Test
    fun `SQLite's host function has no field quarters in a duration's map`() {
        val temporal = HostFunctions.all.filter { it.name == SqliteFunctions.TEMPORAL }
        val failed = runCatching { callHost(temporal, listOf("duration", "quarters", 1L), "") }.exceptionOrNull()?.message
        assertEquals("drivine_temporal('duration', …) has no field quarters.", failed?.substringAfter("failed: "))
        assertEquals("P1Y3M", callHost(temporal, listOf("duration", "years", 1L, "months", 3L), ""))
    }
}
