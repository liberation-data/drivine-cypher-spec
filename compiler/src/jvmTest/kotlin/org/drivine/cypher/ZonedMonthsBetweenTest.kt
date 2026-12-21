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

    @Test
    fun `each step compiles on every SQL store`() {
        for (case in cases) for (compiler in listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))) {
            case.steps.forEach { step -> assertTrue(compiler.compile(step.cypher, step.parameters).sql.isNotEmpty(), "${step.cypher} on $compiler") }
        }
    }
}
