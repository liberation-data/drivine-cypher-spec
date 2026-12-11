package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.LocalDate
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#608: temporal arithmetic Neo4j 2026.10 refuses when it plans the statement (22NB1, 22N27)
 * gave null on the SQL stores, so `SET n.x = …` removed the property. Where both sides' kinds are known to the statement, a
 * pair Neo4j defines no arithmetic of is refused as the statement compiles (refusals.yaml), and `-` with an instant on the
 * right whatever the left. In a statement that writes, an instant the statement makes less a value only the row tells that is
 * no duration fails as it runs, as Neo4j fails it (22N01; writes.yaml); a read gives null, as before (#453).
 */
class TemporalArithmeticOfKindTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))
    private val date = mapOf("d" to LocalDate.of(2024, 1, 31), "i" to 1L, "n" to null)

    private fun refused(cypher: String, parameters: Map<String, Any?> = date): List<String> = compilers.map { compiler ->
        assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher, parameters) }.message!!
    }

    /** What [cypher] gives on SQLite in memory: its rows' values as JSON text, or `fails: <message>`. */
    private fun sqlite(cypher: String, parameters: Map<String, Any?> = date): String = SqliteStore().use { it.run(cypher, parameters) }

    private val seed = "CREATE (:T {d: date('2020-01-02'), du: duration('P1D'), i: 1, vs: 'a', z: 'kept'})"
    private val left = "MATCH (n:T) RETURN n.z"

    /** [cypher] run over the node [seed] makes: what it gives, and what it left of `z`. */
    private fun written(cypher: String, parameters: Map<String, Any?> = date): Pair<String, String> = SqliteStore().use { store ->
        store.run(seed)
        store.run(cypher, parameters) to store.run(left)
    }

    @Test
    fun `arithmetic of known kinds Neo4j defines none of is refused, in a read and a write`() {
        val forms = mapOf(
            "\$d - 1" to "- takes a duration from a date, not an integer", "date() - 1" to "- takes a duration from a date, not an integer",
            "localtime() - 1" to "- takes a duration from a localtime, not an integer", "\$d - \$i" to "- takes a duration from a date, not an integer",
            "duration('P1D') - 1" to "- takes a duration from a duration, not an integer",
            "date('2024-01-01') - 1.5" to "- takes a duration from a date, not a float",
            "\$d + 1" to "+ of a date takes a duration, a text or a list, not an integer", "date() + 1" to "+ of a date takes a duration, a text or a list, not an integer",
            "time() + 1" to "+ of a time takes a duration, a text or a list, not an integer", "1 + \$d" to "+ of a date takes a duration, a text or a list, not an integer",
            "duration('P1D') + 1" to "+ of a duration takes a temporal value, a text or a list, not an integer",
            "1 + duration('P1D')" to "+ of a duration takes a temporal value, a text or a list, not an integer",
            "date() + date()" to "+ of a date takes a duration, a text or a list, not a date", "\$d + \$d" to "+ of a date takes a duration, a text or a list, not a date",
            "datetime() + localtime()" to "+ of a datetime takes a duration, a text or a list, not a localtime",
            "date() - date()" to "- takes a duration from a temporal value, not a date", "datetime() - date()" to "- takes a duration from a temporal value, not a date",
            "duration('P1D') - date()" to "- takes a duration from a temporal value, not a date", "1 - \$d" to "- takes a duration from a temporal value, not a date",
            "\$d - \$d" to "- takes a duration from a temporal value, not a date", "1 - duration('P1D')" to "- takes a duration from a temporal value, not from an integer",
            "duration('P1D') * duration('P1D')" to "* takes a duration and a number, not two durations",
            "duration('P1D') / duration('P1D')" to "/ takes a duration and a number, not two durations",
            "2 / duration('P1D')" to "/ takes a duration divided by a number, not an integer by a duration",
            "localdatetime() % 2" to "% takes numbers, not a localdatetime", "2 % duration('P1D')" to "% takes numbers, not a duration",
            "date() ^ 2" to "^ takes numbers, not a date",
            // Already refused (#345), in the same words.
            "\$d * 2" to "* takes numbers or a duration, not a date", "2 * date()" to "* takes numbers or a duration, not a date",
        )
        for ((e, message) in forms) {
            for (cypher in listOf("RETURN $e", "MATCH (n) WHERE ($e) IS NULL RETURN n", "WITH $e AS x RETURN x", "MATCH (n) SET n.x = $e")) {
                refused(cypher).forEach { assertEquals("$message, as in Neo4j.", it, cypher) }
            }
        }
        // A variable bound to a temporal value or a number is of its kind.
        refused("WITH date('2024-01-01') AS d, 1 AS k RETURN d - k").forEach { assertEquals("- takes a duration from a date, not an integer, as in Neo4j.", it) }
        refused("UNWIND [date('2024-01-01')] AS d RETURN d + d").forEach { assertEquals("+ of a date takes a duration, a text or a list, not a date, as in Neo4j.", it) }
    }

    @Test
    fun `an instant on the right of a minus is refused whatever the left, as Neo4j refuses it`() {
        for (cypher in listOf("MATCH (n) RETURN n.d - \$d", "MATCH (n) WHERE n.d - date() > duration('P1D') RETURN n", "MATCH (n) SET n.x = n.d - \$d")) {
            refused(cypher).forEach { assertEquals("- takes a duration from a temporal value, not a date, as in Neo4j.", it, cypher) }
        }
        // Null written or given on the left gives null.
        assertEquals("[null]", sqlite("RETURN null - date('2024-01-01')"))
        assertEquals("[null]", sqlite("RETURN \$n - \$d"))
    }

    @Test
    fun `arithmetic Neo4j defines of temporal values, and a text or a list put together with one, is compiled as before`() {
        assertContains(sqlite("RETURN \$d + duration('P1D')"), "\"v\":\"2024-02-01\"")
        assertContains(sqlite("RETURN duration('P1D') + \$d"), "\"v\":\"2024-02-01\"")
        assertContains(sqlite("RETURN date('2024-01-31') - duration('P1D')"), "\"v\":\"2024-01-30\"")
        assertContains(sqlite("RETURN duration('P1D') + duration('PT1H')"), "\"v\":\"P1DT1H\"")
        assertContains(sqlite("RETURN duration('P2D') - duration('P1D')"), "\"v\":\"P1D\"")
        assertContains(sqlite("RETURN duration('P1D') * 2"), "\"v\":\"P2D\"")
        assertContains(sqlite("RETURN 2 * duration('P1D')"), "\"v\":\"P2D\"")
        assertContains(sqlite("RETURN duration('P2D') / 2"), "\"v\":\"P1D\"")
        assertEquals("[\"2024-01-31a\"]", sqlite("RETURN \$d + 'a'"))
        assertEquals("[\"a2024-01-31\"]", sqlite("RETURN 'a' + date('2024-01-31')"))
        assertContains(sqlite("RETURN date('2024-01-31') + [1]"), ",1]")
        assertEquals("[null]", sqlite("RETURN date('2024-01-31') + null"))
        // A side only the row tells, in a read: null, as before (#453).
        assertEquals("[null,null]", sqlite("UNWIND \$l AS x RETURN date('2024-01-01') - x", date + ("l" to listOf(1, LocalDate.of(2024, 1, 1)))).replace(" ", ""))
        // An item of a list written of integers is one, as Neo4j types it.
        refused("UNWIND [1] AS x RETURN date('2024-01-01') - x").forEach { assertEquals("- takes a duration from a date, not an integer, as in Neo4j.", it) }
        compilers.forEach { compiler ->
            listOf("MATCH (n) RETURN n.d - 1", "MATCH (n) RETURN n.d + n.e", "MATCH (n) RETURN date() + n.x", "MATCH (n) RETURN 2 / n.du").forEach { compiler.compile(it) }
        }
    }

    @Test
    fun `an instant less a value the row tells that is no duration fails a write, which leaves the data as it was, and a read gives null`() {
        for (e in listOf("\$d - n.d", "date('2024-01-01') - n.d", "date() - n.i", "\$d - n.vs", "(\$d - n.d) + duration('P1D')")) {
            for (cypher in listOf("MATCH (n:T) SET n.z = $e", "MATCH (n:T) WHERE ($e) IS NULL DETACH DELETE n", "MATCH (n:T) WITH n, $e AS v SET n.z = 1")) {
                val (gave, left) = written(cypher)
                assertTrue(gave.startsWith("fails: "), "$cypher: $gave")
                assertEquals("[\"kept\"]", left, cypher)
            }
            assertEquals("[null]", written("MATCH (n:T) RETURN $e").first, e)
        }
        // Where nothing is gathered, it fails as it runs, naming the kind.
        val (gave, _) = written("MATCH (n:T) SET n.z = reduce(s = null, x IN [n.d] | \$d - x)")
        assertContains(gave, "- takes a duration from a temporal value, as in Neo4j, not a date")
        val (text, _) = written("MATCH (n:T) SET n.z = reduce(s = null, x IN [n.vs] | \$d - x)")
        assertContains(text, "- takes a duration from a temporal value, as in Neo4j, not a text")
        // A duration or null the row tells writes.
        assertContains(written("MATCH (n:T) SET n.z = \$d - n.du RETURN n.z").first, "2024-01-30")
        assertEquals("[[null]]", written("MATCH (n:T) SET n.z = \$d - n.missing RETURN [n.z]").first)
    }
}
