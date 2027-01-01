package org.drivine.cypher

import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.cypher.store.marker.SqliteStoreStampStatements
import org.drivine.cypher.store.marker.StoreStamp
import org.drivine.cypher.store.migrate.LayoutMigration.Declaration
import org.drivine.cypher.store.migrate.LayoutMigration.Kind
import org.drivine.cypher.store.migrate.LayoutMigrator
import org.drivine.cypher.store.migrate.LayoutRepairer
import org.drivine.cypher.store.migrate.MigrationAction
import org.drivine.cypher.store.migrate.MigrationOutcome
import org.drivine.cypher.store.migrate.MigrationReport
import org.drivine.cypher.store.migrate.MigrationRequest
import org.drivine.cypher.store.migrate.MigrationStep
import org.drivine.cypher.store.migrate.RepairRequest
import org.drivine.cypher.store.migrate.RepairStep
import org.drivine.cypher.store.migrate.Status
import org.drivine.cypher.store.plan.PlanJson
import java.sql.Connection
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A repair ([LayoutRepairer], liberation-data/drivine-cypher-spec#623) run on a real SQLite, the store with no version gate,
 * end to end: a graph of layout 2 that a client of layout 1 wrote to after its stamp is found by a query comparing a
 * declared date only once repaired, and a second repair changes nothing. Each statement is run as a library runs it: its
 * `$name` parameters bound in order, a query's rows each the JSON object it gives. A migration ([LayoutMigrator]) too, where
 * it keeps a moment's zone by name and raises the store's write floor (#255).
 */
class SqliteRepairRunTest {

    private val ddl = SqliteDdl("drivine")
    private val stamps = SqliteStoreStampStatements(ddl)
    private val declarations = listOf(Declaration("Person", "born", Kind.DATE), Declaration("Person", "height", Kind.FLOAT))

    private fun store(): Connection = SqliteHost.connection().also { c ->
        ddl.ddl.forEach { statement -> c.createStatement().use { it.execute(statement) } }
        run(c, stamps.assignIfAbsent, StoreStamp.assignParameters("s", "2026-12-11T00:00:00Z", "SQLITE"), query = false)
    }

    /** [sql] run with its `$name` parameters bound from [parameters], in the order it names them: outside its string literals, which may hold a `$t`. */
    private fun run(c: Connection, sql: String, parameters: Map<String, Any?>, query: Boolean): List<Any?> {
        val names = mutableListOf<String>()
        val bound = Regex("""'(?:[^']|'')*'|\$([A-Za-z_][A-Za-z0-9_]*)""").replace(sql) { m ->
            if (m.groupValues[1].isEmpty()) m.value else { names += m.groupValues[1]; "?" }
        }
        c.prepareStatement(bound).use { s ->
            names.forEachIndexed { i, name -> s.setObject(i + 1, parameters[name]) }
            if (!query) { s.executeUpdate(); return emptyList() }
            return s.executeQuery().use { r -> generateSequence { if (r.next()) PlanJson.plain(CypherJson.readTree(r.getString(1))) else null }.toList() }
        }
    }

    private fun repair(c: Connection, request: RepairRequest): MigrationReport {
        val repairer = LayoutRepairer(ddl)
        var step = repairer.start(request)
        while (step is RepairStep.Run) {
            val outcomes = step.actions.map { action ->
                when (action) {
                    is MigrationAction.Query -> MigrationOutcome.Rows(run(c, action.statement, action.parameters, query = true))
                    is MigrationAction.Transaction -> {
                        c.autoCommit = false
                        action.statements.forEach { run(c, it.statement, it.parameters, query = false) }
                        c.commit(); c.autoCommit = true
                        MigrationOutcome.Ran
                    }
                    else -> throw AssertionError("A repair runs queries and transactions, not $action.")
                }
            }
            step = repairer.resume(step.state, outcomes)
        }
        return (step as RepairStep.Done).report
    }

    private fun insert(c: Connection, labels: String, props: String) =
        run(c, "INSERT INTO drivine_node (labels, props) VALUES (\$labels, \$props)", mapOf("labels" to labels, "props" to props), query = false)

    /** The names of the people born before 1850, as a statement comparing the declared date reads them: by its tag's sort key. */
    private fun bornBefore1850(c: Connection): List<Any?> = c.createStatement().use { s ->
        s.executeQuery("SELECT json_extract(props, '\$.name') FROM drivine_node WHERE json_extract(props, '\$.born.s') < '10000018500101' ORDER BY nid").use { r ->
            generateSequence { if (r.next()) r.getString(1) else null }.toList()
        }
    }

    @Test
    fun aRowALayout1ClientWroteIsFoundOnlyOnceRepairedAndASecondRepairChangesNothing() {
        store().use { c ->
            insert(c, """["Person"]""", """{"name":"Ada","born":"1815-12-10","height":2}""")
            insert(c, """["Person"]""", """{"name":"Bo","born":{"${'$'}t":"date","v":"1820-01-01","s":"10000018200101"},"height":1.5}""")
            insert(c, """["Person"]""", """{"name":"Cy","born":"yesterday"}""")
            assertEquals(listOf("Bo"), bornBefore1850(c), "before the repair, the row the old client wrote is missed")

            val dry = repair(c, RepairRequest(declarations, batchSize = 1, dryRun = true))
            assertEquals(Status.DRY_RUN, dry.status, dry.message)
            assertEquals(listOf("Bo"), bornBefore1850(c), "a dry run writes nothing")

            val report = repair(c, RepairRequest(declarations, batchSize = 1))
            assertEquals(Status.REPAIRED, report.status, report.message)
            // Ada's row, and Cy's, whose text that is no date is kept and listed: Bo's, all layout 2's, is not read.
            assertEquals(MigrationReport.Counted(2, 1), report.tables["nodes"], report.message)
            assertEquals(1, report.invalidCount, report.message)
            assertEquals(listOf("Ada", "Bo"), bornBefore1850(c))
            assertEquals("""{"name":"Ada","born":{"${'$'}t":"date","v":"1815-12-10","s":"10000018151210"},"height":2.0}""",
                run(c, "SELECT json_object('p', props) FROM drivine_node WHERE nid = 2", emptyMap(), query = true).let { (it.single() as Map<*, *>)["p"] })

            val again = repair(c, RepairRequest(declarations))
            assertEquals(Status.REPAIRED, again.status, again.message)
            assertEquals(0L, again.tables.values.sumOf { it.changed }, again.message)
            assertEquals(listOf(0L), floors(c), "a repair that writes no moment in a time zone by name leaves the store as it was, with no write floor (#255)")
        }
    }

    /** How many of the store's write floor tables there are: 0 or 1 (#255). */
    private fun floors(c: Connection): List<Any?> =
        run(c, "SELECT json_object('n', count(*)) FROM sqlite_master WHERE type = 'table' AND name = '${ddl.floor}'", emptyMap(), query = true).map { (it as Map<*, *>)["n"] }

    @Test
    fun aMomentInAZoneByNameARepairMakesRaisesTheStoresWriteFloor() {
        store().use { c ->
            insert(c, """["Event"]""", """{"at":"2024-03-15T10:30+01:00[Europe/Paris]"}""")
            val dry = repair(c, RepairRequest(listOf(Declaration("Event", "at", Kind.DATE_TIME)), dryRun = true))
            assertEquals(Status.DRY_RUN, dry.status, dry.message)
            assertEquals(listOf(0L), floors(c), "a dry run raises no floor")
            val report = repair(c, RepairRequest(listOf(Declaration("Event", "at", Kind.DATE_TIME))))
            assertEquals(Status.REPAIRED, report.status, report.message)
            // An earlier client would write the moment back at its offset alone, its zone lost: its updates are refused (#255).
            assertEquals(listOf(org.drivine.cypher.store.marker.LayoutGate.WRITES.toLong()),
                run(c, "SELECT json_object('w', writes) FROM ${ddl.floor}", emptyMap(), query = true).map { (it as Map<*, *>)["w"] })
        }
    }

    @Test
    fun aMomentInAZoneByNameAMigrationKeepsRaisesTheStoresWriteFloor() {
        store().use { c ->
            run(c, "UPDATE drivine_node SET props = json_set(props, '\$.layout', 1)", emptyMap(), query = false)
            insert(c, """["Event"]""", """{"at":"2024-03-15T10:30+01:00[Europe/Paris]"}""")
            val migrator = LayoutMigrator(ddl)
            var step = migrator.start(MigrationRequest(listOf(Declaration("Event", "at", Kind.DATE_TIME))))
            while (step is MigrationStep.Run) {
                val outcomes = step.actions.map { action ->
                    when (action) {
                        is MigrationAction.Query -> MigrationOutcome.Rows(run(c, action.statement, action.parameters, query = true))
                        is MigrationAction.Execute -> { run(c, action.statement, action.parameters, query = false); MigrationOutcome.Ran }
                        is MigrationAction.Transaction -> {
                            c.autoCommit = false
                            action.statements.forEach { run(c, it.statement, it.parameters, query = false) }
                            c.commit(); c.autoCommit = true
                            MigrationOutcome.Ran
                        }
                        MigrationAction.Prepare -> { ddl.ddl.forEach { s -> c.createStatement().use { it.execute(s) } }; MigrationOutcome.Ran }
                        else -> throw AssertionError("A SQLite migration of a stamped graph runs no $action.")
                    }
                }
                step = migrator.resume(step.state, outcomes)
            }
            val report = (step as MigrationStep.Done).report
            assertEquals(Status.MIGRATED, report.status, report.message)
            assertEquals(listOf("Europe/Paris"), run(c, "SELECT json_object('z', json_extract(props, '\$.at.z')) FROM drivine_node WHERE nid = 2", emptyMap(), query = true).map { (it as Map<*, *>)["z"] })
            // An earlier client of layout 2 would write the moment back at its offset alone, its zone lost: its updates are refused (#255).
            assertEquals(listOf(org.drivine.cypher.store.marker.LayoutGate.WRITES.toLong()),
                run(c, "SELECT json_object('w', writes) FROM ${ddl.floor}", emptyMap(), query = true).map { (it as Map<*, *>)["w"] })
        }
    }

    @Test
    fun aRowWrittenBetweenTheReadAndTheWriteIsNotWrittenOver() {
        store().use { c ->
            insert(c, """["Person"]""", """{"name":"Ada","born":"1815-12-10"}""")
            val repairer = LayoutRepairer(ddl)
            var step = repairer.start(RepairRequest(declarations))
            while (step is RepairStep.Run) {
                val outcomes = step.actions.map { action ->
                    when (action) {
                        is MigrationAction.Query -> MigrationOutcome.Rows(run(c, action.statement, action.parameters, query = true))
                        is MigrationAction.Transaction -> {
                            // An application writes the row after the repair read it.
                            run(c, "UPDATE drivine_node SET props = '{\"name\":\"Ada Lovelace\",\"born\":\"1815-12-10\"}' WHERE nid = 2", emptyMap(), query = false)
                            action.statements.forEach { run(c, it.statement, it.parameters, query = false) }
                            MigrationOutcome.Ran
                        }
                        else -> throw AssertionError("A repair runs queries and transactions, not $action.")
                    }
                }
                step = repairer.resume(step.state, outcomes)
            }
            assertEquals("""{"name":"Ada Lovelace","born":"1815-12-10"}""",
                run(c, "SELECT json_object('p', props) FROM drivine_node WHERE nid = 2", emptyMap(), query = true).let { (it.single() as Map<*, *>)["p"] })
            // The next repair finds it, and repairs it.
            assertEquals(1L, repair(c, RepairRequest(declarations)).tables["nodes"]!!.changed)
        }
    }
}
