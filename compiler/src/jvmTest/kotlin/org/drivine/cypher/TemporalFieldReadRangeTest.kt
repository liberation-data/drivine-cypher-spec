package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A field of a truncation, or of a map that lays fields over another temporal value (`datetime({datetime: …, microsecond: …})`),
 * read from the store or given as a parameter, past its range, fails as the row reaches it, as Neo4j fails it (22N03), where
 * Postgres dropped it, SQLite carried it into the next field and Oracle gave null (liberation-data/drivine-cypher-spec#878).
 * A field written past its range is refused as the statement compiles, as it was. SQLite runs here; Postgres's and Oracle's
 * SQL is checked for the test.
 */
class TemporalFieldReadRangeTest {

    @Test
    fun `a stored or given field past its range fails by name as the row reaches it, on SQLite`() {
        SqliteStore().use { store ->
            store.run("CREATE (:N {us: 1500000, ms: 1500, neg: -1, ns: 1500000000, h: 25, m: 13, ok: 999, f: 1500000.5, z: datetime('2024-03-15T10:11:12.5Z'), l: localdatetime('2024-03-15T10:11:12.5')})")
            mapOf(
                "MATCH (n:N) RETURN datetime.truncate('day', n.z, {microsecond: n.us})" to "datetime.truncate() takes a microsecond from 0 to 999999, not 1500000",
                "MATCH (n:N) RETURN datetime.truncate('day', n.z, {millisecond: n.ms})" to "datetime.truncate() takes a millisecond from 0 to 999, not 1500",
                "MATCH (n:N) RETURN datetime.truncate('day', n.z, {microsecond: n.neg})" to "datetime.truncate() takes a microsecond from 0 to 999999, not -1",
                "MATCH (n:N) RETURN datetime.truncate('second', n.z, {nanosecond: n.ns})" to "datetime.truncate() takes a nanosecond from 0 to 999999999, not 1500000000",
                "MATCH (n:N) RETURN datetime.truncate('day', n.z, {millisecond: n.ok, microsecond: n.ms})" to "datetime.truncate() takes a microsecond from 0 to 999 beside a millisecond, not 1500",
                "MATCH (n:N) RETURN localdatetime.truncate('hour', n.l, {microsecond: n.us})" to "localdatetime.truncate() takes a microsecond from 0 to 999999, not 1500000",
                "MATCH (n:N) RETURN localdatetime.truncate('day', n.l, {hour: n.h})" to "localdatetime.truncate() takes an hour from 0 to 23, not 25",
                "MATCH (n:N) RETURN localdatetime.truncate('day', n.l, {month: n.m})" to "localdatetime.truncate() takes a month from 1 to 12, not 13",
                "MATCH (n:N) RETURN datetime({datetime: n.z, microsecond: n.us})" to "datetime() takes a microsecond from 0 to 999999, not 1500000",
                "MATCH (n:N) RETURN datetime({datetime: n.z, nanosecond: n.ns})" to "datetime() takes a nanosecond from 0 to 999999999, not 1500000000",
                "MATCH (n:N) RETURN localtime({time: localtime('10:11:12'), millisecond: 5, microsecond: n.ms})" to "localtime() takes a microsecond from 0 to 999 beside a millisecond, not 1500",
                "MATCH (n:N) RETURN datetime({datetime: n.z, hour: n.h})" to "datetime() takes an hour from 0 to 23, not 25",
                "MATCH (n:N) RETURN datetime.truncate('millisecond', n.z, {microsecond: n.ms})" to "datetime.truncate() takes a microsecond from 0 to 999 beside a millisecond, not 1500",
                "MATCH (n:N) RETURN datetime.truncate('millisecond', n.z, {nanosecond: n.ms})" to "datetime.truncate() takes a nanosecond from 0 to 999 in a cut to the millisecond, not 1500",
                "MATCH (n:N) RETURN datetime.truncate('microsecond', n.z, {nanosecond: n.ms})" to "datetime.truncate() takes a nanosecond from 0 to 999 beside a microsecond, not 1500",
                "MATCH (n:N) RETURN datetime.truncate('second', n.z, {millisecond: n.ok, nanosecond: n.ns})" to "datetime.truncate() takes a nanosecond from 0 to 999999 beside a millisecond, not 1500000000",
                "MATCH (n:N) RETURN localtime({time: localtime('10:11:12'), millisecond: 5, nanosecond: n.ns})" to "localtime() takes a nanosecond from 0 to 999999 beside a millisecond, not 1500000000",
                "MATCH (n:N) RETURN localtime({time: localtime('10:11:12'), microsecond: 5, nanosecond: n.ms})" to "localtime() takes a nanosecond from 0 to 999 beside a microsecond, not 1500",
                // A float past the range fails as a float, as it did, before its range is read.
                "MATCH (n:N) RETURN datetime.truncate('day', n.z, {microsecond: n.f})" to "datetime.truncate() takes a whole number for microsecond, not a float",
                "MATCH (n:N) RETURN datetime({datetime: n.z, microsecond: n.f})" to "datetime() takes a whole number for microsecond, not a float",
                // A statement that writes the value fails so too.
                "MATCH (n:N) SET n.w = datetime.truncate('day', n.z, {microsecond: n.us}) RETURN n.w" to "datetime.truncate() takes a microsecond from 0 to 999999, not 1500000",
            ).forEach { (cypher, named) ->
                val failure = runCatching { store.rows(cypher) }.exceptionOrNull()
                assertContains(failure?.message.orEmpty(), named, message = cypher)
            }
            val given = runCatching { store.rows("MATCH (n:N) RETURN datetime.truncate('second', n.z, {microsecond: \$us})", mapOf("us" to 1500000)) }.exceptionOrNull()
            assertContains(given?.message.orEmpty(), "datetime.truncate() takes a microsecond from 0 to 999999, not 1500000")
            // In range, read from the store or given, the field is laid over the value as before.
            assertEquals(listOf(""""2024-03-15T00:00:00.000999Z""""), store.rows("MATCH (n:N) RETURN toString(datetime.truncate('day', n.z, {microsecond: n.ok})) AS t"))
            assertEquals(listOf(""""2024-03-15T10:11:12.000042Z""""), store.rows("MATCH (n:N) RETURN toString(datetime.truncate('second', n.z, {microsecond: \$us})) AS t", mapOf("us" to 42)))
            assertEquals(listOf(""""2024-03-15T00:00:00.999007Z""""), store.rows("MATCH (n:N) RETURN toString(datetime.truncate('day', n.z, {millisecond: n.ok, microsecond: 7})) AS t"))
            assertEquals(listOf(""""2024-03-15T10:11:12.000999Z""""), store.rows("MATCH (n:N) RETURN toString(datetime({datetime: n.z, microsecond: n.ok})) AS t"))
            assertEquals(listOf(""""2024-03-15T10:11:12.000000999Z""""), store.rows("MATCH (n:N) RETURN toString(datetime({datetime: n.z, nanosecond: n.ok})) AS t"))
            assertEquals(listOf(""""2024-03-15T10:11:12.500999Z""""), store.rows("MATCH (n:N) RETURN toString(datetime.truncate('millisecond', n.z, {microsecond: n.ok})) AS t"))
            // A field read as null is its least, as one left out is, and in range.
            assertEquals(listOf(""""2024-03-15T00:00:00Z""""), store.rows("MATCH (n:N) RETURN toString(datetime.truncate('day', n.z, {microsecond: n.none})) AS t"))
            assertEquals(listOf(""""2024-03-15T10:11:12Z""""), store.rows("MATCH (n:N) RETURN toString(datetime({datetime: n.z, nanosecond: n.none})) AS t"))
        }
    }

    @Test
    fun `Postgres and Oracle test a field read as the row reaches it, and a field written not at all`() {
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            val name = compiler::class.simpleName
            val read = compiler.compile("MATCH (n:N) RETURN datetime.truncate('day', n.z, {microsecond: n.us})", emptyMap()).sql
            assertContains(read, "datetime.truncate() takes a microsecond from 0 to 999999, not", message = "$name:\n$read")
            val over = compiler.compile("MATCH (n:N) RETURN datetime({datetime: n.z, microsecond: n.us})", emptyMap()).sql
            assertContains(over, "datetime() takes a microsecond from 0 to 999999, not", message = "$name:\n$over")
            listOf("datetime.truncate('day', n.z, {microsecond: 5})", "datetime({datetime: n.z, microsecond: 5})").forEach { call ->
                val written = compiler.compile("MATCH (n:N) RETURN $call", emptyMap()).sql
                assertTrue("takes a microsecond from" !in written, "$name:\n$written")
            }
        }
    }
}
