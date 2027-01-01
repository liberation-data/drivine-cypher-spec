package org.drivine.cypher

import org.drivine.cypher.sql.FailCode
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
    fun `a field of a map of fields alone read past its range, or a day past its month's or year's last, fails by name with Neo4j's code, on SQLite`() {
        // Neo4j 2026.11.0 fails each with 22007>22N11, where Postgres and Oracle read an hour of 24 as midnight, a second of 60 as
        // the next minute or null, and failed a day of 32 with their own error (#885).
        SqliteStore().use { store ->
            store.run("CREATE (:N {n: 1, tz: '+01:00', z: datetime('2021-04-15T10:11:12+02:00'), l: localdatetime('2021-04-15T10:11:12')})")
            mapOf(
                "localtime({hour: 23 + n.n})" to "localtime() takes an hour from 0 to 23, not 24",
                "localtime({hour: -n.n})" to "localtime() takes an hour from 0 to 23, not -1",
                "time({hour: 1, minute: 59 + n.n, timezone: '+01:00'})" to "time() takes a minute from 0 to 59, not 60",
                "localdatetime({year: 2021, month: 4, day: 15, hour: 1, minute: 0, second: 59 + n.n})" to "localdatetime() takes a second from 0 to 59, not 60",
                "datetime({year: 2021, month: 12 + n.n, day: 1})" to "datetime() takes a month from 1 to 12, not 13",
                "date({year: 2021, month: 4, day: 31 + n.n})" to "date() takes a day from 1 to 31, not 32",
                "date({year: 2021, month: 4, day: 30 + n.n})" to "A date's day is past the last of its month, as Neo4j fails it: 31",
                "date({year: 2020 + n.n, month: 2, day: 29})" to "A date's day is past the last of its month, as Neo4j fails it: 29",
                "localdatetime({year: 2021, month: 5 + n.n, day: 31, hour: 10})" to "A date's day is past the last of its month, as Neo4j fails it: 31",
                "date({year: 2021, week: 53 + n.n, dayOfWeek: 1})" to "date() takes a week from 1 to 53, not 54",
                "date({year: 2021, week: 1, dayOfWeek: -n.n})" to "date() takes a day of the week from 1 to 7, not -1",
                "date({year: 2021, ordinalDay: 366 + n.n})" to "date() takes an ordinal day from 1 to 366, not 367",
                "date({year: 2021, ordinalDay: 365 + n.n})" to "A date's ordinal day is past the last of its year, as Neo4j fails it: 366",
                "datetime({year: 2020 + n.n, ordinalDay: 366, hour: 10})" to "A date's ordinal day is past the last of its year, as Neo4j fails it: 366",
                "date({year: 2021, quarter: 4 + n.n, dayOfQuarter: 1})" to "date() takes a quarter from 1 to 4, not 5",
                "date({year: 2021, quarter: 1, dayOfQuarter: 92 + n.n})" to "date() takes a day of the quarter from 1 to 92, not 93",
                "date({date: date('2021-04-15'), day: 30 + n.n})" to "A date's day is past the last of its month, as Neo4j fails it: 31",
                "date({year: 1899 + n.n, month: 2, day: 29})" to "A date's day is past the last of its month, as Neo4j fails it: 29",
                "date({year: 2100, month: 1 + n.n, day: 29})" to "A date's day is past the last of its month, as Neo4j fails it: 29",
                "date({year: -101 + n.n, month: 2, day: 29})" to "A date's day is past the last of its month, as Neo4j fails it: 29",
                "date({year: 1899 + n.n, ordinalDay: 366})" to "A date's ordinal day is past the last of its year, as Neo4j fails it: 366",
                // Beside a zone written or read from the row, and a calendar's fields beside a time's, each field is tested so too.
                "time({hour: 23 + n.n, timezone: n.tz})" to "time() takes an hour from 0 to 23, not 24",
                "datetime({year: 2021, month: 4, day: 30 + n.n, hour: 10, timezone: n.tz})" to "A date's day is past the last of its month, as Neo4j fails it: 31",
                "datetime({year: 2021, week: 53 + n.n, dayOfWeek: 1, hour: 10, timezone: '+01:00'})" to "datetime() takes a week from 1 to 53, not 54",
                "localdatetime({year: 2021, week: 10, dayOfWeek: 1, hour: 23 + n.n})" to "localdatetime() takes an hour from 0 to 23, not 24",
                "localdatetime({year: 2021, quarter: 1, dayOfQuarter: 1, hour: 10, minute: 59 + n.n})" to "localdatetime() takes a minute from 0 to 59, not 60",
                // Laid over a moment, or cut from one, with or without a zone given.
                "datetime({datetime: n.z, day: 30 + n.n, timezone: '+05:00'})" to "A date's day is past the last of its month, as Neo4j fails it: 31",
                "localdatetime({datetime: n.l, day: 30 + n.n})" to "A date's day is past the last of its month, as Neo4j fails it: 31",
                "datetime.truncate('month', n.z, {day: 30 + n.n, timezone: '+01:00'})" to "A date's day is past the last of its month, as Neo4j fails it: 31",
            ).forEach { (made, named) ->
                val failure = runCatching { store.rows("MATCH (n:N) RETURN $made") }.exceptionOrNull()
                assertContains(failure?.message.orEmpty(), "${FailCode.TEMPORAL_FIELD_RANGE.code}|$named", message = made)
            }
            // A field given by a parameter fails so too.
            val given = runCatching { store.rows("RETURN localtime({hour: \$h})", mapOf("h" to 24)) }.exceptionOrNull()
            assertContains(given?.message.orEmpty(), "localtime() takes an hour from 0 to 23, not 24")
            // A statement that writes such a value, by SET, CREATE or MERGE, fails with the code and writes nothing.
            listOf(
                "MATCH (n:N) SET n.w = date({year: 2021, month: 4, day: 30 + n.n})",
                "MATCH (n:N) SET n.w = date.truncate('month', date(n.z), {day: 30 + n.n})",
                "MATCH (n:N) CREATE (:W {t: localtime({hour: 23 + n.n})})",
                "MATCH (n:N) CREATE (:W {t: datetime({year: 2021, ordinalDay: 365 + n.n})})",
                "MATCH (n:N) MERGE (:W {t: date({year: 2021, month: 1 + n.n, day: 29})})",
            ).forEach { cypher ->
                val failure = runCatching { store.rows(cypher) }.exceptionOrNull()
                assertContains(failure?.message.orEmpty(), "${FailCode.TEMPORAL_FIELD_RANGE.code}|", message = cypher)
            }
            assertEquals(listOf("null"), store.rows("MATCH (n:N) RETURN n.w"))
            assertEquals(listOf("0"), store.rows("MATCH (w:W) RETURN count(w)"))
            // In range, and a day its month has, the value is as before: a week past a 52-week year's and a day of the quarter past
            // a short quarter's are carried into the next, as Neo4j carries them.
            mapOf(
                "localtime({hour: 22 + n.n, minute: 59, second: 59})" to "23:59:59",
                "date({year: 2020 + n.n - 1, month: 2, day: 29})" to "2020-02-29",
                "date({year: 2021, month: 3 + n.n, day: 30})" to "2021-04-30",
                "date({year: 2021, week: 52 + n.n, dayOfWeek: 1})" to "2022-01-03",
                "date({year: 2019 + n.n, ordinalDay: 366})" to "2020-12-31",
                "date({year: 2021, quarter: 1, dayOfQuarter: 91 + n.n})" to "2021-04-02",
                "date({year: 1999 + n.n, month: 2, day: 29})" to "2000-02-29",
                "date({year: 2023 + n.n, ordinalDay: 366})" to "2024-12-31",
                "date({year: 2019 + n.n, week: 53, dayOfWeek: 7})" to "2021-01-03",
                "date({year: -401 + n.n, month: 2, day: 29})" to "-0400-02-29",
                "date({year: 2021, month: n.none, day: 31})" to "2021-01-31",
                "localtime({hour: n.none, minute: n.none})" to "00:00:00",
            ).forEach { (made, value) -> assertEquals(listOf("\"$value\""), store.rows("MATCH (n:N) RETURN toString($made) AS t"), made) }
        }
    }

    @Test
    fun `a field past its range beside a time zone by name fails by name with Neo4j's code, on SQLite`() {
        // SQLite holds a moment in a zone by name (#255): a map of fields in one, a moment in one the fields are laid over or
        // that is cut short, and one moved into one each resolve the wall clock in the zone, after each field is tested, so a
        // field past its range fails as it does beside an offset, with 22007>22N11, as Neo4j fails it (#885).
        SqliteStore().use { store ->
            store.run("CREATE (:N {n: 1, z: datetime('2021-04-15T10:11:12+02:00'), zz: datetime('2021-04-15T10:11:12[Europe/Berlin]')})")
            mapOf(
                "datetime({year: 2021, month: 4, day: 30 + n.n, hour: 10, timezone: 'Europe/Berlin'})" to "A date's day is past the last of its month, as Neo4j fails it: 31",
                "datetime({year: 2021, month: 4, day: 15, hour: 23 + n.n, timezone: 'Europe/Berlin'})" to "datetime() takes an hour from 0 to 23, not 24",
                "datetime({year: 2021, month: 12 + n.n, day: 1, timezone: 'Europe/Berlin'})" to "datetime() takes a month from 1 to 12, not 13",
                "datetime({year: 2021, ordinalDay: 365 + n.n, timezone: 'Europe/Berlin'})" to "A date's ordinal day is past the last of its year, as Neo4j fails it: 366",
                "datetime({datetime: n.zz, day: 30 + n.n})" to "A date's day is past the last of its month, as Neo4j fails it: 31",
                "datetime({datetime: n.zz, hour: 23 + n.n})" to "datetime() takes an hour from 0 to 23, not 24",
                "datetime({datetime: n.z, day: 30 + n.n, timezone: 'Europe/Berlin'})" to "A date's day is past the last of its month, as Neo4j fails it: 31",
                "datetime({date: n.zz, time: n.zz, day: 30 + n.n})" to "A date's day is past the last of its month, as Neo4j fails it: 31",
                "datetime.truncate('month', n.zz, {day: 30 + n.n})" to "A date's day is past the last of its month, as Neo4j fails it: 31",
            ).forEach { (made, named) ->
                val failure = runCatching { store.rows("MATCH (n:N) RETURN $made") }.exceptionOrNull()
                assertContains(failure?.message.orEmpty(), "${FailCode.TEMPORAL_FIELD_RANGE.code}|$named", message = made)
            }
            // In range, the value is made in the zone as before.
            mapOf(
                "datetime({year: 2021, month: 4, day: 29 + n.n, hour: 10, timezone: 'Europe/Berlin'})" to "2021-04-30T10:00:00+02:00[Europe/Berlin]",
                "datetime({datetime: n.zz, day: 29 + n.n})" to "2021-04-30T10:11:12+02:00[Europe/Berlin]",
            ).forEach { (made, value) -> assertEquals(listOf("\"$value\""), store.rows("MATCH (n:N) RETURN toString($made) AS t"), made) }
        }
    }

    @Test
    fun `a field of a map of fields alone written past its range is refused as the statement compiles`() {
        val compiler = PostgresCypherCompiler("g")
        mapOf(
            "localtime({hour: 24})" to "localtime() takes an hour from 0 to 23, not 24.",
            "localtime({hour: -1})" to "localtime() takes an hour from 0 to 23, not -1.",
            "time({hour: 1, minute: 0, second: 60, timezone: '+01:00'})" to "time() takes a second from 0 to 59, not 60.",
            "datetime({year: 2021, month: 4, day: 15, hour: 24})" to "datetime() takes an hour from 0 to 23, not 24.",
            "date({year: 2021, month: 13, day: 1})" to "date() takes a month from 1 to 12, not 13.",
            "date({year: 2021, month: 4, day: 32})" to "date() takes a day from 1 to 31, not 32.",
            // Beside a year read, a calendar's field written is tested for its range alone.
            "date({year: n.y, ordinalDay: 367})" to "date() takes an ordinal day from 1 to 366, not 367.",
        ).forEach { (made, refused) ->
            val failure = runCatching { compiler.compile("MATCH (n:N) RETURN $made", emptyMap()) }.exceptionOrNull()
            assertEquals(refused, failure?.message, made)
        }
        // Each field's least and greatest, and the days a leap year has, Neo4j makes: none is refused. 1900 and 2100 are no leap
        // years, -100 neither (the proleptic calendar's), and 2000, 2024, 0 and -400 are.
        listOf(
            "localtime({hour: 0, minute: 0, second: 0})", "localtime({hour: 23, minute: 59, second: 59, nanosecond: 999999999})",
            "date({year: 2021, month: 1, day: 1})", "date({year: 2021, month: 12, day: 31})", "date({year: 2000, month: 2, day: 29})",
            "date({year: 2024, month: 2, day: 29})", "date({year: 0, month: 2, day: 29})", "date({year: -400, month: 2, day: 29})",
            "date({year: 2020, week: 53, dayOfWeek: 7})", "date({year: 2021, week: 53, dayOfWeek: 1})", "date({year: 2000, ordinalDay: 366})",
            "date({year: 2021, quarter: 1, dayOfQuarter: 92})", "date({year: 2021, month: null, day: 31})", "date({year: null, month: 2, day: 29})",
            "date({year: n.y, month: 2, day: 31})", "date({date: n.d, month: 2, day: 30})",
        ).forEach { made -> compiler.compile("MATCH (n:N) RETURN $made", emptyMap()) }
        listOf(1900, 2100, -100).forEach { year ->
            val failure = runCatching { compiler.compile("RETURN date({year: $year, month: 2, day: 29})", emptyMap()) }.exceptionOrNull()
            assertEquals("date() takes a day from 1 to 28 in $year-02, not 29.", failure?.message, "$year")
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
            val alone = compiler.compile("MATCH (n:N) RETURN localtime({hour: n.h})", emptyMap()).sql
            assertContains(alone, "'${FailCode.TEMPORAL_FIELD_RANGE.code}|localtime() takes an hour from 0 to 23, not", message = "$name:\n$alone")
            val day = compiler.compile("MATCH (n:N) RETURN date({year: 2021, month: 4, day: n.d})", emptyMap()).sql
            // The quote is written twice in the SQL's text literal.
            assertContains(day, "'${FailCode.TEMPORAL_FIELD_RANGE.code}|A date''s day is past the last of its month", message = "$name:\n$day")
            listOf("datetime.truncate('day', n.z, {microsecond: 5})", "datetime({datetime: n.z, microsecond: 5})").forEach { call ->
                val written = compiler.compile("MATCH (n:N) RETURN $call", emptyMap()).sql
                assertTrue("takes a microsecond from" !in written, "$name:\n$written")
            }
        }
    }
}
