package org.drivine.cypher.api

import org.drivine.DrivineInternalApi
import org.drivine.cypher.json.ArrayNode
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.json.ObjectNode
import org.drivine.cypher.store.ddl.SqlStoreDdl
import org.drivine.cypher.store.migrate.LayoutRepairer
import org.drivine.cypher.store.migrate.RepairRequest
import org.drivine.cypher.store.migrate.RepairState
import org.drivine.cypher.store.migrate.RepairStep
import org.drivine.cypher.store.migrate.declarationsOf
import org.drivine.cypher.store.plan.PlanJson

/**
 * A graph of store layout 2 repaired ([LayoutRepairer], liberation-data/drivine-cypher-spec#623) for a host with no Kotlin
 * types, asked of the JSON entry ([CompileJson]) a round at a time, as a migration is ([MigrateJson]), and answered alike.
 *
 * A request names its SQL store, `{"store": "postgres", "graph": "g"}`, and one of:
 * - `"start": {"declarations": [{"label", "property", "kind"}, …], "batchSize": 1000, "dryRun": false}`: the first round
 *   (each may be left out: no declarations, and these defaults; a key it doesn't know is refused);
 * - `"resume": <state>, "outcomes": [<outcome>, …]`: the next round, as a migration's.
 *
 * Answered `{"run": [<action>, …], "state": <state>}`, or `{"done": <report>}`, the actions and outcomes a migration's:
 * a repair's are queries, and transactions of executes.
 */
@DrivineInternalApi
internal object RepairJson {

    const val KIND = "repair"

    private val QUESTIONS = listOf("start", "resume")

    private val START_KEYS = listOf("declarations", "batchSize", "dryRun")

    fun answer(tree: ObjectNode): String = try {
        val given = tree[KIND] as? ObjectNode ?: throw IllegalArgumentException("A $KIND request gives {\"store\": …, \"graph\": …, …}.")
        if (QUESTIONS.count { given.has(it) } != 1) throw IllegalArgumentException("A $KIND request gives one of start and resume.")
        val ddl = StoreJson.ddl(given, KIND) as? SqlStoreDdl ?: throw IllegalArgumentException("A $KIND request names a SQL store, postgres, oracle or sqlite: a graph engine holds its own layout.")
        val repairer = LayoutRepairer(ddl)
        val step = if (given.has("start")) {
            val request = requestOf(given["start"]!!)
            repairer.validate(request)?.let { throw IllegalArgumentException(it) }
            repairer.start(request)
        } else {
            val state = try {
                RepairState.fromJson(CypherJson.writeValueAsString(given["resume"]!!))
            } catch (e: Exception) {
                throw IllegalArgumentException("A resume gives back the state its last round was answered with, as it was: ${e.message ?: e.toString()}")
            }
            val outcomes = (given["outcomes"] as? ArrayNode ?: throw IllegalArgumentException("A resume gives its outcomes as a list.")).map(MigrateJson::outcomeOf)
            repairer.resume(state, outcomes)
        }
        PlanJson.writePlain(when (step) {
            is RepairStep.Run -> linkedMapOf("run" to step.actions.map(MigrateJson::action), "state" to PlanJson.plain(CypherJson.readTree(step.state.toJson())))
            is RepairStep.Done -> mapOf("done" to step.report.toMap())
        })
    } catch (e: Exception) {
        CompileJson.error(e.message ?: e.toString())
    }

    private fun requestOf(node: JsonNode): RepairRequest {
        require(node is ObjectNode) { "A start gives {\"declarations\": […], …}." }
        // A key it doesn't know, dryRun mistyped say, is refused, as read past it would have the repair write.
        val unknown = node.properties().map { it.key }.filter { it !in START_KEYS }
        require(unknown.isEmpty()) { "A start gives no ${unknown.joinToString()}: it gives ${START_KEYS.joinToString()}." }
        require(node["declarations"].let { it == null || it.isNull || it is ArrayNode }) { "A start gives its declarations as a list." }
        val dryRun = node["dryRun"]?.takeUnless { it.isNull }?.let { require(it.isBoolean) { "A start gives dryRun as true or false." }; it.booleanValue() } ?: false
        val batch = node["batchSize"]?.takeUnless { it.isNull }?.let { CompileJson.wholeNumber(it) ?: throw IllegalArgumentException("A start gives batchSize as a whole number.") } ?: 1000L
        require(batch in 1..Int.MAX_VALUE) { "A repair reads its rows in batches of 1 or more, not $batch." }
        return RepairRequest(declarationsOf(node["declarations"]), batch.toInt(), dryRun)
    }
}
