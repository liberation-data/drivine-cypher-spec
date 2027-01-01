package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.spec.CypherSpec
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A part in a time zone by name is at the zone's offset where it ends up, not where it came from, as Neo4j reads it
 * (liberation-data/drivine-cypher-spec#255):
 * - The duration between a moment in a zone and a local value reads the local one in the zone, at the zone's own offset on its
 *   wall clock (`ZonedDateTime.of`), not the moment's: across a change of the clocks, the hours the change adds or takes are
 *   counted. Each gave the hours between the wall clocks, PT4H where Neo4j gives PT5H.
 * - A moment made of a zoned part on another date is at the part's zone's offset on that date, then moved to a zone given. Each
 *   gave the part's own offset, of the date it came from.
 * Each answer is Neo4j 2026.11.0's, its JVM holding IANA 2026e. Of kinds the statement knows, and of values read off their tags.
 */
class ZonedPartAtItsInstantTest {
    private fun SqliteStore.check(vararg cases: Pair<String, String>) {
        val wrong = cases.mapNotNull { (cypher, expected) -> run(cypher).takeIf { it != expected }?.let { "$cypher\n  gave     $it\n  expected $expected" } }
        assertEquals("", wrong.joinToString("\n"))
    }

    @Test
    fun `the spec's steps of a zoned part where it ends up give their rows on SQLite`() {
        val names = listOf(
            "A local value beside a moment in a zone, across a change of its clocks",
            "A moment made of a part in a zone, on another date",
            "A moment in a zone truncated or moved across a change of its clocks, more",
        )
        val cases = CypherSpec.load("temporal.yaml").cases.filter { it.name in names }
        assertEquals(names, cases.map { it.name })
        SqliteStore().use { store ->
            cases.flatMap { it.steps }.forEach { step ->
                assertEquals(step.rows!!.map { ObjectMapper().writeValueAsString(it) }, store.rows(step.cypher, emptyMap()), step.cypher)
            }
        }
    }

    @Test
    fun `the duration between a moment in a zone and a local value reads the local one in the zone`() {
        SqliteStore().use { store ->
            store.check(
                // openCypher TCK Temporal10 [8], across Stockholm's change of 2017-10-29, clocks back at 03:00.
                "RETURN [toString(duration.inSeconds(datetime({year: 2017, month: 10, day: 29, hour: 0, timezone: 'Europe/Stockholm'}), localdatetime({year: 2017, month: 10, day: 29, hour: 4}))), " +
                    "toString(duration.inSeconds(datetime({year: 2017, month: 10, day: 29, hour: 0, timezone: 'Europe/Stockholm'}), localtime({hour: 4}))), " +
                    "toString(duration.inSeconds(localdatetime({year: 2017, month: 10, day: 29, hour: 0 }), datetime({year: 2017, month: 10, day: 29, hour: 4, timezone: 'Europe/Stockholm'}))), " +
                    "toString(duration.inSeconds(localtime({hour: 0 }), datetime({year: 2017, month: 10, day: 29, hour: 4, timezone: 'Europe/Stockholm'}))), " +
                    "toString(duration.inSeconds(date({year: 2017, month: 10, day: 29}), datetime({year: 2017, month: 10, day: 29, hour: 4, timezone: 'Europe/Stockholm'}))), " +
                    "toString(duration.inSeconds(datetime({year: 2017, month: 10, day: 29, hour: 0, timezone: 'Europe/Stockholm'}), date({year: 2017, month: 10, day: 30})))]"
                    to "[[\"PT5H\",\"PT5H\",\"PT5H\",\"PT5H\",\"PT5H\",\"PT25H\"]]",
                // The whole duration and its days, of a local moment on either side.
                "WITH datetime('2017-10-28T12:00[Europe/Stockholm]') AS z RETURN [toString(duration.between(z, localdatetime('2017-10-29T12:00'))), toString(duration.inSeconds(z, localdatetime('2017-10-29T12:00'))), " +
                    "toString(duration.inDays(z, localdatetime('2017-10-29T11:30'))), toString(duration.between(localdatetime('2017-10-29T12:00'), z)), toString(duration.inDays(localdatetime('2017-10-29T12:00'), z))]"
                    to "[[\"P1D\",\"PT25H\",\"PT0S\",\"P-1D\",\"P-1D\"]]",
                // A date is its midnight in the zone.
                "RETURN [toString(duration.between(date('2017-10-28'), datetime('2017-10-29T04:00[Europe/Stockholm]'))), toString(duration.between(datetime('2017-10-28T00:00[Europe/Stockholm]'), date('2017-10-30'))), " +
                    "toString(duration.inDays(date('2017-10-28'), datetime('2017-10-29T00:00[Europe/Stockholm]'))), toString(duration.inMonths(date('2017-09-29'), datetime('2017-10-29T00:00[Europe/Stockholm]')))]"
                    to "[[\"P1DT5H\",\"P2D\",\"P1D\",\"P1M\"]]",
                // A local moment in the hour the zone repeats is at the earlier offset; one in the hour it skips is moved forward by the gap.
                "RETURN [toString(duration.between(datetime('2017-09-29T02:30+02:00[Europe/Stockholm]'), localdatetime('2017-10-29T02:30'))), toString(duration.inMonths(datetime('2017-09-29T03:30[Europe/Stockholm]'), localdatetime('2017-10-29T03:00'))), " +
                    "toString(duration.between(datetime('2017-10-29T02:30+01:00[Europe/Stockholm]'), localdatetime('2017-10-29T02:30'))), toString(duration.between(localdatetime('2017-10-29T02:30'), datetime('2017-10-29T02:30+01:00[Europe/Stockholm]')))]"
                    to "[[\"P1M\",\"PT0S\",\"PT-1H\",\"PT1H\"]]",
                "RETURN [toString(duration.between(datetime('2020-03-28T02:30[Europe/Stockholm]'), localdatetime('2020-03-29T02:30'))), toString(duration.inSeconds(datetime('2020-03-28T02:30[Europe/Stockholm]'), localdatetime('2020-03-29T02:30'))), " +
                    "toString(duration.between(localdatetime('2020-03-29T02:30'), datetime('2020-03-30T02:30[Europe/Stockholm]')))]"
                    to "[[\"P1D\",\"PT24H\",\"PT23H\"]]",
                // A local time of day is on the moment's date in its zone, and has no days.
                "RETURN [toString(duration.between(datetime('2017-10-29T00:00[Europe/Stockholm]'), localtime('04:00'))), toString(duration.between(datetime('2017-10-29T00:00[Europe/Stockholm]'), localtime('23:30'))), " +
                    "toString(duration.inDays(datetime('2017-10-29T00:00[Europe/Stockholm]'), localtime('23:30'))), toString(duration.inMonths(localtime('00:00'), datetime('2017-10-29T04:00[Europe/Stockholm]'))), " +
                    "toString(duration.between(localtime('23:30'), datetime('2017-10-29T00:00[Europe/Stockholm]')))]"
                    to "[[\"PT5H\",\"PT24H30M\",\"PT0S\",\"PT0S\",\"PT-24H-30M\"]]",
                // A local time of day the zone skips on the moment's date is moved forward by the gap.
                "RETURN [toString(duration.between(localtime('02:30'), datetime('2020-03-29T12:00[Europe/Stockholm]'))), toString(duration.between(datetime('2020-03-29T12:00[Europe/Stockholm]'), localdatetime('2020-03-29T02:30'))), " +
                    "toString(duration.inDays(date('2020-03-28'), datetime('2020-03-29T00:30[Europe/Stockholm]')))]"
                    to "[[\"PT8H30M\",\"PT-8H-30M\",\"P1D\"]]",
                // Beside a value with an offset alone, as before.
                "RETURN [toString(duration.inSeconds(datetime('2017-10-29T00:00[Europe/Stockholm]'), time('04:00+01:00'))), toString(duration.between(datetime('2017-10-29T00:00[Europe/Stockholm]'), datetime('2017-10-29T04:00+01:00'))), " +
                    "toString(duration.between(datetime('2017-10-29T00:00+02:00'), datetime('2017-10-29T04:00[Europe/Stockholm]')))]"
                    to "[[\"PT5H\",\"PT5H\",\"PT5H\"]]",
            )
        }
    }

    @Test
    fun `the duration between a moment in a zone and a local value of a kind the statement doesn't know`() {
        SqliteStore().use { store ->
            val expected = listOf("[\"PT5H\",\"PT-5H\",\"PT5H\"]", "[\"P1D\",\"P-1D\",\"PT25H\"]", "[\"PT5H\",\"PT-5H\",\"PT5H\"]").joinToString(", ", "[", "]")
            fun of(z: String, x: String) = "[toString(duration.between($z, $x)), toString(duration.between($x, $z)), toString(duration.inSeconds($z, $x))]"
            store.check(
                "UNWIND [localdatetime('2017-10-29T04:00'), date('2017-10-30'), localtime('04:00'), 1] AS x WITH x WHERE x <> 1 WITH datetime('2017-10-29T00:00[Europe/Stockholm]') AS z, x RETURN ${of("z", "x")}" to expected,
                "UNWIND [localdatetime('2017-10-29T04:00'), date('2017-10-30'), localtime('04:00'), 1] AS x UNWIND [datetime('2017-10-29T00:00[Europe/Stockholm]'), 1] AS z WITH z, x WHERE x <> 1 AND z <> 1 RETURN ${of("z", "x")}" to expected,
            )
            val z = "datetime('2017-10-29T00:00[Europe/Stockholm]')"
            store.run("CREATE (:Z {i: 1, z: $z, x: localdatetime('2017-10-29T04:00')}), (:Z {i: 2, z: $z, x: date('2017-10-30')}), (:Z {i: 3, z: $z, x: localtime('04:00')})")
            store.check("MATCH (n:Z) WITH n ORDER BY n.i RETURN ${of("n.z", "n.x")}" to expected)
            store.check(
                "CREATE (n:T {t: datetime('1984-10-11T12:00[Europe/Stockholm]'), l: localdatetime('2017-10-29T04:00')}) " +
                    "RETURN [toString(datetime({date: date('1984-03-28'), time: n.t, timezone: 'Pacific/Honolulu'})), toString(duration.inSeconds(datetime('2017-10-29T00:00[Europe/Stockholm]'), n.l))]"
                    to "[[\"1984-03-28T00:00:00-10:00[Pacific/Honolulu]\",\"PT5H\"]]",
            )
        }
    }

    @Test
    fun `a moment made of a zoned part on another date is at the zone's offset on that date`() {
        SqliteStore().use { store ->
            store.check(
                // openCypher TCK Temporal3 [10], a time from a moment in Stockholm on 11 October 1984 laid on 28 March 1984, after its change of the 25th.
                "WITH localdatetime({year: 1984, week: 10, dayOfWeek: 3, hour: 12, minute: 31, second: 14, millisecond: 645}) AS otherDate, datetime({year: 1984, month: 10, day: 11, hour: 12, timezone: 'Europe/Stockholm'}) AS otherTime " +
                    "RETURN [toString(datetime({date: otherDate, time: otherTime})), toString(datetime({date: otherDate, time: otherTime, timezone: '+05:00'})), toString(datetime({date: otherDate, time: otherTime, day: 28, second: 42})), " +
                    "toString(datetime({date: otherDate, time: otherTime, day: 28, second: 42, timezone: 'Pacific/Honolulu'}))]"
                    to "[[\"1984-03-07T12:00:00+01:00[Europe/Stockholm]\",\"1984-03-07T16:00:00+05:00\",\"1984-03-28T12:00:42+02:00[Europe/Stockholm]\",\"1984-03-28T00:00:42-10:00[Pacific/Honolulu]\"]]",
                "WITH date({year: 1984, month: 10, day: 11}) AS otherDate, datetime({year: 1984, month: 10, day: 11, hour: 12, timezone: 'Europe/Stockholm'}) AS otherTime " +
                    "RETURN [toString(datetime({date: otherDate, time: otherTime})), toString(datetime({date: otherDate, time: otherTime, timezone: '+05:00'})), toString(datetime({date: otherDate, time: otherTime, day: 28, second: 42})), " +
                    "toString(datetime({date: otherDate, time: otherTime, day: 28, second: 42, timezone: 'Pacific/Honolulu'}))]"
                    to "[[\"1984-10-11T12:00:00+01:00[Europe/Stockholm]\",\"1984-10-11T16:00:00+05:00\",\"1984-10-28T12:00:42+01:00[Europe/Stockholm]\",\"1984-10-28T01:00:42-10:00[Pacific/Honolulu]\"]]",
                // A `datetime` with its date laid over, moved to a zone or an offset; a time of day made of it keeps the offset of its own instant.
                "WITH datetime('1984-10-11T12:00[Europe/Stockholm]') AS t RETURN [toString(datetime({date: date('1984-03-28'), time: t})), toString(datetime({date: date('1984-03-28'), time: t, timezone: 'Pacific/Honolulu'})), " +
                    "toString(datetime({date: date('1984-03-28'), time: t, timezone: '+05:00'})), toString(datetime({datetime: t, day: 28, month: 3, timezone: 'Pacific/Honolulu'})), toString(datetime({datetime: t, day: 28, month: 3, timezone: '+05:00'})), " +
                    "toString(datetime({datetime: t, day: 28, month: 3})), toString(time(t)), toString(localtime(t)), toString(time({time: t})), toString(time({time: t, timezone: '+05:00'}))]"
                    to "[[\"1984-03-28T12:00:00+02:00[Europe/Stockholm]\",\"1984-03-28T00:00:00-10:00[Pacific/Honolulu]\",\"1984-03-28T15:00:00+05:00\",\"1984-03-28T00:00:00-10:00[Pacific/Honolulu]\"," +
                    "\"1984-03-28T15:00:00+05:00\",\"1984-03-28T12:00:00+02:00[Europe/Stockholm]\",\"12:00:00+01:00\",\"12:00:00\",\"12:00:00+01:00\",\"16:00:00+05:00\"]]",
                // On a date the zone skips or repeats the hour of: moved forward by the gap, or at the earlier offset, then moved.
                "RETURN [toString(datetime({date: date('2020-03-29'), time: datetime('2020-06-01T02:30[Europe/Stockholm]')})), toString(datetime({date: date('2020-10-25'), time: datetime('2020-01-15T02:30[Europe/Stockholm]')})), " +
                    "toString(datetime({date: date('2020-10-25'), time: datetime('2020-10-25T02:30+01:00[Europe/Stockholm]')})), toString(datetime({date: date('2020-10-25'), time: datetime('2020-06-01T02:30[Europe/Stockholm]'), timezone: 'UTC'})), " +
                    "toString(datetime({date: date('2020-03-29'), time: datetime('2020-06-01T02:30[Europe/Stockholm]'), timezone: 'UTC'}))]"
                    to "[[\"2020-03-29T03:30:00+02:00[Europe/Stockholm]\",\"2020-10-25T02:30:00+02:00[Europe/Stockholm]\",\"2020-10-25T02:30:00+02:00[Europe/Stockholm]\",\"2020-10-25T00:30:00Z[UTC]\",\"2020-03-29T01:30:00Z[UTC]\"]]",
                // With fields laid over a time on a date: the moment of the two first, its offset kept where it can be, its wall clock
                // moved forward where the zone skips it; a local time is given a zone after its fields are laid over.
                "RETURN [toString(datetime({date: date('2020-03-29'), time: datetime('2020-06-01T02:30[Europe/Stockholm]'), day: 30})), toString(datetime({date: date('2020-10-26'), time: datetime('2020-01-15T02:30[Europe/Stockholm]'), day: 25, timezone: 'UTC'})), " +
                    "toString(datetime({date: date('2020-10-26'), time: datetime('2020-01-15T03:30[Europe/Stockholm]'), day: 25, hour: 2})), toString(datetime({date: date('2020-10-24'), time: datetime('2020-01-15T02:30[Europe/Stockholm]'), day: 25})), " +
                    "toString(datetime({datetime: datetime('2020-03-29T12:00[Europe/Stockholm]'), hour: 2, minute: 30})), toString(datetime({date: date('2020-03-29'), time: localtime('02:30'), day: 30, timezone: 'Europe/Stockholm'})), " +
                    "toString(datetime({date: date('2020-10-26'), time: localtime('02:30'), day: 25, timezone: 'Europe/Stockholm'}))]"
                    to "[[\"2020-03-30T03:30:00+02:00[Europe/Stockholm]\",\"2020-10-25T01:30:00Z[UTC]\",\"2020-10-25T02:30:00+01:00[Europe/Stockholm]\",\"2020-10-25T02:30:00+02:00[Europe/Stockholm]\"," +
                    "\"2020-03-29T03:30:00+02:00[Europe/Stockholm]\",\"2020-03-30T02:30:00+02:00[Europe/Stockholm]\",\"2020-10-25T02:30:00+02:00[Europe/Stockholm]\"]]",
                "RETURN [toString(datetime({date: date('2020-10-25'), time: datetime('2020-10-25T03:30[Europe/Stockholm]'), hour: 2})), toString(datetime({date: datetime('2020-10-26T05:00[Europe/Stockholm]'), time: datetime('2020-01-15T02:30[Europe/Stockholm]'), day: 25})), " +
                    "toString(datetime({date: localdatetime('2020-10-26T05:00'), time: datetime('2020-01-15T02:30[Europe/Stockholm]'), day: 25}))]"
                    to "[[\"2020-10-25T02:30:00+01:00[Europe/Stockholm]\",\"2020-10-25T02:30:00+01:00[Europe/Stockholm]\",\"2020-10-25T02:30:00+01:00[Europe/Stockholm]\"]]",
                // A time on a date of fields, the earlier offset where the zone repeats the hour, its own fields laid over after, keeping the offset;
                // and a `datetime` laid over keeps its offset where it can.
                "RETURN [toString(datetime({year: 2020, month: 10, day: 25, time: datetime('2020-10-25T03:30[Europe/Stockholm]'), hour: 2})), toString(datetime({year: 2020, month: 3, day: 29, time: datetime('2020-06-01T02:30[Europe/Stockholm]'), minute: 45})), " +
                    "toString(datetime({year: 2020, month: 10, day: 25, time: datetime('2020-10-25T02:30+01:00[Europe/Stockholm]'), timezone: 'UTC'}))]"
                    to "[[\"2020-10-25T02:30:00+01:00[Europe/Stockholm]\",\"2020-03-29T03:45:00+02:00[Europe/Stockholm]\",\"2020-10-25T00:30:00Z[UTC]\"]]",
                // A `datetime` laid over keeps its offset where it can.
                "RETURN [toString(datetime({year: 2020, month: 10, day: 25, time: datetime('2020-10-25T02:30+01:00[Europe/Stockholm]')})), toString(datetime({datetime: datetime('2020-10-26T02:30[Europe/Stockholm]'), day: 25})), " +
                    "toString(datetime({datetime: datetime('2020-10-25T02:30+01:00[Europe/Stockholm]'), day: 25, timezone: 'UTC'})), toString(datetime({datetime: datetime('2020-10-26T02:30[Europe/Stockholm]'), day: 25, timezone: '+05:00'}))]"
                    to "[[\"2020-10-25T02:30:00+02:00[Europe/Stockholm]\",\"2020-10-25T02:30:00+01:00[Europe/Stockholm]\",\"2020-10-25T01:30:00Z[UTC]\",\"2020-10-25T06:30:00+05:00\"]]",
                // openCypher TCK Temporal3 [10], the date of a moment at an offset alone.
                "WITH datetime({year: 1984, month: 10, day: 11, hour: 12, timezone: '+01:00'}) AS otherDate, datetime({year: 1984, month: 10, day: 11, hour: 12, timezone: 'Europe/Stockholm'}) AS otherTime " +
                    "RETURN [toString(datetime({date: otherDate, time: otherTime})), toString(datetime({date: otherDate, time: otherTime, timezone: '+05:00'})), toString(datetime({date: otherDate, time: otherTime, day: 28, second: 42})), " +
                    "toString(datetime({date: otherDate, time: otherTime, day: 28, second: 42, timezone: 'Pacific/Honolulu'})), toString(datetime({date: otherDate, time: otherTime, month: 3, day: 28, timezone: 'Pacific/Honolulu'}))]"
                    to "[[\"1984-10-11T12:00:00+01:00[Europe/Stockholm]\",\"1984-10-11T16:00:00+05:00\",\"1984-10-28T12:00:42+01:00[Europe/Stockholm]\",\"1984-10-28T01:00:42-10:00[Pacific/Honolulu]\",\"1984-03-28T00:00:00-10:00[Pacific/Honolulu]\"]]",
                // The nanoseconds past the microsecond are kept.
                "WITH datetime('1984-10-11T12:00:00.123456789[Europe/Stockholm]') AS t RETURN [toString(datetime({date: date('1984-03-28'), time: t, timezone: '+05:00'})), " +
                    "toString(datetime({date: date('1984-03-28'), time: t, timezone: 'Pacific/Honolulu'})), toString(datetime({date: date('1984-03-28'), time: t})), " +
                    "toString(duration.inSeconds(datetime('2017-10-29T00:00:00.000000001[Europe/Stockholm]'), localdatetime('2017-10-29T04:00:00.000000002')))]"
                    to "[[\"1984-03-28T15:00:00.123456789+05:00\",\"1984-03-28T00:00:00.123456789-10:00[Pacific/Honolulu]\",\"1984-03-28T12:00:00.123456789+02:00[Europe/Stockholm]\",\"PT5H0.000000001S\"]]",
                // And of a `nanosecond` laid over, moved to an offset given: the moment resolved in the zone holds them too.
                "WITH datetime('1984-10-11T12:00[Europe/Stockholm]') AS t RETURN [toString(datetime({date: date('1984-03-28'), time: t, nanosecond: 123456789, timezone: '+05:00'})), " +
                    "toString(datetime({datetime: t, nanosecond: 5, timezone: '+05:00'})), toString(datetime({datetime: t, month: 3, day: 28, nanosecond: 123456789, timezone: '+05:00'})), " +
                    "toString(datetime({date: date('1984-03-28'), time: t, second: 7, nanosecond: 1, timezone: '+05:00'}))]"
                    to "[[\"1984-03-28T15:00:00.123456789+05:00\",\"1984-10-11T16:00:00.000000005+05:00\",\"1984-03-28T15:00:00.123456789+05:00\",\"1984-03-28T15:00:07.000000001+05:00\"]]",
                "UNWIND [datetime('1984-10-11T12:00[Europe/Stockholm]'), 1] AS t WITH t WHERE t <> 1 RETURN [toString(datetime({date: date('1984-03-28'), time: t, nanosecond: 123456789, timezone: '+05:00'}))]"
                    to "[[\"1984-03-28T15:00:00.123456789+05:00\"]]",
                "CREATE (n:N {t: datetime('1984-10-11T12:00[Europe/Stockholm]')}) RETURN [toString(datetime({date: date('1984-03-28'), time: n.t, nanosecond: 123456789, timezone: '+05:00'})), toString(datetime({datetime: n.t, nanosecond: 5, timezone: '+05:00'}))]"
                    to "[[\"1984-03-28T15:00:00.123456789+05:00\",\"1984-10-11T16:00:00.000000005+05:00\"]]",
                // Of a part of a kind the statement doesn't know.
                "UNWIND [datetime('1984-10-11T12:00[Europe/Stockholm]'), 1] AS t WITH t WHERE t <> 1 RETURN [toString(datetime({date: date('1984-03-28'), time: t, timezone: 'Pacific/Honolulu'})), " +
                    "toString(datetime({datetime: t, day: 28, month: 3, timezone: 'Pacific/Honolulu'})), toString(datetime({date: date('1984-03-28'), time: t}))]"
                    to "[[\"1984-03-28T00:00:00-10:00[Pacific/Honolulu]\",\"1984-03-28T00:00:00-10:00[Pacific/Honolulu]\",\"1984-03-28T12:00:00+02:00[Europe/Stockholm]\"]]",
            )
        }
    }

    @Test
    fun `a moment in a zone truncated or moved across a change of the clocks`() {
        SqliteStore().use { store ->
            store.check(
                "RETURN [toString(datetime.truncate('day', datetime('2017-10-29T12:00[Europe/Stockholm]'))), toString(datetime.truncate('week', datetime('2020-03-31T12:00[Europe/Stockholm]'))), " +
                    "toString(datetime.truncate('week', datetime('2020-03-29T12:00[Europe/Stockholm]'))), toString(datetime.truncate('month', datetime('2020-04-15T12:00[Europe/Stockholm]'))), " +
                    "toString(datetime.truncate('year', datetime('2020-06-15T12:00[Europe/Stockholm]'))), toString(datetime.truncate('day', datetime('2020-06-15T12:00[Europe/Stockholm]'), {month: 1})), " +
                    "toString(datetime.truncate('month', datetime('2020-04-15T12:00[Europe/Stockholm]'), {timezone: 'Europe/London'})), toString(datetime.truncate('day', datetime('2020-03-29T12:00[Europe/Stockholm]'), {hour: 2, minute: 30}))]"
                    to "[[\"2017-10-29T00:00:00+02:00[Europe/Stockholm]\",\"2020-03-30T00:00:00+02:00[Europe/Stockholm]\",\"2020-03-23T00:00:00+01:00[Europe/Stockholm]\",\"2020-04-01T00:00:00+02:00[Europe/Stockholm]\"," +
                    "\"2020-01-01T00:00:00+01:00[Europe/Stockholm]\",\"2020-01-15T00:00:00+01:00[Europe/Stockholm]\",\"2020-04-01T00:00:00+01:00[Europe/London]\",\"2020-03-29T03:30:00+02:00[Europe/Stockholm]\"]]",
                "RETURN [toString(datetime.truncate('day', localdatetime('2017-10-29T12:00'), {timezone: 'Europe/Stockholm'})), toString(datetime.truncate('hour', localdatetime('2020-03-29T02:30'), {timezone: 'Europe/Stockholm'})), " +
                    "toString(datetime.truncate('day', datetime('2020-06-15T12:00+02:00'), {timezone: 'Europe/Stockholm', month: 1})), toString(time.truncate('hour', datetime('2020-01-15T12:30[Europe/Stockholm]'))), " +
                    "toString(datetime.truncate('hour', datetime('2020-10-25T02:30+01:00[Europe/Stockholm]'), {timezone: 'Europe/London'}))]"
                    to "[[\"2017-10-29T00:00:00+02:00[Europe/Stockholm]\",\"2020-03-29T03:00:00+02:00[Europe/Stockholm]\",\"2020-01-15T00:00:00+01:00[Europe/Stockholm]\",\"12:00:00+01:00\",\"2020-10-25T02:00:00Z[Europe/London]\"]]",
                "RETURN [toString(datetime('2017-10-28T12:00[Europe/Stockholm]') + duration('P1DT1H')), toString(datetime('2017-10-28T12:00[Europe/Stockholm]') + duration('PT24H')), " +
                    "toString(datetime('2017-10-29T01:30[Europe/Stockholm]') + duration('PT1H')), toString(datetime('2017-10-29T01:30[Europe/Stockholm]') + duration('PT2H')), " +
                    "toString(datetime('2017-09-29T02:30[Europe/Stockholm]') + duration('P1M')), toString(datetime('2017-10-30T02:30[Europe/Stockholm]') - duration('P1D')), " +
                    "toString(datetime('2017-10-28T02:30[Europe/Stockholm]') + duration('P1DT1H')), toString(datetime('2020-03-28T02:30[Europe/Stockholm]') + duration({days: 1, hours: -1}))]"
                    to "[[\"2017-10-29T13:00:00+01:00[Europe/Stockholm]\",\"2017-10-29T11:00:00+01:00[Europe/Stockholm]\",\"2017-10-29T02:30:00+02:00[Europe/Stockholm]\",\"2017-10-29T02:30:00+01:00[Europe/Stockholm]\"," +
                    "\"2017-10-29T02:30:00+02:00[Europe/Stockholm]\",\"2017-10-29T02:30:00+01:00[Europe/Stockholm]\",\"2017-10-29T02:30:00+01:00[Europe/Stockholm]\",\"2020-03-29T01:30:00+01:00[Europe/Stockholm]\"]]",
                "UNWIND [datetime('2017-10-28T12:00[Europe/Stockholm]'), 1] AS z WITH z WHERE z <> 1 RETURN [toString(z + duration('P1DT1H')), toString(z + duration('PT24H')), toString(z - duration('P1M')), toString(z + duration({days: 0.5}))]"
                    to "[[\"2017-10-29T13:00:00+01:00[Europe/Stockholm]\",\"2017-10-29T11:00:00+01:00[Europe/Stockholm]\",\"2017-09-28T12:00:00+02:00[Europe/Stockholm]\",\"2017-10-29T00:00:00+02:00[Europe/Stockholm]\"]]",
            )
        }
    }
}
