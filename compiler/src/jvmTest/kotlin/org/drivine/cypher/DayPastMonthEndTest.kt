package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A truncation or a map of fields given a day past its month's last fails, as Neo4j fails it (drivine-cypher-spec#882):
 * Oracle read such a truncation's text as null, so its SQL tests the day itself. Postgres and SQLite fail on the date as
 * they read it, so theirs holds no such test. The spec's steps, on SQLite in memory; the other stores run them as the spec's.
 */
class DayPastMonthEndTest {
    private val case = CypherSpec.load("temporal.yaml").cases.single { it.name == "A day past its month's last, cut short or laid over another value" }

    @Test
    fun `a day past its month's last fails on SQLite, and one the month has is taken`() = SqliteStore().use { store ->
        val failed = case.steps.filter { it.runsOn("sqlite") }.count { step ->
            if (step.error != null) {
                assertTrue(runCatching { store.rows(step.cypher, step.parameters) }.isFailure, step.cypher)
                true
            } else {
                val rows = store.rows(step.cypher, step.parameters)
                if (step.rows != null) assertEquals(step.rows.map { ObjectMapper().writeValueAsString(it) }, rows, step.cypher)
                false
            }
        }
        assertEquals(8, failed)
    }

    @Test
    fun `only Oracle's SQL tests the day against its month's last, and not of a day every month has`() {
        val cypher = "MATCH (n:CyTemporal) RETURN localdatetime.truncate('month', n.l, {day: n.dd})"
        // The failure's message ([org.drivine.cypher.sql.Temporals.PAST_MONTH_END]), written in the SQL or bound among its literals.
        fun tests(compiled: org.drivine.cypher.sql.CompiledCypher) = "is past the last of its month".let { m -> m in compiled.sql || compiled.parameters.values.any { "$it".contains(m) } }
        assertTrue(tests(OracleCypherCompiler("g").compile(cypher, emptyMap())))
        for (compiler in listOf(PostgresCypherCompiler("g"), SqliteCypherCompiler("g"))) assertFalse(tests(compiler.compile(cypher, emptyMap())), "$compiler")
        assertFalse(tests(OracleCypherCompiler("g").compile("MATCH (n:CyTemporal) RETURN localdatetime.truncate('month', n.l, {day: 28})", emptyMap())))
        // A day, month and year the statement writes: tested only where they are no date.
        assertFalse(tests(OracleCypherCompiler("g").compile("MATCH (n:CyTemporal) RETURN date.truncate('year', n.d, {year: 2024, month: 2, day: 29})", emptyMap())))
        assertTrue(tests(OracleCypherCompiler("g").compile("MATCH (n:CyTemporal) RETURN date.truncate('year', n.d, {year: 2023, month: 2, day: 29})", emptyMap())))
    }
}
