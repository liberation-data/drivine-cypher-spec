package org.drivine.cypher

import org.drivine.cypher.api.Store
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.json.ObjectNode
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.cypher.store.marker.SqliteStoreStampStatements
import org.drivine.cypher.store.migrate.LayoutMigration.Declaration
import org.drivine.cypher.store.migrate.LayoutMigration.Kind
import org.drivine.cypher.store.migrate.LayoutRepair
import org.drivine.cypher.store.migrate.MigrationStatements
import org.drivine.cypher.store.migrate.RepairStatements
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * SQLite's read of the rows a repair pass may change ([RepairStatements.readSuspects], liberation-data/drivine-cypher-spec#623),
 * on a real SQLite: of `migrate.yaml`'s rows, its rewrites' of layout 1 and of layout 2 and its repairs', every row
 * [LayoutRepair.repair] changes is among them, and no result, a row of layout 2, is.
 */
class SqliteRepairSuspectsTest {

    private val ddl = SqliteDdl("drivine")
    private val statements = MigrationStatements.of(ddl)

    private fun suspects(rows: List<Pair<List<String>, String>>, declarations: List<Declaration>): Set<Int> = SqliteHost.connection().use { c ->
        c.createStatement().use { it.execute(SqliteStoreStampStatements(ddl).prepare) }
        rows.forEach { (labels, props) ->
            c.prepareStatement("INSERT INTO drivine_node (labels, props) VALUES (?, ?)").use {
                it.setString(1, CypherJson.writeValueAsString(labels)); it.setString(2, props); it.executeUpdate()
            }
        }
        val sql = RepairStatements.readSuspects(statements, MigrationStatements.Table.NODES, declarations)
            .replace("\$after", "0").replace("\$limit", "100000")
        c.createStatement().use { s ->
            s.executeQuery(sql).use { r -> generateSequence { if (r.next()) CypherJson.readTree(r.getString(1))["id"]!!.longValue().toInt() - 1 else null }.toSet() }
        }
    }

    @Test
    fun everyRowARepairChangesIsRead() {
        val spec = CypherJson.readTree(org.drivine.cypher.number.oracleFile("migrate.json"))
        var changed = 0
        var extra = 0
        for (case in spec["rewrites"]!! + spec["repairs"]!!) {
            val pinned = (case["stores"] as ObjectNode)["sqlite"] ?: continue
            if (pinned["invalid"]?.size() ?: 0 > 0) continue
            val labels = case["labels"]!!.map { it.textValue()!! }
            val declarations = case["declarations"]!!.map { Declaration(it["label"]!!.textValue()!!, it["property"]!!.textValue()!!, Kind.of(it["kind"]!!.textValue()!!)!!) }
            val rows = listOf(labels to pinned["props"]!!.textValue()!!, labels to pinned["result"]!!.textValue()!!)
            val read = suspects(rows, declarations)
            rows.forEachIndexed { i, (_, props) ->
                val repaired = LayoutRepair.repair(props, Store.SQLITE, labels, declarations).changed
                if (repaired) { changed++; assertTrue(i in read, "${case["name"]!!.textValue()}: $props is changed by a repair but not read") }
                else if (i in read) extra++
                // The result, a row of layout 2, is never read: R4's other half.
                if (i == 1) assertTrue(i !in read, "${case["name"]!!.textValue()}: $props, of layout 2, is read")
            }
        }
        println("SQLite: $changed rows a repair changes, each read; $extra read and not changed")
        assertTrue(changed >= 5, "$changed rows changed")
    }

