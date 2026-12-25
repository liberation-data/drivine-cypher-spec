package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.SearchStore
import org.drivine.cypher.api.VectorIndex
import org.drivine.cypher.api.VectorPlan
import org.drivine.cypher.api.VectorRequest
import org.drivine.cypher.api.VectorSearch
import org.drivine.cypher.store.ddl.DdlStatement
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A nearest search on SQLite through the vector index's side table finds what the search of each node's JSON finds, each
 * score within 1e-6, as vector.yaml compares them (Neo4j's are 32-bit floats): before its catch-up, after it, and with nodes
 * written since that the table doesn't hold yet (drivine-cypher-spec#834).
 */
class VectorSideSearchTest {
    private val json = ObjectMapper()
    private val dimensions = 16
    private val random = Random(834)
    private fun embedding() = List(dimensions) { random.nextDouble(-1.0, 1.0) }
    private val side = SqliteDdl("g").vectors("Doc", "embedding")

    private fun plan(table: String?, similarity: SimilarityFunction, k: Int) = VectorSearch.plan(
        SearchStore.SQLITE, GraphOptions("g"),
        VectorRequest(listOf("Doc"), "embedding", similarity, topK = k, size = dimensions, index = VectorIndex(dimensions = dimensions, table = table)),
    ) as VectorPlan

    private fun search(store: SqliteStore, plan: VectorPlan, vector: List<Double>) =
        store.select(plan.sql!!, plan.parameters + (plan.vector!! to json.writeValueAsString(vector))).map { (it[0] as Number).toLong() to (it[4] as Number).toDouble() }

    private fun insert(store: SqliteStore, nid: Long, labels: String, embedding: Any?) =
        store.execute("""INSERT INTO g_node (nid, labels, props) VALUES ($nid, '$labels', '${json.writeValueAsString(mapOf("id" to nid, "embedding" to embedding))}')""")

    private fun assertAlike(byJson: List<Pair<Long, Double>>, bySide: List<Pair<Long, Double>>, what: String) {
        assertEquals(byJson.size, bySide.size, what)
        byJson.zip(bySide).forEach { (j, s) ->
            assertTrue(kotlin.math.abs(j.second - s.second) <= 1e-6, "$what: $j against $s")
        }
        // Of hits that score alike within 1e-6, either order: the set of nids, past ties, is the same.
        assertEquals(byJson.map { it.first }.toSet(), bySide.map { it.first }.toSet(), what)
    }

    @Test
    fun `the side table's search finds what the JSON's does, before and after its catch-up and beside nodes written since`() {
        for (similarity in SimilarityFunction.entries) SqliteStore().use { store ->
            (1L..300L).forEach { insert(store, it, "[\"Doc\"]", embedding()) }
            insert(store, 301, "[\"Doc\"]", List(dimensions) { 0.0 })
            insert(store, 302, "[\"Doc\"]", listOf(1.0, 2.0))
            insert(store, 303, "[\"Other\"]", embedding())
            insert(store, 304, "[\"Doc\"]", "text")
            SqliteDdl("g").createIndex(VectorIndexSpec("Doc", "embedding", dimensions, similarity), null)
                .forEach { store.sql((it as DdlStatement.Text).statement) }
            val vector = embedding()
            val byJson = search(store, plan(null, similarity, 10), vector)
            val indexed = plan(side, similarity, 10)
            assertAlike(byJson, search(store, indexed, vector), "$similarity, every node queued")
            assertEquals(listOf(listOf("1")), store.sql(indexed.behind!!))
            indexed.catchUp.forEach { store.sql(it) }
            assertEquals(listOf(listOf("0")), store.sql(indexed.behind!!))
            assertAlike(byJson, search(store, indexed, vector), "$similarity, caught up")
            // Written since: queued, measured by their JSON beside the packed ones.
            (305L..320L).forEach { insert(store, it, "[\"Doc\"]", embedding()) }
            store.execute("UPDATE g_node SET props = json_set(props, '$.embedding', json('${json.writeValueAsString(embedding())}')) WHERE nid = 7")
            assertEquals(listOf(listOf("1")), store.sql(indexed.behind!!))
            assertAlike(search(store, plan(null, similarity, 10), vector), search(store, indexed, vector), "$similarity, with nodes written since")
        }
    }
}
