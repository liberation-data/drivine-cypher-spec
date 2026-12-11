package org.drivine.cypher.store.migrate

import org.drivine.cypher.api.CompileJson
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.ObjectNode
import org.drivine.cypher.number.target
import org.drivine.cypher.store.ddl.PostgresDdl
import org.drivine.cypher.store.ddl.SqlStoreDdl
import org.drivine.cypher.store.marker.StoreStampStatements
import org.drivine.cypher.store.migrate.LayoutMigration.Declaration
import org.drivine.cypher.store.migrate.LayoutMigration.Kind
import org.drivine.cypher.store.migrate.MigrationStatements.Table
import org.drivine.cypher.store.plan.PlanJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [LayoutRepairer] run against a store kept in memory (liberation-data/drivine-cypher-spec#623): only a graph of layout 2 is
 * repaired, every node and relationship a client of layout 1 wrote to is repaired once, in batches, through the JSON entry
 * as directly, and a row written meanwhile is not written over.
 */
class LayoutRepairerTest {

    private val ddl: SqlStoreDdl = PostgresDdl("drivine")
    private val statements = MigrationStatements.of(ddl)
    private val stamps = StoreStampStatements.of(ddl)
    private val declarations = listOf(Declaration("Person", "born", Kind.DATE), Declaration("KNOWS", "since", Kind.DATE))

    /** A store's rows, stamped [stampLayout] (none where null), with a checkpoint table where [migrating], and this layout's tables where [prepared]. */
    private inner class Store(val stampLayout: Int? = 2, val migrating: Boolean = false, val prepared: Boolean = true) {
        val rows = mapOf(
            Table.NODES to mutableMapOf(
                1L to (listOf("DrivineStore") to """{"key":"store","layout":2}"""),
                2L to (listOf("Person") to """{"name":"Ada","born":"1815-12-10"}"""),
                3L to (listOf("Person") to """{"name":"Bo","born":{"${'$'}t":"date","v":"1820-01-01","s":"10000018200101"}}"""),
                4L to (listOf("Person") to """{"name":"Cy","${'$'}x":1}"""),
            ),
            Table.EDGES to mutableMapOf(1L to (listOf("KNOWS") to """{"since":"2020-01-01"}""")),
        )
        val writes = mutableListOf<Pair<Table, Long>>()
        /** A write an application makes after the repair read the rows, before it writes them: see [answer]. */
        var meanwhile: (() -> Unit)? = null

        fun answer(action: MigrationAction): MigrationOutcome = when (action) {
            is MigrationAction.Query -> MigrationOutcome.Rows(query(action))
            is MigrationAction.Transaction -> {
                meanwhile?.invoke(); meanwhile = null
                action.statements.forEach { execute(it) }
                MigrationOutcome.Ran
            }
            else -> throw AssertionError("A repair runs queries and transactions, not $action.")
        }

        private fun query(action: MigrationAction.Query): List<Any?> = when (action.statement) {
            stamps.readStamps -> listOfNotNull(stampLayout?.let { mapOf("id" to "s", "assignedAt" to "2026-12-11T00:00:00Z", "layout" to it.toLong()) })
            stamps.foreignNodes -> if (rows[Table.NODES]!!.size > 1) listOf(1L) else emptyList()
            stamps.layoutObjects -> listOfNotNull(
                if (prepared) mapOf("name" to ddl.lock, "type" to "TABLE") else null,
                if (migrating) mapOf("name" to ddl.migrate, "type" to "TABLE") else null,
            )
            else -> {
                val table = Table.entries.first { RepairStatements.readSuspects(statements, it, declarations) == action.statement }
                val after = (action.parameters["after"] as Number).toLong()
                val limit = (action.parameters["limit"] as Number).toInt()
                // Every row after the id: the store's suspicion is a superset, which the repair itself narrows.
                rows[table]!!.entries.filter { it.key > after }.sortedBy { it.key }.take(limit)
                    .map { (id, row) -> mapOf("id" to id, "labels" to row.first, "props" to row.second) }
            }
        }

        private fun execute(action: MigrationAction.Execute) {
            val table = Table.entries.first { RepairStatements.update(statements, it) == action.statement }
            val id = (action.parameters["id"] as Number).toLong()
            val row = rows[table]!![id]!!
            // Written only where it still holds what the repair read.
            if (row.second != action.parameters["was"]) return
            rows[table]!![id] = row.first to action.parameters["props"] as String
            writes += table to id
        }
    }

    private fun repair(store: Store, request: RepairRequest): MigrationReport {
        val repairer = LayoutRepairer(ddl)
        var step = repairer.start(request)
        while (step is RepairStep.Run) {
            val outcomes = mutableListOf<MigrationOutcome>()
            for (action in step.actions) {
                val outcome = store.answer(action)
                outcomes += outcome
                if (outcome is MigrationOutcome.Failed) break
            }
            // The state crosses a round as JSON, as a library holds it.
            step = repairer.resume(RepairState.fromJson(step.state.toJson()), outcomes)
        }
        return (step as RepairStep.Done).report
    }

    @Test
    fun aGraphOfLayout2IsRepairedRowByRowInBatchesAndASecondRepairChangesNothing() {
        for (batch in listOf(1, 2, 1000)) {
            val store = Store()
            val report = repair(store, RepairRequest(declarations, batchSize = batch))
            val at = "on $target, batches of $batch"
            assertEquals(Status.REPAIRED, report.status, "$at: ${report.message}")
            assertEquals(setOf(Table.NODES to 2L, Table.NODES to 4L, Table.EDGES to 1L), store.writes.toSet(), at)
            assertEquals(3, store.writes.size, "$at: each row written once")
            assertEquals("""{"name":"Cy","${'$'}${'$'}x":1}""", store.rows[Table.NODES]!![4L]!!.second, at)
            assertEquals(MigrationReport.Counted(1, 1), report.tables["edges"], at)
            assertEquals(mapOf("temporal" to 1L), report.properties.entries.single { it.key.startsWith("KNOWS") }.value.changes, at)
            val again = repair(store, RepairRequest(declarations, batchSize = batch))
            assertEquals(0L, again.tables.values.sumOf { it.changed }, "$at: again")
        }
    }

    @Test
    fun aDryRunWritesNothingAndSaysWhatWouldChange() {
        val store = Store()
        val report = repair(store, RepairRequest(declarations, dryRun = true))
        assertEquals(Status.DRY_RUN, report.status, report.message)
        assertEquals(emptyList(), store.writes)
        assertEquals(3L, report.tables.values.sumOf { it.changed }, report.message)
        assertTrue(report.message!!.contains("would change 3 of the"), report.message)
    }

    @Test
    fun aRowWrittenMeanwhileIsLeftForTheNextRepair() {
        val store = Store()
        store.meanwhile = { store.rows[Table.NODES]!![2L] = listOf("Person") to """{"name":"Ada L","born":"1815-12-10"}""" }
        repair(store, RepairRequest(declarations))
        assertEquals("""{"name":"Ada L","born":"1815-12-10"}""", store.rows[Table.NODES]!![2L]!!.second, "on $target")
        repair(store, RepairRequest(declarations))
        assertTrue(store.rows[Table.NODES]!![2L]!!.second.contains("\"${'$'}t\":\"date\""), "on $target: repaired the next time")
    }

    @Test
    fun onlyAGraphJudgedCurrentIsRepaired() {
        fun ended(store: Store) = repair(store, RepairRequest(declarations)).let { it.status to it.message!! }
        val layout1 = ended(Store(stampLayout = 1))
        assertEquals(Status.REFUSED, layout1.first)
        assertEquals("The graph 'drivine' is in store layout 1: migrate it to layout 2, which rewrites every row, not repair it.", layout1.second)
        val stampGone = ended(Store(stampLayout = null))
        assertEquals(Status.REFUSED to "The graph 'drivine' holds values of store layout 2, its stamp gone: connect to it once, which stamps it again, then repair it.", stampGone)
        assertEquals(Status.REFUSED, ended(Store(migrating = true)).first, "on $target: part way through a migration")
        // A graph of no values, stamped by an earlier Drivine, which a first connection stamps again.
        val empty = Store(stampLayout = 1).also { it.rows[Table.NODES]!!.clear(); it.rows[Table.EDGES]!!.clear() }
        assertEquals(Status.EMPTY to "The graph 'drivine' holds no values: there is nothing to repair.", ended(empty))
        // A graph of no values and no stamp is current: a repair of it reads nothing.
        val fresh = Store(stampLayout = null, prepared = false).also { it.rows[Table.NODES]!!.clear(); it.rows[Table.EDGES]!!.clear() }
        assertEquals(Status.REPAIRED, ended(fresh).first)
    }

    @Test
    fun aStoresErrorEndsTheRepair() {
        val repairer = LayoutRepairer(ddl)
        val first = repairer.start(RepairRequest(declarations)) as RepairStep.Run
        val done = repairer.resume(first.state, listOf(MigrationOutcome.Failed("connection reset"))) as RepairStep.Done
        assertEquals(Status.FAILED to "connection reset", done.report.status to done.report.message)
    }

    @Test
    fun aRequestThatCantRunIsRefused() {
        assertEquals("A repair reads its rows in batches of 1 or more, not 0.", LayoutRepairer(ddl).validate(RepairRequest(declarations, batchSize = 0)))
        assertEquals(LayoutMigration.refusal(listOf(Declaration("P", "b", Kind.DATE), Declaration("P", "b", Kind.FLOAT))),
            LayoutRepairer(ddl).validate(RepairRequest(listOf(Declaration("P", "b", Kind.DATE), Declaration("P", "b", Kind.FLOAT)))))
    }

    @Test
    fun theJsonRequestRunsARepairAlike() {
        val store = Store()
        val given = """[{"label":"Person","property":"born","kind":"date"},{"label":"KNOWS","property":"since","kind":"date"}]"""
        var answer = CypherJson.readTree(CompileJson.compile("""{"repair": {"store": "postgres", "graph": "drivine", "start": {"declarations": $given, "batchSize": 2}}}""")) as ObjectNode
        while (answer.has("run")) {
            val outcomes = answer["run"]!!.map { action ->
                val outcome = when (action["type"]!!.textValue()) {
                    "query" -> store.answer(MigrationAction.Query(action["statement"]!!.textValue()!!, PlanJson.plain(action["parameters"]!!) as Map<String, Any?>, action["purpose"]!!.textValue()!!))
                    "transaction" -> store.answer(MigrationAction.Transaction(action["statements"]!!.map {
                        MigrationAction.Execute(it["statement"]!!.textValue()!!, PlanJson.plain(it["parameters"]!!) as Map<String, Any?>, it["purpose"]!!.textValue()!!)
                    }))
                    else -> throw AssertionError("No action ${action["type"]}.")
                }
                when (outcome) {
                    is MigrationOutcome.Rows -> mapOf("type" to "rows", "rows" to outcome.rows)
                    else -> mapOf("type" to "ran")
                }
            }
            val resume = linkedMapOf("repair" to linkedMapOf("store" to "postgres", "graph" to "drivine", "resume" to PlanJson.plain(answer["state"]!!), "outcomes" to outcomes))
            answer = CypherJson.readTree(CompileJson.compile(PlanJson.writePlain(resume))) as ObjectNode
        }
        assertEquals("repaired", answer["done"]!!["status"]!!.textValue(), answer.toString())
        assertEquals(3, store.writes.size, "on $target")
        val refused = CypherJson.readTree(CompileJson.compile("""{"repair": {"store": "postgres", "graph": "drivine", "start": {"keepInvalid": true}}}"""))
        assertEquals("A start gives no keepInvalid: it gives declarations, batchSize, dryRun.", refused["error"]!!.textValue())
    }

    @Test
    fun eachStoresStatementsAreTheOnesMigrateYamlPins() {
        val pinned = CypherJson.readTree(org.drivine.cypher.number.oracleFile("migrate.json"))["repairStatements"] as ObjectNode
        val given = pinned["declarations"]!!.map { Declaration(it["label"]!!.textValue()!!, it["property"]!!.textValue()!!, Kind.of(it["kind"]!!.textValue()!!)!!) }
        for ((name, ddl) in listOf(
            "postgres" to PostgresDdl("drivine"),
            "oracle" to org.drivine.cypher.store.ddl.OracleDdl("drivine"),
            "sqlite" to org.drivine.cypher.store.ddl.SqliteDdl("drivine"),
        )) {
            val statements = MigrationStatements.of(ddl)
            for (table in Table.entries) {
                assertEquals(pinned[name]!!["readSuspects"]!![table.word]!!.textValue(), RepairStatements.readSuspects(statements, table, given), "on $target, $name: readSuspects ${table.word}")
                assertEquals(pinned[name]!!["update"]!![table.word]!!.textValue(), RepairStatements.update(statements, table), "on $target, $name: update ${table.word}")
            }
        }
        assertEquals(setOf("declarations", "postgres", "oracle", "sqlite"), pinned.fieldNames().asSequence().toSet())
    }
}
