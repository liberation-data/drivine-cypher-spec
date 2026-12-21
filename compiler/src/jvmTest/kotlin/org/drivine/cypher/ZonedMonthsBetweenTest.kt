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
 * the two moments at UTC (drivine-cypher-spec#876); and where one is a time of day, it has no days (#894): the spec's steps, on SQLite in memory, written in the statement and
 * read from the store. The other stores run them as the spec's.
 */
class ZonedMonthsBetweenTest {
    private val cases = CypherSpec.load("temporal.yaml").cases.filter {
        it.name in setOf("Months between two datetimes, on the first one's clock", "The duration between a time of day and a value with a date, in hours alone")
    }.also { assertEquals(2, it.size) }

    @Test
    fun `the months between two datetimes are counted on the first one's clock, and a time of day's duration has no days, on SQLite`() {
        val checked = cases.sumOf { case -> SqliteStore().use { store ->
            case.steps.filter { it.runsOn("sqlite") }.onEach { step ->
                val rows = store.rows(step.cypher, step.parameters)
                if (step.rows != null) assertEquals(step.rows.map { ObjectMapper().writeValueAsString(it) }, rows, step.cypher)
            }.size
        } }
        assertEquals(6, checked)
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
            row("time('00:00:00+14:00')", "time('23:59:00-12:00')") to """["PT49H59M","PT0S","P2D"]""",
            row("time('23:59:00-12:00')", "time('00:00:00+14:00')") to """["PT-49H-59M","PT0S","P-2D"]""",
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
                listOf("""["a","P29D","PT0S","P29D"]""", """["b","P29D","PT0S","P29D"]""", """["c","P-1MT-0.0000004S","P-1M","P-30D"]""", """["d","P1M","P1M","P30D"]""", """["e","PT49H59M","PT0S","P2D"]""", """["f","P2MT1H30M","P2M","P59D"]"""),
                store.rows("MATCH (n:CyTemporal) RETURN [n.id, toString(duration.between(n.from, n.to)), toString(duration.inMonths(n.from, n.to)), toString(duration.inDays(n.from, n.to))] ORDER BY n.id"),
            )
        }
    }

    @Test
    fun `each step compiles on every SQL store`() {
        for (case in cases) for (compiler in listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))) {
            case.steps.forEach { step -> assertTrue(compiler.compile(step.cypher, step.parameters).sql.isNotEmpty(), "${step.cypher} on $compiler") }
        }
    }
}
