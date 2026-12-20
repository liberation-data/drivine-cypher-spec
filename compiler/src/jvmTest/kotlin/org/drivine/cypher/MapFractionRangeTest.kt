package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A time or a moment made of a map of its fields, `localtime({hour: 1, minute: 0, second: 0, millisecond: 1500})`, takes a
 * millisecond, a microsecond or a nanosecond only within its range, as Neo4j takes it (22N03), where each SQL store carried
 * one past it into the wrong digits (`01:00:00.150`): one written is refused as the statement compiles, and one read from
 * the store or given fails as the row reaches it (liberation-data/drivine-cypher-spec#880). SQLite runs here; Postgres's
 * and Oracle's SQL is checked for the test.
 */
class MapFractionRangeTest {

    private val time = "hour: 1, minute: 0, second: 0"

    @Test
    fun `a fraction written past its range is refused as the statement compiles, on every store`() {
        mapOf(
            "RETURN localtime({$time, millisecond: 1500})" to "localtime() takes a millisecond from 0 to 999, not 1500.",
            "RETURN localtime({$time, microsecond: 1500000})" to "localtime() takes a microsecond from 0 to 999999, not 1500000.",
            "RETURN localtime({$time, nanosecond: 1500000000})" to "localtime() takes a nanosecond from 0 to 999999999, not 1500000000.",
            "RETURN localtime({$time, millisecond: 5, microsecond: 1000})" to "localtime() takes a microsecond from 0 to 999 beside a millisecond, not 1000.",
            "RETURN localtime({$time, millisecond: 5, nanosecond: 1000000})" to "localtime() takes a nanosecond from 0 to 999999 beside a millisecond, not 1000000.",
            "RETURN localtime({$time, microsecond: 5, nanosecond: 1000})" to "localtime() takes a nanosecond from 0 to 999 beside a microsecond, not 1000.",
            "RETURN localtime({$time, millisecond: -1})" to "localtime() takes a millisecond from 0 to 999, not -1.",
            "RETURN datetime({year: 2024, month: 3, day: 1, $time, microsecond: 1500000})" to "datetime() takes a microsecond from 0 to 999999, not 1500000.",
        ).forEach { (cypher, message) ->
            listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
                val refused = assertFailsWith<CompilerException>(cypher) { compiler.compile(cypher, emptyMap()) }
                assertEquals(message, refused.message, cypher)
            }
        }
    }

    @Test
    fun `a fraction read or given past its range fails by name as the row reaches it, on SQLite`() {
        SqliteStore().use { store ->
            store.run("CREATE (:N {ms: 1500, us: 1500000, ns: 1500000000, small: 1000, ok: 999})")
            mapOf(
                "MATCH (n:N) RETURN localtime({$time, millisecond: n.ms})" to "localtime() takes a millisecond from 0 to 999, not 1500",
                "MATCH (n:N) RETURN localtime({$time, microsecond: n.us})" to "localtime() takes a microsecond from 0 to 999999, not 1500000",
                "MATCH (n:N) RETURN localtime({$time, nanosecond: n.ns})" to "localtime() takes a nanosecond from 0 to 999999999, not 1500000000",
                "MATCH (n:N) RETURN localtime({$time, millisecond: 5, microsecond: n.small})" to "localtime() takes a microsecond from 0 to 999 beside a millisecond, not 1000",
                "MATCH (n:N) RETURN datetime({year: 2024, month: 3, day: 1, $time, microsecond: n.us})" to "datetime() takes a microsecond from 0 to 999999, not 1500000",
            ).forEach { (cypher, named) ->
                val failure = runCatching { store.rows(cypher) }.exceptionOrNull()
                assertContains(failure?.message.orEmpty(), named, message = cypher)
            }
            val given = runCatching { store.rows("RETURN localtime({$time, millisecond: \$ms})", mapOf("ms" to 1500)) }.exceptionOrNull()
            assertContains(given?.message.orEmpty(), "localtime() takes a millisecond from 0 to 999, not 1500")
            // In range, written, read, given or null, each fraction makes the value it did.
            assertEquals(listOf(""""01:00:00.999""""), store.rows("MATCH (n:N) RETURN toString(localtime({$time, millisecond: n.ok})) AS t"))
            assertEquals(listOf(""""01:00:00.000042""""), store.rows("RETURN toString(localtime({$time, microsecond: \$us})) AS t", mapOf("us" to 42)))
            assertEquals(listOf(""""01:00:00.999999999""""), store.rows("RETURN toString(localtime({$time, nanosecond: 999999999})) AS t"))
            assertEquals(listOf(""""01:00:00.005999""""), store.rows("MATCH (n:N) RETURN toString(localtime({$time, millisecond: 5, microsecond: n.ok})) AS t"))
            assertEquals(listOf(""""01:00:00""""), store.rows("MATCH (n:N) RETURN toString(localtime({$time, millisecond: n.none})) AS t"))
            // In an aggregate, which binds no value in a subquery, and in a list comprehension, as much.
            assertEquals(listOf(""""01:00:00.999""""), store.rows("MATCH (n:N) RETURN toString(max(localtime({$time, millisecond: n.ok}))) AS t"))
            assertEquals(listOf("""["01:00:00.001","01:00:00.999"]"""), store.rows("RETURN [x IN [1, 999] | toString(localtime({$time, millisecond: x}))] AS t"))
        }
    }

    @Test
    fun `a fraction the statement makes an integer, or of a date by the calendar's other fields, is tested too, and a float fails as no whole number first`() {
        SqliteStore().use { store ->
            store.run("CREATE (:N {ms: 1500, f: 1500.5, l: [1, 2]})")
            mapOf(
                "RETURN localtime({$time, millisecond: 1000 + 500})" to "localtime() takes a millisecond from 0 to 999, not 1500",
                "MATCH (n:N) RETURN localtime({$time, millisecond: size(n.l) * 1000})" to "localtime() takes a millisecond from 0 to 999, not 2000",
                "RETURN localtime({$time, millisecond: -\$ms})" to "localtime() takes a millisecond from 0 to 999, not -1",
                "MATCH (n:N) RETURN localdatetime({year: 2024, week: 1, $time, millisecond: n.ms})" to "localdatetime() takes a millisecond from 0 to 999, not 1500",
                "MATCH (n:N) RETURN datetime({year: 2024, month: 1, day: 1, $time, millisecond: n.ms, timezone: '+02:00'})" to "datetime() takes a millisecond from 0 to 999, not 1500",
                "MATCH (n:N) RETURN localtime({$time, millisecond: n.f})" to "localtime() takes a whole number for millisecond, not a float",
            ).forEach { (cypher, named) ->
                val failure = runCatching { store.rows(cypher, if ("\$ms" in cypher) mapOf("ms" to 1) else emptyMap()) }.exceptionOrNull()
                assertContains(failure?.message.orEmpty(), named, message = cypher)
            }
        }
        val calendar = assertFailsWith<CompilerException> {
            SqliteCypherCompiler("g").compile("RETURN localdatetime({year: 2024, week: 1, $time, millisecond: 1500})", emptyMap())
        }
        assertEquals("localdatetime() takes a millisecond from 0 to 999, not 1500.", calendar.message)
    }

    @Test
    fun `Postgres and Oracle test a fraction read as the row reaches it, and one written not at all`() {
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            val name = compiler::class.simpleName
            val read = compiler.compile("MATCH (n:N) RETURN localtime({$time, millisecond: n.ms})", emptyMap()).sql
            assertContains(read, "localtime() takes a millisecond from 0 to 999, not", message = "$name:\n$read")
            val written = compiler.compile("RETURN localtime({$time, millisecond: 5})", emptyMap()).sql
            assertTrue("takes a millisecond from" !in written, "$name:\n$written")
        }
    }
}
