package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Between two datetimes, the months and days are counted on the first one's wall clock, as Neo4j counts them, not between
 * the two moments at UTC (drivine-cypher-spec#876); and where one is a time of day, it has no days (#894); and the months to an earlier time of day at a month's end are counted to the day before (#897): the spec's steps, on SQLite in memory, written in the statement and
 * read from the store. The other stores run them as the spec's.
 */
class ZonedMonthsBetweenTest {
    private val cases = CypherSpec.load("temporal.yaml").cases.filter {
        it.name in setOf(
            "Months between two datetimes, on the first one's clock", "The duration between a time of day and a value with a date, in hours alone",
            "Months to an earlier time of day at a month's end",
        )
    }.also { assertEquals(3, it.size) }

    @Test
    fun `the months between two datetimes are counted on the first one's clock, and a time of day's duration has no days, on SQLite`() {
        val checked = cases.sumOf { case -> SqliteStore().use { store ->
            case.steps.filter { it.runsOn("sqlite") }.onEach { step ->
                val rows = store.rows(step.cypher, step.parameters)
                if (step.rows != null) assertEquals(step.rows.map { ObjectMapper().writeValueAsString(it) }, rows, step.cypher)
            }.size
        } }
        assertEquals(22, checked)
    }

    /**
     * Beyond the spec's steps, each expectation java.time's own answer, as Neo4j works it out (months by `until(MONTHS)` on the
     * first value, then days by `until(DAYS)`, then the time; of a time of day `OffsetTime.until(NANOS)` alone): a nanosecond
     * past the microsecond read on the first one's clock, either way, before year 1 and near the end of the range,
     * the first one's clock a day off UTC's across the start of year 1 and of 1600,
     * backward, two times of day more than a day apart, and stored values whose kinds the statement doesn't know, of which a
     * datetime beside a localdatetime is read on the two wall clocks, not moved.
     */
    @Test
    fun `nanoseconds past the microsecond, the range's ends, backward, and stored values of mixed kinds, as java time gives them`() {
        fun row(from: String, to: String) = "RETURN [toString(duration.between($from, $to)), toString(duration.inMonths($from, $to)), toString(duration.inDays($from, $to))]"
        val known = listOf(
            row("datetime('2024-04-01T00:00:00.000000500+02:00')", "datetime('2024-05-01T00:00:00.000000900+02:00')") to """["P1MT0.0000004S","P1M","P30D"]""",
            row("datetime('2024-04-01T00:00:00.000000500+02:00')", "datetime('2024-05-01T00:00:00.000000100+02:00')") to """["P29DT23H59M59.9999996S","PT0S","P29D"]""",
            row("datetime('2024-05-01T00:00:00.000000900+02:00')", "datetime('2024-04-01T00:00:00.000000500+02:00')") to """["P-1MT-0.0000004S","P-1M","P-30D"]""",
            row("datetime('2024-05-01T00:00:00.000000100+02:00')", "datetime('2024-04-01T00:00:00.000000500+02:00')") to """["P-29DT-23H-59M-59.9999996S","PT0S","P-29D"]""",
            row("datetime('2024-05-01T00:00:00+02:00')", "datetime('2024-04-01T00:00:00+02:00')") to """["P-1M","P-1M","P-30D"]""",
            row("datetime('-0001-04-01T00:00:00+02:00')", "datetime('-0001-05-01T00:00:00+02:00')") to """["P1M","P1M","P30D"]""",
            row("datetime('-0001-05-01T00:00:00+02:00')", "datetime('-0001-04-01T00:00:00+02:00')") to """["P-1M","P-1M","P-30D"]""",
            row("datetime('+999999999-11-01T00:00:00+02:00')", "datetime('+999999999-12-01T00:00:00+02:00')") to """["P1M","P1M","P30D"]""",
            row("datetime('0001-01-01T00:30:00+02:00')", "datetime('0001-03-01T00:00:00Z')") to """["P2MT1H30M","P2M","P59D"]""",
            row("datetime('1599-11-30T23:30:00-12:00')", "datetime('1600-01-30T23:30:00-12:00')") to """["P2M","P2M","P61D"]""",
            // Of two times of day the time alone: Neo4j counts no months or days between them, and fails inMonths and inDays (#877).
            "RETURN [toString(duration.between(time('00:00:00+14:00'), time('23:59:00-12:00'))), toString(duration.inSeconds(time('00:00:00+14:00'), time('23:59:00-12:00')))]" to """["PT49H59M","PT49H59M"]""",
            "RETURN [toString(duration.between(time('23:59:00-12:00'), time('00:00:00+14:00'))), toString(duration.inSeconds(time('23:59:00-12:00'), time('00:00:00+14:00')))]" to """["PT-49H-59M","PT-49H-59M"]""",
            *ofTheLastYear.map { (from, to, expected) -> row(from, to) to expected }.toTypedArray(),
        )
        SqliteStore().use { store ->
            for ((cypher, expected) in known) assertEquals(listOf(expected), store.rows(cypher), cypher)
            store.rows(
                "CREATE (:CyTemporal {id: 'a', from: datetime('2024-01-31T23:00:00+02:00'), to: localdatetime('2024-02-29T23:00')}), " +
                    "(:CyTemporal {id: 'b', from: localdatetime('2024-01-31T23:00'), to: datetime('2024-02-29T23:00:00+02:00')}), " +
                    "(:CyTemporal {id: 'c', from: datetime('2024-05-01T00:00:00.000000900+02:00'), to: datetime('2024-04-01T00:00:00.000000500+02:00')}), " +
                    "(:CyTemporal {id: 'd', from: datetime('-0001-04-01T00:00:00+02:00'), to: datetime('-0001-05-01T00:00:00+02:00')}), " +
                    "(:CyTemporal {id: 'e', from: time('00:00:00+14:00'), to: time('23:59:00-12:00')}), " +
                    "(:CyTemporal {id: 'f', from: datetime('0001-01-01T00:30:00+02:00'), to: datetime('0001-03-01T00:00:00Z')})",
            )
            assertEquals(
                listOf("""["a","P29D","PT0S","P29D"]""", """["b","P29D","PT0S","P29D"]""", """["c","P-1MT-0.0000004S","P-1M","P-30D"]""", """["d","P1M","P1M","P30D"]""", """["f","P2MT1H30M","P2M","P59D"]"""),
                store.rows("MATCH (n:CyTemporal) WHERE n.id <> 'e' RETURN [n.id, toString(duration.between(n.from, n.to)), toString(duration.inMonths(n.from, n.to)), toString(duration.inDays(n.from, n.to))] ORDER BY n.id"),
            )
            // Two stored times of day: their duration, but no months nor days, which fail as the row reaches them (#877).
            assertEquals(listOf("""["PT49H59M"]"""), store.rows("MATCH (n:CyTemporal {id: 'e'}) RETURN [toString(duration.between(n.from, n.to))]"))
            assertTrue(runCatching { store.rows("MATCH (n:CyTemporal {id: 'e'}) RETURN duration.inDays(n.from, n.to)") }.isFailure)
        }
    }

    /**
     * Second values of 9999 that the statement works out, a sum and a truncation, which Oracle knows only to be from 1600 on: on
     * the first one's clock east of UTC, they are of 10000, which Oracle's timestamp holds none of.
     */
    private val ofTheLastYear = listOf(
        Triple("datetime('2000-01-01T00:00:00+14:00')", "datetime('9999-12-31T20:00:00Z') + duration('PT1H')", """["P8000YT11H","P8000Y","P2921940D"]"""),
        Triple("datetime('2000-01-01T00:00:00+14:00')", "datetime.truncate('hour', datetime('9999-12-31T20:30:00Z'))", """["P8000YT10H","P8000Y","P2921940D"]"""),
    )

    /**
     * On Oracle, a datetime read at the first one's offset is a literal it writes, read as it is, or a text moved into its
     * 400-year cycle through the era function: no other, which may be of 10000 on that clock (#876).
     */
    @Test
    fun `on Oracle, a datetime of 9999 the statement works out is read at the first one's offset in its cycle's year`() {
        for ((from, to, _) in ofTheLastYear) {
            val sql = OracleCypherCompiler("g").compile("RETURN toString(duration.between($from, $to))", emptyMap()).sql
            // Each moment read at the first one's offset: at UTC, and the offset's seconds added (not a cycle's days).
            val read = Regex("""AS TIMESTAMP\) \+ NUMTODSINTERVAL\((?!146097)""").findAll(sql).map { at ->
                // The text the moment is read of: what JSON_SCALAR( opens, back from its closing parenthesis.
                var depth = 0
                var i = sql.lastIndexOf("RETURNING TIMESTAMP WITH TIME ZONE", at.range.first)
                val close = sql.lastIndexOf(')', sql.lastIndexOf(',', i))
                i = close
                while (true) { if (sql[i] == ')') depth++ else if (sql[i] == '(') { depth--; if (depth == 0) break }; i-- }
                sql.substring(i + 1, close)
            }.toList()
            assertEquals(2, read.size, to)
            assertTrue(read.all { it.startsWith("'2000-") || it.startsWith("REGEXP_REPLACE(g_era(") }, "$to reads ${read.map { it.take(60) }}")
        }
    }

    @Test
    fun `each step compiles on every SQL store`() {
        for (case in cases) for (compiler in listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))) {
            case.steps.forEach { step -> assertTrue(compiler.compile(step.cypher, step.parameters).sql.isNotEmpty(), "${step.cypher} on $compiler") }
        }
    }
}
