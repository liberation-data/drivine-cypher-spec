package org.drivine.cypher.api

import org.drivine.DrivineInternalApi
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.json.ObjectNode
import org.drivine.cypher.store.ddl.FalkorDbDdl
import org.drivine.cypher.store.ddl.MemgraphDdl
import org.drivine.cypher.store.ddl.Neo4jDdl
import org.drivine.cypher.store.ddl.OracleDdl
import org.drivine.cypher.store.ddl.OracleFunctionProbes
import org.drivine.cypher.store.ddl.OracleSession
import org.drivine.cypher.store.ddl.PostgresDdl
import org.drivine.cypher.store.ddl.PostgresSession
import org.drivine.cypher.store.ddl.PostgresFunctionProbes
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.cypher.store.ddl.StoreDdl
import org.drivine.cypher.store.marker.LayoutGate
import org.drivine.cypher.store.marker.MarkerStatements
import org.drivine.cypher.store.marker.SchemaMarker
import org.drivine.cypher.store.marker.StoreLayout
import org.drivine.cypher.store.marker.StoreStamp
import org.drivine.cypher.store.marker.StoreStampStatements
import org.drivine.cypher.store.plan.PlanJson
import org.drivine.schema.made

/**
 * A store's own statements for a host with no Kotlin types, asked of the JSON entry ([CompileJson]) in place of a statement
 * (liberation-data/drivine-cypher-spec#107): the store's DDL, the block that makes it at its version, and the statements
 * of each node's stamp and of the schema marker, each the module's own, so TypeScript and Python make and stamp a store as
 * drivine4j does through the Kotlin types, with no copy of their own:
 *
 * - `{"storeStatements": {"store": "postgres", "graph": "g"}}`, the store one of `postgres`, `oracle`, `sqlite`, `neo4j`,
 *   `memgraph` and `falkordb`, and the graph its name on a SQL store (a graph engine takes none). Answered with:
 *   - `engine`, the store as a stamp names it ([StoreStamp.engine]), and `layout`, the layout a stamp of it records
 *     ([StoreLayout.current]);
 *   - on a SQL store, `ddl`, the statements that make the graph's tables, indexes and functions, in order; `ensuring`, the
 *     block that makes them only where the store's version is not the module's, and on Postgres then the function of
 *     failure where the session finds none (`PostgresDdl.fail`, not in `ddl`) (null on SQLite, whose `ddl` is all
 *     `IF NOT EXISTS`); on SQLite, `indexes`, the index of each of Drivine's own two labels, not in `ddl`, which a library
 *     runs after it where `indexesMade` counts fewer and carries on where SQLite refuses the write ([SqliteDdl.openIndexes],
 *     #936); and on Oracle, `functions`, each function's own statement, and `versions`, each function's
 *     `-- drivine:<hash>` by name, which `ensuring` reads to make again a function of another version; and `storedFunctions`, `{"probes": {…}, "noFunction": […]}`:
 *     in `probes`, the statement that finds whether the session may call the functions each compiler flag names, by the
 *     flag's name (`nullsEqualStored`, `eraStored`, `temporalArithmeticStored`, `failStored`, `casingStored`); in `functions`, for each flag, each function
 *     it gates by its name and a statement that calls that one alone, so a library names the one a session may not call; and
 *     in `noFunction`, the error numbers a probe fails with where it finds none
 *     ([OracleFunctionProbes]); on Postgres, `storedFunctions` alike, for the flag `listTextStored`, with `noFunction` the
 *     SQLSTATEs `42883` and `42501` ([PostgresFunctionProbes], drivine-cypher-spec#566); and on Oracle, `session`, the statements each connection runs once as it opens, so text is
 *     compared by its code points whatever the session's NLS settings ([OracleSession]); on Postgres, `session`,
 *     `{"options", "statements"}`: the startup options each connection the library opens is opened with, and the
 *     statements it runs on a connection the application opened, so JIT compiles none of its statements
 *     ([PostgresSession], #841); and on Oracle, `labelled`, the
 *     query that lists the graph's labelled indexes, a row of `kind`, `label` and `properties` each, whose labels and first
 *     properties a library gives the compiler as `indexedProperties`, each with its kind, `range` for a `RANGE_INDEX` and
 *     `unique` for a `UNIQUENESS_CONSTRAINT` (`GraphOptions.indexKinds`, #306) ([OracleDdl.labelledIndexesQuery]); and on
 *     SQLite, `raiseFloor`, what raises the store's write floor before a statement whose `raisesFloor` is 1 runs
 *     ([SqliteDdl.raiseFloor], #255);
 *   - on Postgres and Oracle, `gate` ([LayoutGate]): `declaration`, how each connection declares the store layout it
 *     writes, `{"setting", "layout", "statement"}` and on Postgres its startup `options` and the per-transaction
 *     `transaction`, then the write level beside it, `{"writesSetting", "writes", "writesStatement"}` and on Postgres
 *     `writesTransaction`; and `refusals`, the store's two refusals by their words, `version` and `migrating`, each its
 *     `sqlState` on Postgres and its `errorCode` and the codes it is `wrappedBy` on Oracle; on SQLite, `gate` too:
 *     `declaration`, `{"writes", "function"}`, the write level and the host function that declares it, and `refusals`,
 *     `version` alone, by the `message` SQLite refuses an earlier client's update with (#255);
 *   - `stamp`, [StoreStampStatements.of] the store: `prepare`, `assignIfAbsent`, `readStamps`, `foreignNodes`,
 *     `restampLayout`, `layoutObjects` and `constraint`, the statements that make the stamp's uniqueness constraint after
 *     `prepare`, each null where the store has none;
 *   - `marker`, [MarkerStatements.of] the store: `prepare`, `read` (the statement that reads each of the marker's
 *     properties, by its name), `merge`, `deleteAllButNewest`, `delete`, `scopes`, `itemsMark`, the text the store keeps
 *     before a marker's items ([MarkerStatements.storedItems]), empty where it keeps them as they are, and `constraint`,
 *     the statements that make the marker's uniqueness constraint after `prepare`.
 * - The same request with `stampParameters: {"storeId": …, "assignedAt": …}`, `restamp: true` or
 *   `markerParameters: {"scope": …, "version": …, "items": …, "appliedAt": <ms>}` is answered `{"parameters": {…}}`, what
 *   the stamp's `assignIfAbsent`, its `restampLayout` or the marker's `merge` binds ([StoreStamp.assignParameters],
 *   [StoreStamp.restampParameters], [MarkerStatements.mergeParameters]), so a host binds them as drivine4j does.
 * - On Oracle, the same request with `lowering: {"value": "<SQL>", "casingStored": …}` is answered `{"lowering": "<SQL>"}`,
 *   the CLOB `value` lowered as compiled `toLower()` lowers it, by `<graph>_lower` where `casingStored`, else by the lowering
 *   written out; with `"into": "<variable>"` too, the PL/SQL statement that sets that CLOB variable to it ([OracleDdl.lowered],
 *   [OracleDdl.loweredInto], liberation-data/drivine-cypher-spec#919). A library's fill of the lowercased copies and its write
 *   block lower by it, so they never write the lowering themselves.
 *
 * A request that gives more than one of `stampParameters`, `restamp`, `markerParameters` and `lowering` is an error.
 */
