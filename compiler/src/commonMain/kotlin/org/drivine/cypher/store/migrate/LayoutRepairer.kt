package org.drivine.cypher.store.migrate

import org.drivine.DrivineInternalApi
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.ObjectNode
import org.drivine.cypher.store.ddl.SqlStoreDdl
import org.drivine.cypher.store.marker.StoreLayout
import org.drivine.cypher.store.marker.StoreStamp
import org.drivine.cypher.store.marker.StoreStampStatements
import org.drivine.cypher.store.migrate.MigrationStatements.Table
import org.drivine.cypher.store.plan.PlanJson

/**
 * A graph already of store layout 2 repaired (liberation-data/drivine-cypher-spec#623): each row a client of layout 1 wrote
 * to after the stamp, re-encoded as layout 2 holds it ([LayoutRepair.repair]). A command of its own beside the migration
 * ([LayoutMigrator]), which shares its re-encoders and its declarations, but not its run: a migration runs once, while
 * nothing else uses the graph, and changes its layout; a repair changes no layout, is safe to run again and again, and
 * runs while the graph is in use. It is the safety net for a store with no version gate (SQLite), one whose gate was
 * dropped, and writes from before the gate: not the protection, as a few of layout 1's values read the same in both
 * layouts, and are lost to it (`migrate.yaml`'s `repairKeeps`).
 *
 * As the migration, a planner with no store, a round at a time, the library running each round's actions:
 * 1. **Judge.** The stamps, whether the graph holds values, and the objects the store lists are read, and the graph
 *    judged ([StoreLayout.verdict]): only a graph judged current, of layout 2, is repaired. Any other ends the repair,
 *    having read nothing else: refused, naming what to do (a graph of layout 1 is migrated, not repaired), or empty.
 * 2. **Repair.** Every node, then every relationship, that may hold what layout 1 wrote is read in batches of the
 *    request's size, by its id ([RepairStatements.readSuspects]), and repaired; each batch's changed rows are written in
 *    one transaction, each only where it still holds what the repair read of it ([RepairStatements.update]), so a row an
 *    application wrote meanwhile is not written over, but left for the next repair. No checkpoint is kept: a repair
 *    stopped at any moment is begun again from the start, and finds only what is left.
 *
 * Its report is a migration's ([MigrationReport]): the rows read and changed, for each, and the changes and the values
 * not of their declared kind, property by property, each kept as it was and listed, never written: of the rows read, so
 * a value not of its kind in a row that holds nothing layout 1 wrote is not listed. A dry run writes nothing, and reports
 * what would change.
 */
@DrivineInternalApi
class LayoutRepairer(private val ddl: SqlStoreDdl) {

    private val statements = MigrationStatements.of(ddl)
    private val stamps = StoreStampStatements.of(ddl)
    private val engine = StoreStamp.engine(ddl)

    /** Why [request] can't be run: see [LayoutMigration.refusal], and a batch of no rows. Null where it can. */
    fun validate(request: RepairRequest): String? =
        if (request.batchSize < 1) "A repair reads its rows in batches of 1 or more, not ${request.batchSize}." else LayoutMigration.refusal(request.declarations)

    /** The first round of [request]. */
    fun start(request: RepairRequest): RepairStep {
        validate(request)?.let { throw IllegalArgumentException(it) }
        return RepairStep.Run(listOf(
            MigrationAction.Query(stamps.readStamps!!, purpose = "stamps"),
            MigrationAction.Query(stamps.foreignNodes!!, purpose = "foreignNodes"),
            MigrationAction.Query(stamps.layoutObjects!!, purpose = "objects"),
        ), RepairState(request, RepairPhase.JUDGE, Table.NODES, 0, MigrationReport()))
    }

