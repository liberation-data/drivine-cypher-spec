package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.spec.CypherSpec
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * `duration.inMonths` of a time of day beside a null is null, as Neo4j gives it (drivine-cypher-spec#903): the months of
 * a time of day are none, but were written as a constant that read neither side, so a null side gave PT0S. The spec's steps,
 * on SQLite in memory; the other stores run them as the spec's.
 */
class MonthsBesideNullTest {
    @Test
    fun `months beside a time of day and a null are null on SQLite, written and read from the store`() = SqliteStore().use { store ->
        val case = CypherSpec.load("temporal.yaml").cases.single { it.name == "Months beside a time of day and a null" }
        val checked = case.steps.filter { it.runsOn("sqlite") }.onEach { step ->
            val rows = store.rows(step.cypher, step.parameters)
            if (step.rows != null) assertEquals(step.rows.map { ObjectMapper().writeValueAsString(it) }, rows, step.cypher)
        }.size
        assertEquals(5, checked)
    }
}
