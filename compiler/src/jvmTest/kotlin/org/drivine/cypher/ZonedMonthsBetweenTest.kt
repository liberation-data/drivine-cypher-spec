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
 * the two moments at UTC (drivine-cypher-spec#876): the spec's steps, on SQLite in memory, written in the statement and
 * read from the store. The other stores run them as the spec's.
 */
class ZonedMonthsBetweenTest {
    @Test
    fun `the months between two datetimes are counted on the first one's clock on SQLite, written and stored`() {
        val case = CypherSpec.load("temporal.yaml").cases.single { it.name == "Months between two datetimes, on the first one's clock" }
        val checked = SqliteStore().use { store ->
            case.steps.filter { it.runsOn("sqlite") }.onEach { step ->
                val rows = store.rows(step.cypher, step.parameters)
                if (step.rows != null) assertEquals(step.rows.map { ObjectMapper().writeValueAsString(it) }, rows, step.cypher)
            }.size
        }
        assertEquals(3, checked)
    }

    @Test
    fun `each step compiles on every SQL store`() {
        val case = CypherSpec.load("temporal.yaml").cases.single { it.name == "Months between two datetimes, on the first one's clock" }
        for (compiler in listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))) {
            case.steps.forEach { step -> assertTrue(compiler.compile(step.cypher, step.parameters).sql.isNotEmpty(), "${step.cypher} on $compiler") }
        }
    }
}