    /**
     * The next round, after the last round of [state] gave [outcomes], one for each of its actions that ran, in order: all of
     * them, or those up to and with the first that failed, which ends the repair with the store's error.
     */
    fun resume(state: RepairState, outcomes: List<MigrationOutcome>): RepairStep {
        outcomes.firstOrNull { it is MigrationOutcome.Failed }?.let { failed ->
            return RepairStep.Done(state.report.ended(Status.FAILED, (failed as MigrationOutcome.Failed).message))
        }
        return when (state.phase) {
            RepairPhase.JUDGE -> judged(state, outcomes)
            RepairPhase.REPAIR -> repaired(state, rows(outcomes.last()))
            RepairPhase.FINISH -> RepairStep.Done(finished(state))
        }
    }

    private fun rows(outcome: MigrationOutcome): List<Any?> =
        (outcome as? MigrationOutcome.Rows)?.rows ?: throw IllegalArgumentException("A query is answered with its rows, not $outcome.")

    private fun judged(state: RepairState, outcomes: List<MigrationOutcome>): RepairStep {
        require(outcomes.size == 3) { "The first round gives back 3 outcomes, not ${outcomes.size}." }
        val stampRows = rows(outcomes[0]).map { map(it) }
        val foreign = rows(outcomes[1]).isNotEmpty()
        val objects = rows(outcomes[2]).map { map(it) }
        fun done(status: Status, message: String) = RepairStep.Done(state.report.ended(status, message))
        return when (val verdict = StoreLayout.verdict(engine, ddl.name, stampRows, foreign, objects, ddl)) {
            StoreLayout.Verdict.Current -> read(state.copy(phase = RepairPhase.REPAIR), Table.NODES, 0)
            is StoreLayout.Verdict.Stamp ->
                if (verdict.assign) done(Status.REFUSED, "The graph '${ddl.name}' holds values of store layout ${LayoutMigration.TO}, its stamp gone: connect to it once, which stamps it again, then repair it.")
                else done(Status.EMPTY, "The graph '${ddl.name}' holds no values: there is nothing to repair.")
            is StoreLayout.Verdict.Refuse ->
                if (verdict.from == LayoutMigration.FROM && !verdict.inProgress) done(Status.REFUSED,
                    "The graph '${ddl.name}' is in store layout ${LayoutMigration.FROM}: migrate it to layout ${LayoutMigration.TO}, which rewrites every row, not repair it.")
                else done(Status.REFUSED, verdict.message)
        }
    }

    private fun read(state: RepairState, table: Table, after: Long) = RepairStep.Run(listOf(query(state, table, after)), state.copy(table = table, after = after))

    private fun query(state: RepairState, table: Table, after: Long) = MigrationAction.Query(
        RepairStatements.readSuspects(statements, table, state.request.declarations),
        linkedMapOf("after" to after, "limit" to state.request.batchSize), purpose = "batch",
    )

    private fun repaired(state: RepairState, rows: List<Any?>): RepairStep {
        val table = state.table!!
        var report = state.report
        var last = state.after
        val writes = mutableListOf<MigrationAction.Execute>()
        val rewrites = mutableListOf<LayoutMigration.Rewrite>()
        for (row in rows.map { it.toRow() }) {
            val done = LayoutRepair.repair(row.props, statements.store, row.labels, state.request.declarations)
            if (!state.request.dryRun) rewrites += done
            report = report.scanned(table, row, done, emptyList(), state.request.declarations)
            if (done.changed && !state.request.dryRun) {
                writes += MigrationAction.Execute(RepairStatements.update(statements, table),
                    linkedMapOf("id" to row.id, "props" to done.props, "was" to row.props), purpose = "repair")
            }
            last = row.id
        }
        val more = rows.size >= state.request.batchSize
        val nextTable = if (more) table else if (table == Table.NODES) Table.EDGES else null
        val nextAfter = if (more) last else 0L
        val next = state.copy(table = nextTable, after = nextAfter, report = report)
        val transaction = listOfNotNull(writes.takeIf { it.isNotEmpty() }?.let { MigrationAction.Transaction(LayoutMigration.floor(ddl, rewrites) + it) })
        return when {
            nextTable != null -> RepairStep.Run(transaction + query(next, nextTable, nextAfter), next)
            transaction.isEmpty() -> RepairStep.Done(finished(next))
            // The last batch's writes, then the report.
            else -> RepairStep.Run(transaction, next.copy(phase = RepairPhase.FINISH))
        }
    }

