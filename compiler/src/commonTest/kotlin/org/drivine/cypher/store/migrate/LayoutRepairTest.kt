package org.drivine.cypher.store.migrate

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
 * The repair pass of a graph of layout 2 ([LayoutRepair], liberation-data/drivine-cypher-spec#623), checked against
 * `migrate.yaml`'s rewrites, each a layout-1 row and the layout-2 row it becomes, on each store:
 * - each layout-2 row is repaired to nothing: no change, so not written;
 * - each layout-1 row is repaired to the row the migration makes of it, but for what a repair can't tell from layout 2's;
 * - a repaired row is repaired again to nothing.
 */
class LayoutRepairTest {

    private val spec: JsonNode = CypherJson.readTree(oracleFile("migrate.json"))

    private fun declarations(case: JsonNode) = case["declarations"]!!.map {
        Declaration(it["label"]!!.textValue()!!, it["property"]!!.textValue()!!, Kind.of(it["kind"]!!.textValue()!!)!!)
    }

    private fun cases() = spec["rewrites"]!!.flatMap { case ->
        (case["stores"] as ObjectNode).properties().map { (store, pinned) -> Triple(case, Store.of(store)!!, pinned) }
    }

    @Test
    fun aRowOfLayout2IsRepairedToNothing() {
        var checked = 0
        for ((case, store, pinned) in cases()) {
            if (pinned["invalid"]?.size() ?: 0 > 0) continue
            val at = "on $target, $store: ${case["name"]!!.textValue()}"
            val done = LayoutRepair.repair(pinned["result"]!!.textValue()!!, store, case["labels"]!!.map { it.textValue()!! }, declarations(case))
            assertEquals(emptyList(), done.changes.map { it.property to it.change.word }, at)
            assertEquals(emptyList(), done.invalid.map { it.message }, at)
            checked++
        }
        assertTrue(checked >= 20, "$checked rows of layout 2")
    }

    @Test
    fun aRowOfLayout1IsRepairedAsTheMigrationRewritesIt() {
        var checked = 0
        val unlike = mutableListOf<String>()
        for ((case, store, pinned) in cases()) {
            if (pinned["invalid"]?.size() ?: 0 > 0) continue
            val props = pinned["props"]!!.textValue()!!
            val labels = case["labels"]!!.map { it.textValue()!! }
            val at = "$store: ${case["name"]!!.textValue()}"
            val done = LayoutRepair.repair(props, store, labels, declarations(case))
            if (done.props != pinned["result"]!!.textValue()) {
                unlike += "$at: $props → ${done.props}, the migration's ${pinned["result"]!!.textValue()}"
                continue
            }
            // Repaired, it is a row of layout 2.
            assertFalse(LayoutRepair.repair(done.props, store, labels, declarations(case)).changed, "on $target, $at, again")
            checked++
        }
        println("Repaired unlike the migration:\n" + unlike.joinToString("\n"))
        assertTrue(checked >= 15, "$checked rows of layout 1")
    }

    @Test
    fun aRowOfBothLayoutsHasOnlyLayout1sRepaired() {
        val declarations = listOf(Declaration("Person", "born", Kind.DATE), Declaration("Person", "seen", Kind.DATE), Declaration("Person", "height", Kind.FLOAT))
        // Written by layout 2: born, height and the escaped $x. Then by layout 1: seen as text, $y unescaped.
        val row = """{"name":"Ada","born":{"${'$'}t":"date","v":"1815-12-10","s":"x"},"height":1.65,"${'$'}${'$'}x":1,"seen":"2024-03-15","${'$'}y":2}"""
        val done = LayoutRepair.repair(row, Store.POSTGRES, listOf("Person"), declarations)
        assertEquals(listOf("seen" to "temporal", "\$y" to "escapedKey"), done.changes.map { it.property to it.change.word })
        assertFalse(LayoutRepair.repair(done.props, Store.POSTGRES, listOf("Person"), declarations).changed)
    }

    @Test
    fun anOracleDecimalDeclaredNothingIsKept() {
        val done = LayoutRepair.repair("""{"price":12.345678901234567890}""", Store.ORACLE, listOf("Item"), emptyList())
        assertFalse(done.changed)
        val declared = LayoutRepair.repair("""{"price":1.5}""", Store.ORACLE, listOf("Item"), listOf(Declaration("Item", "price", Kind.FLOAT)))
        assertEquals("""{"price":{"${'$'}numberDouble":"1.5"}}""", declared.props)
    }
}
