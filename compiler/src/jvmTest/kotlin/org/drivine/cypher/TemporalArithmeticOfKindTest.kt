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
 * right whatever the left. In a statement that writes, arithmetic Cypher has none of fails as it runs where neither side is null,
 * as Neo4j fails it (22N01; writes.yaml): of a temporal value the statement makes and a value only the row tells of a kind it
 * takes none of (`date() - n.d`, `date() + n.i`, `n.i - duration('P1D')`, `duration('P1D') * n.d`), and of a temporal value
 * Neo4j types as any value (`coalesce(null, date()) - 1`), which is not refused; a read gives null, as before (#453).
 */
class TemporalArithmeticOfKindTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))
    private val date = mapOf("d" to LocalDate.of(2024, 1, 31), "i" to 1L, "n" to null)

    private fun refused(cypher: String, parameters: Map<String, Any?> = date): List<String> = compilers.map { compiler ->
        assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher, parameters) }.message!!
    }

    /** What [cypher] gives on SQLite in memory: its rows' values as JSON text, or `fails: <message>`. */
    private fun sqlite(cypher: String, parameters: Map<String, Any?> = date): String = SqliteStore().use { it.run(cypher, parameters) }

    private val seed = "CREATE (:T {d: date('2020-01-02'), du: duration('P1D'), i: 1, vs: 'a', vb: true, z: 'kept'})"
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
        // Null written or given on the left too, as Neo4j 2026.10.2 refuses it (22NB1, 22N27).
        refused("RETURN null - date('2024-01-01')").forEach { assertEquals("- takes a duration from a temporal value, not a date, as in Neo4j.", it) }
        refused("RETURN \$n - \$d").forEach { assertEquals("- takes a duration from a temporal value, not a date, as in Neo4j.", it) }
    }

    @Test
    fun `anything divided by a duration is refused whatever the left, and percent of one either side`() {
        for ((cypher, message) in listOf(
            "MATCH (n) RETURN n.vi / duration('P1D')" to "/ takes a duration divided by a number, not a value by a duration",
            "MATCH (n) SET n.x = n.vi / duration('P1D')" to "/ takes a duration divided by a number, not a value by a duration",
            "RETURN null / duration('P1D')" to "/ takes a duration divided by a number, not a value by a duration",
            "RETURN 2.5 / duration('P1D')" to "/ takes a duration divided by a number, not a float by a duration",
            "MATCH (n) RETURN n.vi % duration('P1D')" to "% takes numbers, not a duration", "MATCH (n) RETURN duration('P1D') % n.vi" to "% takes numbers, not a duration",
        )) {
            refused(cypher).forEach { assertEquals("$message, as in Neo4j.", it, cypher) }
        }
        // A duration only the row tells is divided as before.
        compilers.forEach { it.compile("MATCH (n) RETURN n.du / 2") }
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
        // A sum around it reads it in flight, which fails too.
        assertContains(written("MATCH (n:T) SET n.z = reduce(s = null, x IN [n.d] | (\$d - x) + duration('P1D'))").first,
            "- takes a duration from a temporal value, as in Neo4j, not a date")
        // A duration or null the row tells writes.
        assertContains(written("MATCH (n:T) SET n.z = \$d - n.du RETURN n.z").first, "2024-01-30")
        assertEquals("[[null]]", written("MATCH (n:T) SET n.z = \$d - n.missing RETURN [n.z]").first)
    }

    @Test
    fun `a chain of durations added to and taken from a value the row tells tests what each level takes, and is written where each does`() {
        // Each level that a level below it rules out the failure of is not tested again (Value.Json.rowTested); one it doesn't is.
        for (e in listOf(
            "n.vs - duration('P1D') + duration('PT1H') - duration('P1D')", "n.i + duration('P1D') + duration('PT1H')",
            // A text plus a duration is a text, which no duration is taken from.
            "n.vs + duration('P1D') - duration('P1D')", "n.vs + duration('P1D') + duration('PT1H') - duration('P1D')",
            // A date less a duration is a temporal value, but no duration, which a date takes.
            "\$d - (n.d - duration('P1D'))", "duration('P1D') * (n.du + duration('P1D'))",
        )) {
            val (gave, left) = written("MATCH (n:T) SET n.z = $e")
            assertTrue(gave.startsWith("fails: "), "$e: $gave")
            assertEquals("[\"kept\"]", left, e)
        }
        // Bound to a variable, by a WITH or a CALL's RETURN, of a UNION too, arithmetic of it is tested again.
        for (cypher in listOf(
            "MATCH (n:T) WITH n, n.vs + duration('P1D') AS x SET n.z = x - duration('P1D')",
            "MATCH (n:T) CALL (n) { RETURN n.d - duration('P1D') AS x UNION RETURN n.vs + duration('P1D') AS x } SET n.z = x - duration('P1D')",
        )) {
            val (gave, left) = written(cypher)
            assertTrue(gave.startsWith("fails: "), "$cypher: $gave")
            assertEquals("[\"kept\"]", left, cypher)
        }
        assertContains(written("MATCH (n:T) SET n.z = reduce(s = null, x IN [n.vs] | x + duration('P1D') - duration('P1D'))").first,
            "- takes a duration from a temporal value, as in Neo4j, not a text")
        assertContains(written("MATCH (n:T) SET n.x = n.d - duration('P1D') + duration('PT1H') - duration('P1D') + duration('P2D') RETURN n.x").first, "2020-01-02")
        assertContains(written("MATCH (n:T) SET n.x = n.du + duration('P1D') - duration('PT1H') + duration('P1D') RETURN n.x").first, "P3DT-1H")
        assertContains(written("MATCH (n:T) SET n.x = n.vs + duration('P1D') + duration('PT1H') RETURN n.x").first, "aP1DPT1H")
        assertContains(written("MATCH (n:T) WITH n, n.d - duration('P1D') AS x SET n.x = x + duration('P1D') RETURN n.x").first, "2020-01-02")
    }

    @Test
    fun `a temporal value plus or less a value the row tells of a kind Cypher has none of fails a write, and a read gives null`() {
        // Before drivine-cypher-spec#608 each of these wrote null on SQLite, where Neo4j fails it as it runs (22N01).
        val failing = listOf(
            "date('2024-01-01') + n.i", "n.i + date('2024-01-01')", "\$d + n.vb", "n.d + \$d", "datetime('2024-01-01T00:00Z') + n.d", "localtime('12:00') + 1.5 * n.i",
            "duration('P1D') + n.i", "n.vb + duration('P1D')", "duration('P1D') - n.d", "duration('P1D') - n.i", "duration('P1D') - n.vs",
            "(duration('P1D') - n.d) + duration('P1D')", "date('2024-01-01') + [{a: 1}, n.i][0]",
            // A value that is no temporal value less a duration the statement makes (Neo4j 2026.10.2: Expected the value P1D to be of type INTEGER | FLOAT).
            "n.i - duration('P1D')", "n.vs - duration('P1D')", "n.vb - duration('P1D')",
        )
        for (e in failing) {
            for (cypher in listOf("MATCH (n:T) SET n.z = $e", "MATCH (n:T) WHERE ($e) IS NULL DETACH DELETE n", "MATCH (n:T) WITH n, $e AS v SET n.z = 1")) {
                val (gave, left) = written(cypher)
                assertTrue(gave.startsWith("fails: "), "$cypher: $gave")
                assertEquals("[\"kept\"]", left, cypher)
            }
            assertEquals("[null]", written("MATCH (n:T) RETURN $e").first, e)
        }
        // Where nothing is gathered, it fails as it runs, naming the kind.
        assertContains(written("MATCH (n:T) SET n.z = reduce(s = null, x IN [n.i] | date('2024-01-01') + x)").first,
            "+ of a temporal value takes a duration, a text or a list, and of a duration a temporal value too, as in Neo4j, not a number")
        assertContains(written("MATCH (n:T) SET n.z = reduce(s = null, x IN [n.d] | duration('P1D') - x)").first,
            "- takes a duration from a temporal value, as in Neo4j, not a date")
        assertContains(written("MATCH (n:T) SET n.z = reduce(s = null, x IN [n.i] | x - duration('P1D'))").first,
            "- takes a duration from a temporal value, as in Neo4j, not a number")
        // What Cypher works out writes: a duration, a text, a list, a moment beside a duration, and null.
        for ((e, z) in listOf(
            "date('2024-01-01') + n.du" to "2024-01-02", "n.du + date('2024-01-01')" to "2024-01-02", "duration('P1D') + n.d" to "2020-01-03",
            "n.d + duration('P1D')" to "2020-01-03", "duration('P1D') + n.du" to "P2D", "duration('P1D') - n.du" to "PT0S",
            "date('2024-01-01') + n.vs" to "2024-01-01a", "n.vs + duration('P1D')" to "aP1D", "toString(date('2024-01-01') + n.missing)" to "null",
            "toString(duration('P1D') - n.missing)" to "null", "n.d - duration('P1D')" to "2020-01-01", "n.du - duration('P1D')" to "PT0S",
            "toString(n.missing - duration('P1D'))" to "null",
        )) {
            assertContains(written("MATCH (n:T) SET n.z = $e RETURN [n.z]").first, z, message = e)
        }
        // A list put together with one is a list, in a statement that writes too (a property can't hold it, as in Neo4j).
        assertContains(written("MATCH (n:T) SET n.z = 'x' RETURN date('2024-01-01') + [n.i]").first, ",1]")
    }

    @Test
    fun `a duration scaled by a value the row tells that is no number fails a write, and a read gives null`() {
        // Before drivine-cypher-spec#608 each of these wrote null on SQLite, where Neo4j 2026.10.2 fails it as it runs (22N01:
        // "Expected the value 2020-01-02 to be of type FLOAT or INTEGER, but was of type DATE").
        val failing = listOf(
            "duration('P1D') * n.d" to "* of a date", "n.d * duration('P1D')" to "* of a date", "duration('P1D') / n.d" to "/ of a date",
            "duration('P1D') * n.vs" to "* of a text", "n.vb * duration('P1D')" to "* of a truth value",
            "n.du * coalesce(null, duration('P1D'))" to "* of a duration", "coalesce(null, duration('P1D')) / n.du" to "/ of a duration",
        )
        for ((e, kind) in failing) {
            for (cypher in listOf("MATCH (n:T) SET n.z = $e", "MATCH (n:T) WHERE ($e) IS NULL DETACH DELETE n", "MATCH (n:T) WITH n, $e AS v SET n.z = 1")) {
                val (gave, left) = written(cypher)
                assertTrue(gave.startsWith("fails: "), "$cypher: $gave")
                assertEquals("[\"kept\"]", left, cypher)
            }
            assertContains(written("MATCH (n:T) SET n.z = reduce(s = null, x IN [1] | $e)").first,
                "Arithmetic takes numbers, and a temporal value where Cypher has arithmetic of it, as in Neo4j, not $kind", message = e)
            assertEquals("[null]", written("MATCH (n:T) RETURN $e").first, e)
            compilers.forEach { it.compile("MATCH (n:T) SET n.z = $e", date) }
        }
        // A number or null the row tells writes, as in Neo4j.
        for ((e, z) in listOf(
            "duration('P1D') * n.i" to "P1D", "n.i * duration('P1D')" to "P1D", "duration('P2D') / n.i" to "P2D", "duration('P1D') * 2" to "P2D",
            "2 * duration('P1D')" to "P2D", "duration('P2D') / 2" to "P1D", "coalesce(null, duration('P1D')) * n.i" to "P1D",
            "toString(duration('P1D') * n.missing)" to "null", "toString(n.missing * duration('P1D'))" to "null",
            "toString(duration('P1D') / n.missing)" to "null", "toString(coalesce(null, duration('P1D')) / n.missing)" to "null",
        )) {
            assertContains(written("MATCH (n:T) SET n.z = $e RETURN [n.z]").first, z, message = e)
        }
    }

    @Test
    fun `a temporal value beside a null Neo4j types as any value is of kind left open, not refused`() {
        // Neo4j types a coalesce(), a CASE or a list with a null among them as any value (#451), so it plans each of these.
        for (cypher in listOf(
            "RETURN [date('2024-01-01'), null][1] + 1", "RETURN coalesce(null, date('2024-01-01')) - 1", "MATCH (n) RETURN n.d - coalesce(null, \$d)",
            "RETURN CASE WHEN false THEN date('2024-01-01') ELSE null END % 2", "RETURN 2 / coalesce(duration('P1D'), null)",
        )) {
            compilers.forEach { it.compile(cypher, date) }
        }
        assertEquals("[null]", sqlite("RETURN [date('2024-01-01'), null][1] + 1"))
    }

    @Test
    fun `a temporal value Neo4j types as any value fails a write where it is not null as it runs, and a read gives null`() {
        // Neo4j 2026.10.2 plans each, and fails it as it runs (22N01); SQLite wrote null before, so SET removed the property.
        val failing = listOf(
            "coalesce(null, date()) - 1" to "- takes a duration from a temporal value, as in Neo4j, not a number",
            "coalesce(date(), null) - 1" to "- takes a duration from a temporal value, as in Neo4j, not a number",
            "[date('2024-01-01'), null][0] - 1" to "- takes a duration from a temporal value, as in Neo4j, not a number",
            "n.d - coalesce(null, \$d)" to "- takes a duration from a temporal value, as in Neo4j, not a date",
            "coalesce(null, date()) - n.i" to "- takes a duration from a temporal value, as in Neo4j, not a number",
            "date('2024-01-01') - coalesce(null, \$d)" to "- takes a duration from a temporal value, as in Neo4j, not a date",
            "coalesce(null, \$d) + coalesce(null, \$d)" to "+ of a temporal value takes a duration, a text or a list, and of a duration a temporal value too, as in Neo4j, not a date",
            "coalesce(null, date()) + 1" to "+ of a temporal value takes a duration, a text or a list, and of a duration a temporal value too, as in Neo4j, not a number",
            "1 - coalesce(null, duration('P1D'))" to "- takes a duration from a temporal value, as in Neo4j, not a number",
            "coalesce(null, date()) * 2" to "Arithmetic takes numbers, and a temporal value where Cypher has arithmetic of it, as in Neo4j, not * of a date",
            "n.du / coalesce(null, duration('P1D'))" to "Arithmetic takes numbers, and a temporal value where Cypher has arithmetic of it, as in Neo4j, not / of a duration",
            "coalesce(null, duration('P1D')) * duration('P1D')" to "Arithmetic takes numbers, and a temporal value where Cypher has arithmetic of it, as in Neo4j, not * of a duration",
        )
        for ((e, message) in failing) {
            for (cypher in listOf("MATCH (n:T) SET n.z = $e", "MATCH (n:T) WHERE ($e) IS NULL DETACH DELETE n", "MATCH (n:T) WITH n, $e AS v SET n.z = 1")) {
                val (gave, left) = written(cypher)
                assertTrue(gave.startsWith("fails: "), "$cypher: $gave")
                assertEquals("[\"kept\"]", left, cypher)
            }
            assertContains(written("MATCH (n:T) SET n.z = reduce(s = null, x IN [1] | $e)").first, message, message = e)
            assertEquals("[null]", written("MATCH (n:T) RETURN $e").first, e)
            compilers.forEach { it.compile("MATCH (n:T) SET n.z = $e", date) }
        }
        // Null as it runs, either side: null, as in Neo4j. Arithmetic Cypher has of it writes.
        for ((e, z) in listOf(
            "[date('2024-01-01'), null][1] + 1" to "null", "CASE WHEN false THEN date() ELSE null END % 2" to "null", "n.d - coalesce(null, \$n)" to "null",
            "coalesce(null, date()) - n.missing" to "null", "n.missing - coalesce(null, \$d)" to "null", "coalesce(null, \$d) + coalesce(null, \$n)" to "null",
            "coalesce(null, \$d) - duration('P1D')" to "2024-01-30", "coalesce(null, \$d) - n.du" to "2024-01-30", "coalesce(null, \$d) + 'a'" to "2024-01-31a",
            "coalesce(null, duration('P1D')) * 2" to "P2D",
        )) {
            assertContains(written("MATCH (n:T) SET n.z = toString($e) RETURN [n.z]").first, z, message = e)
        }
    }

    @Test
    fun `a temporal value beside a float given, or carried by a WITH, fails a write as a row reads it, and runs over no rows`() {
        // Neo4j 2026.11 types a parameter given a float as any value: it runs each over no rows, and fails it as a row reads it
        // (22N01), as of a property (liberation-data/drivine-cypher-spec#715, measured).
        val float = date + ("f" to 1.5)
        for (e in listOf("date('2024-01-01') + \$f", "\$f + date('2024-01-01')", "date('2024-01-01') - \$f", "duration('P1D') + \$f")) {
            for (cypher in listOf("MATCH (n:T) SET n.z = $e", "WITH \$f AS f MATCH (n:T) SET n.z = ${e.replace("\$f", "f")}")) {
                val (gave, left) = written(cypher, float)
                assertTrue(gave.startsWith("fails: "), "$cypher: $gave")
                assertEquals("[\"kept\"]", left, cypher)
                compilers.forEach { it.compile(cypher.replace(":T", ":Nope"), float) }
            }
            assertEquals("[null]", written("MATCH (n:T) RETURN $e", float).first, e)
        }
    }

    @Test
    fun `a temporal value the statement makes that is null as it runs gives null beside any value, in a write too`() {
        for (e in listOf("date(n.missing) - n.d", "date(n.missing) + n.i", "n.i - duration(n.missing)", "[date('2024-01-01'), null][1] - n.d")) {
            assertEquals("[[null]]", written("MATCH (n:T) SET n.z = $e RETURN [n.z]").first, e)
        }
    }

    @Test
    fun `a value of an aggregate fails a write as it runs, and each compiler compiles the tests`() {
        val (gave, left) = written("MATCH (n:T) WITH \$d - max(n.d) AS v MATCH (k:T) SET k.z = v")
        assertTrue(gave.startsWith("fails: "), gave)
        assertEquals("[\"kept\"]", left)
        assertContains(written("MATCH (n:T) WITH \$d - max(n.du) AS v MATCH (k:T) SET k.z = v RETURN [k.z]").first, "2024-01-30")
        for (cypher in listOf(
            "MATCH (n:T) SET n.z = \$d - n.d", "MATCH (n:T) SET n.z = duration('P1D') + n.i", "MATCH (n:T) SET n.z = n.i - duration('P1D')",
            "MATCH (n:T) SET n.z = (\$d - n.d) + duration('P1D')", "MATCH (n:T) WITH \$d - max(n.d) AS v MATCH (k:T) SET k.z = v",
        )) {
            compilers.forEach { it.compile(cypher, date) }
        }
    }
}