@DrivineInternalApi
internal object StoreJson {

    const val KIND = "storeStatements"

    /** The answer to [tree], a request that gives [KIND]. */
    fun answer(tree: ObjectNode): String = try {
        val given = tree[KIND] as? ObjectNode ?: throw IllegalArgumentException("A $KIND request gives {\"store\": …, \"graph\": …}.")
        val ddl = ddl(given)
        // One set of parameters a request: one that gives two would have the other read past.
        if (PARAMETER_SETS.count { given.has(it) } > 1) {
            throw IllegalArgumentException("A $KIND request gives one of ${PARAMETER_SETS.dropLast(1).joinToString()} and ${PARAMETER_SETS.last()}.")
        }
        when {
            given.has("stampParameters") -> parameters(stampParameters(ddl, given["stampParameters"]))
            given.has("restamp") -> {
                require(given["restamp"]!!.let { it.isBoolean && it.booleanValue() }) { "restamp is true where it is given." }
                parameters(StoreStamp.restampParameters(StoreStamp.engine(ddl)))
            }
            given.has("markerParameters") -> parameters(markerParameters(ddl, given["markerParameters"]))
            given.has("lowering") -> lowering(ddl, given["lowering"])
            else -> statements(ddl)
        }
    } catch (e: Exception) {
        // As every other request answers a failure: a host is answered, never thrown at.
        CompileJson.error(e.message ?: e.toString())
    }

