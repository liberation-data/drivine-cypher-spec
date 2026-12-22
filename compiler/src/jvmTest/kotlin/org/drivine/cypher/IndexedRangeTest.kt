package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A range over a node's property is read from its SQLite range index, and ordered by it where the condition fixes the
 * property's kind, so keyset paging reads a page, not the label (liberation-data/drivine-cypher-spec#917); and each answer
 * is the one a scan gives: writes.yaml's "Ranges and orders of a property of every kind", with the index and without.
 */
class IndexedRangeTest {

    private val case = ObjectMapper(YAMLFactory()).readTree(File("../writes.yaml"))["cases"].first { it["name"].asText() == "Ranges and orders of a property of every kind" }
    private val json = ObjectMapper()

    /** The case's steps on [store], each step's rows as JSON, as the store gives them. */
    private fun rows(store: SqliteStore): List<String> = case["steps"].map { step ->
        val parameters = step["parameters"]?.let { json.convertValue(it, Map::class.java) as Map<String, Any?> } ?: emptyMap()
        store.rows(step["cypher"].asText(), parameters).toString()
    }

    private fun expected(): List<String> = case["steps"].map { step -> step["rows"].map { json.writeValueAsString(it) }.toString() }

    @Test
    fun `each step gives Neo4j's rows, with the range index and without it`() {
        assertEquals(expected(), SqliteStore().use { rows(it) }, "without the index")
        assertEquals(expected(), SqliteStore().use { it.rangeIndex("CyWrite", "k"); rows(it) }, "with the index")
    }

    /** SQLite's plan for [cypher] over 2,000 nodes of `Msg` with range indexes on `id` and `n`, its lines joined. */
    private fun plan(cypher: String, parameters: Map<String, Any?>): String = SqliteStore().use { store ->
        store.run("UNWIND range(1, 2000) AS i CREATE (:Msg {id: 'm' + toString(1000000 + i), n: i})")
        store.rangeIndex("Msg", "id")
        store.rangeIndex("Msg", "n")
        store.execute("ANALYZE")
        val compiled = SqliteCypherCompiler(SqliteStore.GRAPH).compile(cypher, parameters)
        store.select("EXPLAIN QUERY PLAN ${compiled.sql}", compiled.parameters).joinToString(" / ") { it.last().toString() }
    }

    @Test
    fun `a range is read from the index, and ordered by it where the condition fixes the property's kind`() {
        for ((cypher, parameters) in listOf(
            "MATCH (n:Msg) WHERE n.id > \$v RETURN n.id ORDER BY n.id LIMIT 500" to mapOf("v" to "m1001000"),
            "MATCH (n:Msg) WHERE \$v < n.id RETURN n ORDER BY n.id DESC LIMIT 5" to mapOf("v" to "m1001000"),
            "MATCH (n:Msg) WHERE n.n >= \$lo AND n.n < \$hi RETURN n.id ORDER BY n.n" to mapOf("lo" to 10, "hi" to 20),
        )) {
            val plan = plan(cypher, parameters)
            assertTrue(Regex("SEARCH n1 USING INDEX g_ix2_Msg\\w+ \\(<expr>=\\? AND <expr>[<>]\\?").containsMatchIn(plan), "$cypher: $plan")
            assertFalse("TEMP B-TREE" in plan, "$cypher: $plan")
        }
    }

    @Test
    fun `under OR or NOT, or with no condition, the order is not the index's, and a range under OR is not read from it`() {
        assertTrue("SCAN n1" in plan("MATCH (n:Msg) WHERE n.n > 5 OR n.id = 'x' RETURN n.id", emptyMap()))
        assertTrue("TEMP B-TREE FOR ORDER BY" in plan("MATCH (n:Msg) RETURN n.id ORDER BY n.id LIMIT 5", emptyMap()))
        assertTrue("TEMP B-TREE FOR ORDER BY" in plan("MATCH (n:Msg) WHERE NOT n.id > \$v RETURN n.id ORDER BY n.id LIMIT 5", mapOf("v" to "m")))
        // An OPTIONAL MATCH's condition fixes no kind of the rows it passes: one it finds nothing for has the property null.
        assertTrue("TEMP B-TREE FOR ORDER BY" in plan("MATCH (m:Msg {id: 'm1000001'}) OPTIONAL MATCH (n:Msg) WHERE n.id > \$v RETURN n.id ORDER BY n.id LIMIT 5", mapOf("v" to "m1001000")))
    }
}