    @Test
    fun aGraphOfLayout2IsReadAsNothingAndItsRowsOfLayout1Are() {
        val declarations = listOf(Declaration("Person", "born", Kind.DATE), Declaration("Person", "height", Kind.FLOAT), Declaration("Doc", "blob", Kind.BYTES))
        val rows = listOf(
            listOf("Person") to """{"name":"Ada","born":{"${'$'}t":"date","v":"1815-12-10","s":"k"},"height":1.65,"${'$'}${'$'}x":{"${'$'}${'$'}y":1,"d":[{"${'$'}t":"date","v":"2024-01-01","s":"k"}]}}""",
            listOf("Person") to """{"name":"Bo","born":"1815-12-10"}""",
            listOf("Person") to """{"name":"Cy","height":2}""",
            listOf("Person") to """{"name":"Di","height":[1.5,2]}""",
            listOf("Person") to """{"name":"Ed","${'$'}x":1}""",
            listOf("Person") to """{"name":"Fa","m":{"${'$'}y":1}}""",
            listOf("Person") to """{"name":"Gu","${'$'}t":1}""",
            listOf("Person") to """{"name":"Ha","m":{"${'$'}t":1}}""",
            listOf("Doc") to """{"blob":"AQL/"}""",
            listOf("Doc") to """{"blob":[1,2,255]}""",
            listOf("Doc") to """{"blob":[1,2,-1]}""",
            listOf("Robot") to """{"born":"1815-12-10","height":2}""",
        )
        assertEquals((1..9).toSet(), suspects(rows, declarations))
    }

    @Test
    fun anInfinityLayout1WroteAsTextInAPropertyDeclaredAFloatIsRead() {
        // Layout 1 saved the infinities as texts; layout 2 holds one as the number SQLite writes for it.
        val declarations = listOf(Declaration("Reading", "h", Kind.FLOAT))
        val rows = listOf(
            listOf("Reading") to """{"h":"Infinity"}""",
            listOf("Reading") to """{"h":[1.5,"-Infinity"]}""",
            listOf("Reading") to """{"h":1.5}""",
        )
        rows.take(2).forEach { assertTrue(LayoutRepair.repair(it.second, Store.SQLITE, it.first, declarations).changed, it.second) }
        assertEquals(setOf(0, 1), suspects(rows, declarations))
    }

    @Test
    fun aDeclaredPropertyOfOneDollarIsReadUnderTheNameLayout2HoldsItBy() {
        // The user's `$at`, held `$$at`: a text in it is layout 1's, which the repair re-encodes.
        val declarations = listOf(Declaration("Person", "\$at", Kind.DATE))
        val rows = listOf(
            listOf("Person") to """{"${'$'}${'$'}at":"1815-12-10"}""",
            listOf("Person") to """{"${'$'}${'$'}at":{"${'$'}t":"date","v":"1815-12-10","s":"k"}}""",
        )
        assertTrue(LayoutRepair.repair(rows[0].second, Store.SQLITE, rows[0].first, declarations).changed)
        assertEquals(setOf(0), suspects(rows, declarations))
    }

    @Test
    fun aKeyDollarTAtAnyDepthIsReadWhereItsObjectIsNoTag() {
        val d = "${'$'}"
        val rows = listOf(
            listOf("P") to """{"b":{"${d}t":"date","v":"2024-01-01","s":"k"}}""",
            listOf("P") to """{"d":[{"${d}t":"date","v":"2024-01-01","s":"k"},{"${d}t":"datetime","v":"2024-01-01T00:00:00Z","s":"k"}]}""",
            listOf("P") to """{"m":{"${d}t":"foo"}}""",
            listOf("P") to """{"m":{"${d}t":"date"}}""",
            listOf("P") to """{"m":[{"${d}t":"date","v":1}]}""",
            listOf("P") to """{"m":{"${d}${d}t":1}}""",
            listOf("P") to """{"x":1,"m":{"v":"2024-01-01","s":"k","${d}t":"date"}}""",
            listOf("P") to """{"m":{"a":{"${d}t":"nope","v":"x"}}}""",
            listOf("P") to """{"m":{"${d}t":["date"],"v":"x"}}""",
        )
        // The same rows Oracle's and Postgres's reads are checked on, in each library's store tests: a tag is never read.
        assertEquals(setOf(2, 3, 4, 7, 8), suspects(rows, emptyList()))
        rows.forEachIndexed { i, (labels, props) ->
            assertEquals(i in setOf(2, 3, 4, 7, 8), LayoutRepair.repair(props, Store.SQLITE, labels, emptyList()).changed, props)
        }
    }
}