    private fun finished(state: RepairState): MigrationReport {
        val read = state.report.tables.values.sumOf { it.rows }
        val changed = state.report.tables.values.sumOf { it.changed }
        val invalid = state.report.invalidCount
        val kept = if (invalid == 0) "" else ", and kept $invalid value${if (invalid == 1) "" else "s"} not of ${if (invalid == 1) "its" else "their"} declared kind as ${if (invalid == 1) "it was" else "they were"}, listed"
        return if (state.request.dryRun) state.report.ended(Status.DRY_RUN,
            "A repair of the graph '${ddl.name}' would change $changed of the $read row${if (read == 1L) "" else "s"} it read$kept. Nothing was written.")
        // A row's write is made only where it still holds what was read, and whether it was isn't counted: the report says so.
        else state.report.ended(Status.REPAIRED,
            "The graph '${ddl.name}' is repaired: $changed of the $read row${if (read == 1L) "" else "s"} read ${if (changed == 1L) "was" else "were"} re-encoded as layout ${LayoutMigration.TO} holds them$kept, " +
                "each written only where it still held what was read: a row written meanwhile is left as it was, for the next repair.")
    }
}

/**
 * What a repair is asked: the [declarations] it re-encodes values by, as the migration's, the [batchSize] of rows it reads
 * and writes at once, and whether it is a [dryRun], which writes nothing.
 */
@DrivineInternalApi
data class RepairRequest(
    val declarations: List<LayoutMigration.Declaration>,
    val batchSize: Int = 1000,
    val dryRun: Boolean = false,
)

/** Where a repair is: see [LayoutRepairer]. */
@DrivineInternalApi
enum class RepairPhase { JUDGE, REPAIR, FINISH }

/** What [LayoutRepairer.start] and [LayoutRepairer.resume] give. */
@DrivineInternalApi
sealed interface RepairStep {
    /** The [actions] to run, in order, stopping at the first that fails; their outcomes go to [LayoutRepairer.resume] with [state]. */
    data class Run(val actions: List<MigrationAction>, val state: RepairState) : RepairStep

    /** The repair, or the dry run, is done, and [report] says what came of it. */
    data class Done(val report: MigrationReport) : RepairStep
}

/**
 * Where a repair has got to: the [request], the [phase], the [table] and the id [after] which the next batch is read, and
 * the [report] so far. A plain value, written as JSON by [toJson] and read back by [fromJson], so a library holds it
 * between rounds as it likes.
 */
@DrivineInternalApi
data class RepairState(
    val request: RepairRequest,
    val phase: RepairPhase,
    val table: Table?,
    val after: Long,
    val report: MigrationReport,
) {
    fun toJson(): String = PlanJson.writePlain(linkedMapOf(
        "request" to linkedMapOf(
            "declarations" to request.declarations.map { linkedMapOf("label" to it.label, "property" to it.property, "kind" to it.kind.word) },
            "batchSize" to request.batchSize, "dryRun" to request.dryRun,
        ),
        "phase" to phase.name.lowercase(), "table" to table?.word, "after" to after, "report" to report.toMap(),
    ))

    companion object {
        fun fromJson(text: String): RepairState {
            val tree = CypherJson.readTree(text) as ObjectNode
            val request = tree["request"] as ObjectNode
            return RepairState(
                RepairRequest(declarationsOf(request["declarations"]), request["batchSize"]!!.longValue().toInt(), request["dryRun"]!!.booleanValue()),
                RepairPhase.valueOf(tree["phase"]!!.textValue()!!.uppercase()),
                tree["table"]?.textValue()?.let { word -> Table.entries.first { it.word == word } },
                tree["after"]!!.longValue(),
                MigrationReport.of(tree["report"] as ObjectNode),
            )
        }
    }
}