    /** The store [given] names, `{"store": …, "graph": …}`, as every request of a store reads it. */
    internal fun ddl(given: ObjectNode, kind: String = KIND): StoreDdl {
        val store = given["store"]?.takeIf { it.isTextual }?.textValue()
            ?: throw IllegalArgumentException("A $kind request names its store, one of ${STORES.joinToString(", ")}.")
        fun graph(): String = given["graph"]?.takeIf { it.isTextual }?.textValue()
            ?: throw IllegalArgumentException("A $kind request on $store names its graph.")
        return when (store) {
            "postgres" -> PostgresDdl(graph())
            "oracle" -> OracleDdl(graph())
            "sqlite" -> SqliteDdl(graph())
            "neo4j" -> Neo4jDdl
            "memgraph" -> MemgraphDdl()
            "falkordb" -> FalkorDbDdl
            else -> throw IllegalArgumentException("No store $store: ${STORES.joinToString(", ")}.")
        }
    }

    private fun statements(ddl: StoreDdl): String {
        val engine = StoreStamp.engine(ddl)
        val stamp = StoreStampStatements.of(ddl)
        val marker = MarkerStatements.of(ddl)
        val answer = linkedMapOf<String, Any?>("engine" to engine, "layout" to StoreLayout.current(engine))
        when (ddl) {
            is PostgresDdl -> {
                answer["ddl"] = ddl.ddl; answer["ensuring"] = ddl.ensuring
                answer["storedFunctions"] = linkedMapOf(
                    "probes" to PostgresFunctionProbes.probes(ddl.name),
                    "functions" to PostgresFunctionProbes.functions(ddl.name),
                    "noFunction" to PostgresFunctionProbes.NO_FUNCTION,
                )
                answer["session"] = linkedMapOf("options" to PostgresSession.OPTIONS, "statements" to PostgresSession.STATEMENTS)
            }
            is OracleDdl -> {
                answer["ddl"] = ddl.ddl; answer["ensuring"] = ddl.ensuring; answer["functions"] = ddl.functions; answer["versions"] = ddl.versions
                answer["storedFunctions"] = linkedMapOf(
                    "probes" to OracleFunctionProbes.probes(ddl.name),
                    "functions" to OracleFunctionProbes.functions(ddl.name),
                    "noFunction" to OracleFunctionProbes.NO_FUNCTION,
                )
                answer["session"] = OracleSession.STATEMENTS
                answer["labelled"] = ddl.labelledIndexesQuery()
            }
            is SqliteDdl -> {
                answer["ddl"] = ddl.ddl; answer["ensuring"] = null; answer["indexes"] = ddl.openIndexes; answer["indexesMade"] = ddl.indexesMade
                // The write floor, raised before a statement that may write a moment in a time zone by name (#255).
                answer["raiseFloor"] = ddl.raiseFloor
            }
            else -> {}
        }
        LayoutGate.declaration(ddl)?.let { declaration -> answer["gate"] = linkedMapOf("declaration" to declaration, "refusals" to LayoutGate.refusals(ddl)) }
        answer["stamp"] = linkedMapOf(
            "prepare" to stamp.prepare, "assignIfAbsent" to stamp.assignIfAbsent, "readStamps" to stamp.readStamps,
            "foreignNodes" to stamp.foreignNodes, "restampLayout" to stamp.restampLayout, "layoutObjects" to stamp.layoutObjects,
            "constraint" to constraint(ddl, StoreStamp.CONSTRAINT),
        )
        answer["marker"] = linkedMapOf(
            "prepare" to marker.prepare,
            "read" to MARKER_PROPERTIES.associateWith(marker::read),
            "merge" to marker.merge, "deleteAllButNewest" to marker.deleteAllButNewest, "delete" to marker.delete, "scopes" to marker.scopes,
            "itemsMark" to marker.storedItems(""),
            "constraint" to constraint(ddl, SchemaMarker.CONSTRAINT),
        )
        return PlanJson.writePlain(answer)
    }

