package org.drivine.cypher.store.migrate

import org.drivine.cypher.api.CompileJson
import org.drivine.cypher.api.Store
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.json.ObjectNode
import org.drivine.cypher.number.oracleFile
import org.drivine.cypher.number.target
import org.drivine.cypher.store.migrate.LayoutMigration.Declaration
import org.drivine.cypher.store.migrate.LayoutMigration.Kind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The repair of a graph already of layout 2 ([LayoutRepair], liberation-data/drivine-cypher-spec#623), on each target, as
 * `migrate.yaml` pins it:
 * - each of `repairs`, store by store, through [LayoutRepair.repair] and through the JSON request `{"repairRow": …}`, gives the
 *   text, the changes and the invalid values the case pins, exactly, and its result is repaired again to no change;
 * - each of `rewrites`' layout-2 results is repaired to no change, so a graph layout 2 wrote is never written;
 * - each of `rewrites`' layout-1 rows is repaired to the migration's result, but those `repairKeeps` names, which read the
 *   same in both layouts.
 */
class LayoutRepairTest {

    private val spec: JsonNode = CypherJson.readTree(oracleFile("migrate.json"))

    private fun declarations(case: JsonNode) = case["declarations"]!!.map {
        Declaration(it["label"]!!.textValue()!!, it["property"]!!.textValue()!!, Kind.of(it["kind"]!!.textValue()!!)!!)
    }

    private fun labels(case: JsonNode) = case["labels"]!!.map { it.textValue()!! }

    /** Each case of [section], store by store. */
    private fun cases(section: String) = spec[section]!!.flatMap { case ->
        (case["stores"] as ObjectNode).properties().map { (store, pinned) -> Triple(case, store, pinned) }
    }

    /** The rewrites `repairKeeps` names, each as its name and store. */
    private val keeps: Set<Pair<String, String>> = spec["repairKeeps"]!!.flatMap { keep ->
        keep["stores"]!!.map { keep["rewrite"]!!.textValue()!! to it.textValue()!! }
    }.toSet()

    @Test
    fun eachRowIsRepairedAsMigrateYamlPins() {
        var checked = 0
        for ((case, store, pinned) in cases("repairs")) {
            val at = "on $target, $store: ${case["name"]!!.textValue()}"
            val done = LayoutRepair.repair(pinned["props"]!!.textValue()!!, Store.of(store)!!, labels(case), declarations(case))
            assertEquals(pinned["result"]?.textValue(), done.props, at)
            val changes = pinned["changes"]?.map { it["property"]!!.textValue() to it["change"]!!.textValue() }.orEmpty()
            assertEquals(changes, done.changes.map { it.property to it.change.word }, "$at: the changes")
            val invalid = pinned["invalid"]?.map { listOf(it["property"], it["kind"], it["value"], it["message"]).map { v -> v!!.textValue() } }.orEmpty()
            assertEquals(invalid, done.invalid.map { listOf(it.property, it.kind.word, it.value, it.message) }, "$at: the invalid values")
            assertEquals(changes.isNotEmpty(), done.changed, "$at: whether it is to be written")
            assertFalse(LayoutRepair.repair(done.props, Store.of(store)!!, labels(case), declarations(case)).changed, "$at: repaired again")
            checked++
        }
        assertTrue(checked >= 20, "migrate.yaml has $checked repairs")
    }

    @Test
    fun theJsonRequestAnswersEachRowAlike() {
        for ((case, store, pinned) in cases("repairs")) {
            val request = ObjectNode().apply {
                set<JsonNode>("repairRow", pinned["props"]!!)
                put("store", store)
                set<JsonNode>("labels", case["labels"]!!)
                set<JsonNode>("declarations", case["declarations"]!!)
            }
            val answer = CypherJson.readTree(CompileJson.compile(CypherJson.writeValueAsString(request)))
            val at = "on $target, $store: ${case["name"]!!.textValue()}"
            assertEquals(CypherJson.writeValueAsString(CypherJson.readTree(pinned["result"]!!.textValue()!!)), CypherJson.writeValueAsString(answer["value"]!!), at)
            fun rows(node: JsonNode?, vararg keys: String) = node?.map { row -> keys.map { row[it]?.textValue() } }.orEmpty()
            assertEquals(rows(pinned["changes"], "property", "change"), rows(answer["changes"], "property", "change"), "$at: the changes")
            assertEquals((pinned["changes"]?.size() ?: 0) > 0, answer["changed"]!!.booleanValue(), "$at: changed")
            assertEquals(rows(pinned["invalid"], "property", "kind", "value", "message"), rows(answer["invalid"], "property", "kind", "value", "message"), "$at: the invalid values")
        }
    }

    @Test
    fun aRowOfLayout2IsRepairedToNothing() {
        var checked = 0
        for ((case, store, pinned) in cases("rewrites")) {
            val at = "on $target, $store: ${case["name"]!!.textValue()}"
            val done = LayoutRepair.repair(pinned["result"]!!.textValue()!!, Store.of(store)!!, labels(case), declarations(case))
            assertEquals(emptyList(), done.changes.map { it.property to it.change.word }, at)
            assertEquals(pinned["result"]!!.textValue(), done.props, at)
            // A value the migration kept, not of its kind, is named again, and kept again.
            assertEquals(pinned["invalid"]?.map { it["property"]!!.textValue() }.orEmpty(), done.invalid.map { it.property }, "$at: the invalid values")
            checked++
        }
        assertTrue(checked >= 20, "$checked rows of layout 2")
    }

    @Test
    fun aRowOfLayout1IsRepairedAsTheMigrationRewritesItButWhereRepairKeepsSays() {
        val unlike = mutableSetOf<Pair<String, String>>()
        for ((case, store, pinned) in cases("rewrites")) {
            val done = LayoutRepair.repair(pinned["props"]!!.textValue()!!, Store.of(store)!!, labels(case), declarations(case))
            if (done.props != pinned["result"]!!.textValue()) unlike += case["name"]!!.textValue()!! to store
        }
        assertEquals(keeps, unlike, "on $target: the rewrites a repair keeps, as repairKeeps names them")
    }

    @Test
    fun aPropertyDeclaredTwoKindsIsKeptAsItWasAndNamed() {
        val declarations = listOf(Declaration("N", "d", Kind.of("date")!!), Declaration("N", "d", Kind.of("float")!!))
        for (store in listOf(Store.POSTGRES, Store.ORACLE, Store.SQLITE)) {
            val done = LayoutRepair.repair("""{"d":"2024-03-15"}""", store, listOf("N"), declarations)
            assertEquals("""{"d":"2024-03-15"}""", done.props, "on $target, $store")
            assertFalse(done.changed, "on $target, $store")
            assertEquals(listOf("d"), done.invalid.map { it.property }, "on $target, $store")
            assertEquals("A node of the labels N has d declared date and float: it is kept as it was.", done.invalid.single().message, "on $target, $store")
        }
    }
}
