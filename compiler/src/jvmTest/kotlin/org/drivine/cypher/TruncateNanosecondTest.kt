package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals

/**
 * drivine-cypher-spec#730: a truncation's map may give a `nanosecond`, as Neo4j lays it over the value cut short
 * (`TemporalValue.updateFieldMapWithConflictingSubseconds`): added to the millisecond kept by a cut to the millisecond, or to
 * the microsecond kept by a cut to the microsecond, else the whole fraction. The SQL stores refused it. Each statement runs on
 * SQLite in memory and gives the text Neo4j gives; the stores' own steps are the spec's, in `temporal.yaml`.
 */
class TruncateNanosecondTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    /** The first value of the one row [cypher] gives on SQLite, as JSON text. */
    private fun value(cypher: String): String = SqliteStore().use { store -> store.rows(cypher, emptyMap()).single() }

    @Test
    fun `each truncation of the TCK with a nanosecond gives the text Neo4j gives`() {
        // Temporal9 [2] to [5]: the function, its unit and value, and the text Neo4j gives.
        listOf(
            Triple("datetime", "'day', date({year: 1984, month: 10, day: 11})", "1984-10-11T00:00:00.000000002Z"),
            Triple("datetime", "'day', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "1984-10-11T00:00:00.000000002+01:00"),
            Triple("datetime", "'day', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "1984-10-11T00:00:00.000000002Z"),
            Triple("datetime", "'hour', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '-01:00'})", "1984-10-11T12:00:00.000000002-01:00"),
            Triple("datetime", "'hour', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "1984-10-11T12:00:00.000000002Z"),
            Triple("datetime", "'minute', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '-01:00'})", "1984-10-11T12:31:00.000000002-01:00"),
            Triple("datetime", "'minute', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "1984-10-11T12:31:00.000000002Z"),
            Triple("datetime", "'second', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "1984-10-11T12:31:14.000000002+01:00"),
            Triple("datetime", "'second', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "1984-10-11T12:31:14.000000002Z"),
            Triple("datetime", "'millisecond', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "1984-10-11T12:31:14.645000002+01:00"),
            Triple("datetime", "'millisecond', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "1984-10-11T12:31:14.645000002Z"),
            Triple("datetime", "'microsecond', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "1984-10-11T12:31:14.645876002+01:00"),
            Triple("datetime", "'microsecond', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "1984-10-11T12:31:14.645876002Z"),
            Triple("localdatetime", "'day', date({year: 1984, month: 10, day: 11})", "1984-10-11T00:00:00.000000002"),
            Triple("localdatetime", "'day', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "1984-10-11T00:00:00.000000002"),
            Triple("localdatetime", "'day', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "1984-10-11T00:00:00.000000002"),
            Triple("localdatetime", "'hour', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "1984-10-11T12:00:00.000000002"),
            Triple("localdatetime", "'hour', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "1984-10-11T12:00:00.000000002"),
            Triple("localdatetime", "'minute', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "1984-10-11T12:31:00.000000002"),
            Triple("localdatetime", "'minute', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "1984-10-11T12:31:00.000000002"),
            Triple("localdatetime", "'second', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "1984-10-11T12:31:14.000000002"),
            Triple("localdatetime", "'second', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "1984-10-11T12:31:14.000000002"),
            Triple("localdatetime", "'millisecond', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "1984-10-11T12:31:14.645000002"),
            Triple("localdatetime", "'millisecond', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "1984-10-11T12:31:14.645000002"),
            Triple("localdatetime", "'microsecond', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "1984-10-11T12:31:14.645876002"),
            Triple("localdatetime", "'microsecond', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "1984-10-11T12:31:14.645876002"),
            Triple("localtime", "'day', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "00:00:00.000000002"),
            Triple("localtime", "'day', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "00:00:00.000000002"),
            Triple("localtime", "'hour', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "12:00:00.000000002"),
            Triple("localtime", "'hour', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:00:00.000000002"),
            Triple("localtime", "'hour', localtime({hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:00:00.000000002"),
            Triple("localtime", "'hour', time({hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "12:00:00.000000002"),
            Triple("localtime", "'minute', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "12:31:00.000000002"),
            Triple("localtime", "'minute', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:31:00.000000002"),
            Triple("localtime", "'minute', localtime({hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:31:00.000000002"),
            Triple("localtime", "'minute', time({hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "12:31:00.000000002"),
            Triple("localtime", "'second', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "12:31:14.000000002"),
            Triple("localtime", "'second', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:31:14.000000002"),
            Triple("localtime", "'second', localtime({hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:31:14.000000002"),
            Triple("localtime", "'second', time({hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "12:31:14.000000002"),
            Triple("localtime", "'millisecond', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "12:31:14.645000002"),
            Triple("localtime", "'millisecond', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:31:14.645000002"),
            Triple("localtime", "'millisecond', localtime({hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:31:14.645000002"),
            Triple("localtime", "'millisecond', time({hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "12:31:14.645000002"),
            Triple("localtime", "'microsecond', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "12:31:14.645876002"),
            Triple("localtime", "'microsecond', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:31:14.645876002"),
            Triple("localtime", "'microsecond', localtime({hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:31:14.645876002"),
            Triple("localtime", "'microsecond', time({hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "12:31:14.645876002"),
            Triple("time", "'day', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "00:00:00.000000002+01:00"),
            Triple("time", "'day', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "00:00:00.000000002Z"),
            Triple("time", "'hour', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '-01:00'})", "12:00:00.000000002-01:00"),
            Triple("time", "'hour', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:00:00.000000002Z"),
            Triple("time", "'hour', localtime({hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:00:00.000000002Z"),
            Triple("time", "'hour', time({hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '-01:00'})", "12:00:00.000000002-01:00"),
            Triple("time", "'minute', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '-01:00'})", "12:31:00.000000002-01:00"),
            Triple("time", "'minute', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:31:00.000000002Z"),
            Triple("time", "'minute', localtime({hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:31:00.000000002Z"),
            Triple("time", "'minute', time({hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '-01:00'})", "12:31:00.000000002-01:00"),
            Triple("time", "'second', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "12:31:14.000000002+01:00"),
            Triple("time", "'second', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:31:14.000000002Z"),
            Triple("time", "'second', localtime({hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:31:14.000000002Z"),
            Triple("time", "'second', time({hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "12:31:14.000000002+01:00"),
            Triple("time", "'millisecond', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "12:31:14.645000002+01:00"),
            Triple("time", "'millisecond', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:31:14.645000002Z"),
            Triple("time", "'millisecond', localtime({hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:31:14.645000002Z"),
            Triple("time", "'millisecond', time({hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "12:31:14.645000002+01:00"),
            Triple("time", "'microsecond', datetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "12:31:14.645876002+01:00"),
            Triple("time", "'microsecond', localdatetime({year: 1984, month: 10, day: 11, hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:31:14.645876002Z"),
            Triple("time", "'microsecond', localtime({hour: 12, minute: 31, second: 14, nanosecond: 645876123})", "12:31:14.645876002Z"),
            Triple("time", "'microsecond', time({hour: 12, minute: 31, second: 14, nanosecond: 645876123, timezone: '+01:00'})", "12:31:14.645876002+01:00"),
        ).forEach { (function, arguments, text) ->
            assertEquals("\"$text\"", value("RETURN toString($function.truncate($arguments, {nanosecond: 2}))"), "$function.truncate($arguments)")
        }
    }

    @Test
    fun `a nanosecond beside a millisecond or a microsecond is laid as Neo4j lays it`() {
        val t = "localdatetime('1984-10-11T12:31:14.645876123')"
        mapOf(
            // A cut to the millisecond keeps it, and adds the microsecond and the nanosecond given.
            "'millisecond', $t, {microsecond: 7, nanosecond: 3}" to "1984-10-11T12:31:14.645007003",
            // A millisecond given there makes the whole fraction, the microsecond and the nanosecond left out.
            "'millisecond', $t, {millisecond: 7, nanosecond: 3}" to "1984-10-11T12:31:14.007",
            "'millisecond', $t, {millisecond: 7, microsecond: 8, nanosecond: 3}" to "1984-10-11T12:31:14.007",
            // A cut to the microsecond keeps it, and adds the nanosecond; a millisecond or a microsecond given makes the whole fraction.
            "'microsecond', $t, {nanosecond: 999}" to "1984-10-11T12:31:14.645876999",
            "'millisecond', $t, {nanosecond: 999}" to "1984-10-11T12:31:14.645000999",
            "'microsecond', $t, {microsecond: 5, nanosecond: 3}" to "1984-10-11T12:31:14.000005",
            "'microsecond', $t, {millisecond: 5, nanosecond: 3}" to "1984-10-11T12:31:14.005",
            // Cut to a second or more, the fields given are the whole fraction.
            "'second', $t, {millisecond: 1, microsecond: 2, nanosecond: 3}" to "1984-10-11T12:31:14.001002003",
            "'second', $t, {millisecond: 1, nanosecond: 999999}" to "1984-10-11T12:31:14.001999999",
            "'hour', $t, {nanosecond: 999999999}" to "1984-10-11T12:00:00.999999999",
            "'hour', $t, {nanosecond: 5000}" to "1984-10-11T12:00:00.000005",
            // Each unit past the day cuts the date, and the nanosecond is the whole fraction there too.
            "'millennium', $t, {nanosecond: 2}" to "1000-01-01T00:00:00.000000002",
            "'quarter', $t, {nanosecond: 2}" to "1984-10-01T00:00:00.000000002",
            "'week', $t, {nanosecond: 2}" to "1984-10-08T00:00:00.000000002",
            // Null is the least, and the value's own field beside it.
            "'second', $t, {nanosecond: null}" to "1984-10-11T12:31:14",
            "'day', $t, {hour: 3, nanosecond: 2}" to "1984-10-11T03:00:00.000000002",
        ).forEach { (arguments, text) -> assertEquals("\"$text\"", value("RETURN toString(localdatetime.truncate($arguments))"), arguments) }
    }

    @Test
    fun `a nanosecond an expression gives, a zoned value and a value read from the store keep it`() {
        assertEquals("\"12:31:14.000000007\"", value("WITH 7 AS n RETURN toString(localtime.truncate('second', localtime('12:31:14.6'), {nanosecond: n}))"))
        assertEquals("\"1984-10-11T00:00:00.000000002+05:00\"", value("RETURN toString(datetime.truncate('day', datetime('1984-10-11T12:31:14+01:00'), {timezone: '+05:00', nanosecond: 2}))"))
        val created = SqliteStore().use { store ->
            store.rows("CREATE (n:T {t: time.truncate('second', time('12:31:14.6+01:00'), {nanosecond: 2})}) RETURN toString(n.t)", emptyMap()).single() to
                store.rows("MATCH (n:T) RETURN [toString(n.t), n.t.nanosecond, n.t > time('12:31:14.000000001+01:00')]", emptyMap()).single()
        }
        assertEquals("\"12:31:14.000000002+01:00\"" to "[\"12:31:14.000000002+01:00\",2,true]", created)
    }

    @Test
    fun `a nanosecond past its range fails, and one beside a day of the week is refused`() {
        mapOf(
            "'microsecond', localtime('12:31:14'), {nanosecond: 1000}" to "localtime.truncate() takes a nanosecond from 0 to 999 beside a microsecond, not 1000.",
            "'second', localtime('12:31:14'), {microsecond: 1, nanosecond: 1000}" to "localtime.truncate() takes a nanosecond from 0 to 999 beside a microsecond, not 1000.",
            // A cut to the millisecond hands Neo4j's `validNano` a microsecond, given or not, so its nanosecond runs to 999 too.
            "'millisecond', localtime('12:31:14'), {nanosecond: 1000}" to "localtime.truncate() takes a nanosecond from 0 to 999 in a cut to the millisecond, not 1000.",
            "'millisecond', localtime('12:31:14'), {millisecond: 1, nanosecond: 1000}" to "localtime.truncate() takes a nanosecond from 0 to 999 in a cut to the millisecond, not 1000.",
            "'second', localtime('12:31:14'), {millisecond: 1, nanosecond: 1000000}" to "localtime.truncate() takes a nanosecond from 0 to 999999 beside a millisecond, not 1000000.",
            "'second', localtime('12:31:14'), {nanosecond: 1000000000}" to "localtime.truncate() takes a nanosecond from 0 to 999999999, not 1000000000.",
            "'second', localtime('12:31:14'), {nanosecond: -1}" to "localtime.truncate() takes a nanosecond from 0 to 999999999, not -1.",
        ).forEach { (arguments, message) ->
            compilers.forEach { compiler ->
                assertEquals(message, assertThrows<CompilerException> { compiler.compile("RETURN localtime.truncate($arguments)") }.message, arguments)
            }
        }
        compilers.forEach { compiler ->
            val refused = assertThrows<CompilerException> { compiler.compile("RETURN date.truncate('week', localdatetime('1984-10-11T12:31:14'), {dayOfWeek: 2, nanosecond: 2})") }
            assertEquals("date.truncate() takes no field nanosecond.", refused.message)
            val beside = assertThrows<CompilerException> { compiler.compile("RETURN localdatetime.truncate('week', localdatetime('1984-10-11T12:31:14'), {dayOfWeek: 2, nanosecond: 2})") }
            assertEquals("localdatetime.truncate() of a map with nanosecond and dayOfWeek is Cypher, and is not compiled to SQL yet.", beside.message)
        }
    }
}