    /**
     * The statements that make [spec], the stamp's or the marker's uniqueness constraint, on the store [ddl] makes, after its
     * `prepare`: each a text, or a store's native command as `{"native": [<arg>, …]}` (FalkorDB's), as a plan's action writes one.
     */
    private fun constraint(ddl: StoreDdl, spec: org.drivine.schema.UniquenessConstraintSpec): List<Any> {
        val made = ddl.createConstraint(spec.made()).map {
            when (it) {
                is org.drivine.cypher.store.ddl.DdlStatement.Text -> it.statement
                is org.drivine.cypher.store.ddl.DdlStatement.Native -> mapOf("native" to it.args)
            }
        }
        // A SQL store's create makes the store first, as `prepare` does: those statements are left out, as `marker.yaml` pins them.
        val prefix: List<String> = when (ddl) {
            is PostgresDdl -> listOf(ddl.ensuring)
            is OracleDdl -> listOf(ddl.ensuring)
            is SqliteDdl -> ddl.ddl
            else -> emptyList()
        }
        check(made.take(prefix.size) == prefix) { "The constraint's create on ${StoreStamp.engine(ddl)} doesn't make the store first" }
        return made.drop(prefix.size)
    }

    private fun stampParameters(ddl: StoreDdl, given: JsonNode?): Map<String, Any?> {
        fun text(name: String) = given?.get(name)?.takeIf { it.isTextual }?.textValue()
            ?: throw IllegalArgumentException("stampParameters gives $name as text.")
        return StoreStamp.assignParameters(text("storeId"), text("assignedAt"), StoreStamp.engine(ddl))
    }

    private fun markerParameters(ddl: StoreDdl, given: JsonNode?): Map<String, Any?> {
        require(given is ObjectNode) { "markerParameters gives {\"scope\": …, \"version\": …, \"items\": …, \"appliedAt\": …}." }
        val scope = given["scope"]?.takeIf { it.isTextual }?.textValue() ?: throw IllegalArgumentException("markerParameters gives scope as text.")
        val version = given["version"]?.takeUnless { it.isNull }?.let { it.textValue() ?: throw IllegalArgumentException("markerParameters gives version as text or null.") }
        val items = given["items"]?.takeIf { it.isTextual }?.textValue() ?: throw IllegalArgumentException("markerParameters gives items as text.")
        val appliedAt = CompileJson.wholeNumber(given["appliedAt"])
            ?: throw IllegalArgumentException("markerParameters gives appliedAt as a whole number of milliseconds.")
        return MarkerStatements.of(ddl).mergeParameters(scope, version, items, appliedAt)
    }

    /**
     * The answer to a request's `lowering`, `{"value": "<SQL>", "casingStored": true|false, "into": "<variable>"}`, on Oracle:
     * `{"lowering": "<SQL>"}`, the CLOB `value` lowered as compiled `toLower()` lowers it ([OracleDdl.lowered]), or with `into`
     * the PL/SQL statement that sets that variable to it ([OracleDdl.loweredInto]).
     */
    private fun lowering(ddl: StoreDdl, given: JsonNode?): String {
        require(ddl is OracleDdl) { "lowering is asked of an Oracle store." }
        require(given is ObjectNode) { "lowering gives {\"value\": …, \"casingStored\": …}, and \"into\" where it is a statement." }
        val value = given["value"]?.takeIf { it.isTextual }?.textValue() ?: throw IllegalArgumentException("lowering gives value as SQL text.")
        val stored = given["casingStored"]?.takeIf { it.isBoolean }?.booleanValue() ?: throw IllegalArgumentException("lowering gives casingStored as true or false.")
        val into = given["into"]?.takeUnless { it.isNull }?.let { it.textValue() ?: throw IllegalArgumentException("lowering gives into as a variable's name, or leaves it out.") }
        return PlanJson.writePlain(mapOf("lowering" to if (into == null) ddl.lowered(value, stored) else ddl.loweredInto(into, value, stored)))
    }

    private fun parameters(parameters: Map<String, Any?>): String =
        PlanJson.writePlain(mapOf("parameters" to parameters))

    private val PARAMETER_SETS = listOf("stampParameters", "restamp", "markerParameters", "lowering")

    private val STORES = listOf("postgres", "oracle", "sqlite", "neo4j", "memgraph", "falkordb")

    /** The marker's properties a host reads, each by [MarkerStatements.read]. */
    private val MARKER_PROPERTIES = listOf(SchemaMarker.VERSION, SchemaMarker.ITEMS)
}
