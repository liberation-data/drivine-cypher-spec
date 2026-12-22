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
 * `duration.inDays` and `duration.inMonths` of two times of day fail, as Neo4j fails them (drivine-cypher-spec#877): the
 * spec's steps of two read from the store, on SQLite in memory, each failing as the row reaches it. Two the statement writes
 * are refused as it compiles (refusals.yaml).
 */
class TimesOfDayUnitsTest {
    private val case = CypherSpec.load("temporal.yaml").cases.single { it.name == "Days or months between two times of day read from the store" }

    @Test
    fun `days or months between two times of day read from the store fail as the row reaches them on SQLite`() = SqliteStore().use { store ->
        val failed = case.steps.filter { it.runsOn("sqlite") }.count { step ->
            if (step.error != null) {
                val error = runCatching { store.rows(step.cypher, step.parameters) }.exceptionOrNull()
                assertTrue(error?.message?.contains("between two times of day") == true, "${step.cypher}: $error")
                true
            } else {
                val rows = store.rows(step.cypher, step.parameters)
                if (step.rows != null) assertEquals(step.rows.map { ObjectMapper().writeValueAsString(it) }, rows, step.cypher)
                false
            }
        }
        assertEquals(3, failed)
    }

    @Test
    fun `each step compiles on every SQL store, the failure left to the row`() {
        // Postgres as it compiles by default, through the store's function (routesTemporalArithmetic), which the failure is around.
        for (compiler in listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))) {
            case.steps.forEach { step ->
                val sql = compiler.compile(step.cypher, step.parameters).sql
                assertTrue(step.error == null || "between two times of day" in sql, "${step.cypher} on $compiler: $sql")
            }
        }
    }

    @Test
    fun `a time of day the statement writes beside one read fails, and beside a null is null`() = SqliteStore().use { store ->
        store.rows("CREATE (:CyTemporal {t: time('10:00:00+01:00')})")
        val error = runCatching { store.rows("MATCH (n:CyTemporal) RETURN duration.inDays(localtime('11:00'), n.t)") }.exceptionOrNull()
        assertTrue(error?.message?.contains("between two times of day") == true, "$error")
        assertEquals(listOf("null", "null"), listOf("RETURN duration.inMonths(time('10:00Z'), null)", "MATCH (n:CyTemporal) RETURN duration.inDays(n.t, n.missing)").map { store.rows(it).single() })
    }
}
