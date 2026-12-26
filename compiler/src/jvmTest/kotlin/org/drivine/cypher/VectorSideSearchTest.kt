package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Refusal
import org.drivine.cypher.api.SearchStore
import org.drivine.cypher.api.VectorIndex
import org.drivine.cypher.api.VectorPlan
import org.drivine.cypher.api.VectorRequest
import org.drivine.cypher.api.VectorSearch
import org.drivine.cypher.store.ddl.CatalogItem
import org.drivine.cypher.store.ddl.DdlStatement
import org.drivine.schema.SchemaItemKind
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

    @Test
    fun `a store whose vector index is a record of form 2 has its side table built in place, and its search finds what it found`() {
        SqliteStore().use { store ->
            (1L..200L).forEach { insert(store, it, "[\"Doc\"]", embedding()) }
            val spec = VectorIndexSpec("Doc", "embedding", dimensions, SimilarityFunction.COSINE)
            // As a version before #834 made it: the record alone, of form 2.
            store.sql("""INSERT INTO g_schema (kind, label, properties, name, object_name, details) VALUES ('VECTOR_INDEX', 'Doc', '["embedding"]', '${spec.effectiveName}', NULL, '{"form": 2, "dimensions": $dimensions, "similarity": "COSINE"}')""")
            val vector = embedding()
            val before = search(store, plan(null, SimilarityFunction.COSINE, 10), vector)
            val found = CatalogItem(SchemaItemKind.VECTOR_INDEX, "Doc", listOf("embedding"), spec.effectiveName)
            SqliteDdl("g").builtInPlace(spec, found)!!.forEach { store.sql((it as DdlStatement.Text).statement) }
            assertEquals(listOf(listOf(spec.effectiveName, side, "{\"form\":3,\"dimensions\":$dimensions,\"similarity\":\"COSINE\"}")),
                store.sql("SELECT name, object_name, details FROM g_schema WHERE kind = 'VECTOR_INDEX'"))
            val indexed = plan(side, SimilarityFunction.COSINE, 10)
            assertEquals(listOf(listOf("1")), store.sql(indexed.behind!!))
            indexed.catchUp.forEach { store.sql(it) }
            assertEquals(listOf(listOf("200")), store.sql("SELECT count(*) FROM $side"))
            assertAlike(before, search(store, indexed, vector), "built in place")
            // Run again, as a second process's ensure would: nothing changes.
            SqliteDdl("g").builtInPlace(spec, found)!!.forEach { store.sql((it as DdlStatement.Text).statement) }
            assertEquals(listOf(listOf("0")), store.sql(indexed.behind!!))
        }
    }

    @Test
    fun `a node whose embedding of the index's size isn't all numbers is no hit, queued or packed`() {
        for (similarity in SimilarityFunction.entries) SqliteStore().use { store ->
            (1L..5L).forEach { insert(store, it, "[\"Doc\"]", embedding()) }
            insert(store, 6, "[\"Doc\"]", List(dimensions) { if (it == 3) "a" else 1.0 })
            insert(store, 7, "[\"Doc\"]", List(dimensions) { if (it == 3) null else 1.0 })
            SqliteDdl("g").createIndex(VectorIndexSpec("Doc", "embedding", dimensions, similarity), null)
                .forEach { store.sql((it as DdlStatement.Text).statement) }
            val indexed = plan(side, similarity, 20)
            val vector = embedding()
            fun hits() = store.select(indexed.sql!!, indexed.parameters + (indexed.vector!! to json.writeValueAsString(vector)))
                .map { (it[0] as Number).toLong() to it[4] }
            val queued = hits()
            assertEquals((1L..5L).toList(), queued.map { it.first }.sorted(), "$similarity, queued: $queued")
            indexed.catchUp.forEach { store.sql(it) }
            assertEquals((1L..5L).toList(), hits().map { it.first }.sorted(), "$similarity, packed")
        }
    }

    @Test
    fun `a vector of another size than the index's measures each node's JSON, as Postgres measures past its index`() {
        SqliteStore().use { store ->
            (1L..20L).forEach { insert(store, it, "[\"Doc\"]", embedding()) }
            insert(store, 21, "[\"Doc\"]", listOf(1.0, 2.0))
            insert(store, 22, "[\"Doc\"]", listOf(2.0, 1.0))
            SqliteDdl("g").createIndex(VectorIndexSpec("Doc", "embedding", dimensions, SimilarityFunction.COSINE), null)
                .forEach { store.sql((it as DdlStatement.Text).statement) }
            fun twoPlan(table: String?) = VectorSearch.plan(
                SearchStore.SQLITE, GraphOptions("g"),
                VectorRequest(listOf("Doc"), "embedding", SimilarityFunction.COSINE, topK = 5, size = 2, index = VectorIndex(dimensions = dimensions, table = table)),
            ) as VectorPlan
            val through = twoPlan(side)
            assertEquals(null, through.behind)
            assertEquals(emptyList(), through.catchUp)
            assertEquals(twoPlan(null).sql, through.sql)
            assertEquals(listOf(21L, 22L), search(store, through, listOf(1.0, 2.0)).map { it.first })
        }
    }

    @Test
    fun `a partition's search reads the partition label's side table, and its catch-up packs that label's nodes`() {
        SqliteStore().use { store ->
            (1L..60L).forEach { insert(store, it, if (it % 2 == 0L) "[\"Doc\",\"TenantA\"]" else "[\"Doc\",\"TenantB\"]", embedding()) }
            SqliteDdl("g").createIndex(VectorIndexSpec("TenantA", "embedding", dimensions, SimilarityFunction.COSINE), null)
                .forEach { store.sql((it as DdlStatement.Text).statement) }
            val tenant = SqliteDdl("g").vectors("TenantA", "embedding")
            fun partitioned(table: String?) = VectorSearch.plan(
                SearchStore.SQLITE, GraphOptions("g"),
                VectorRequest(listOf("Doc"), "embedding", SimilarityFunction.COSINE, topK = 8, size = dimensions, partitionLabel = "TenantA",
                    index = VectorIndex(dimensions = dimensions, table = table)),
            ) as VectorPlan
            val vector = embedding()
            val byJson = search(store, partitioned(null), vector)
            assertTrue(byJson.all { it.first % 2 == 0L }, "$byJson")
            val indexed = partitioned(tenant)
            assertAlike(byJson, search(store, indexed, vector), "a partition, every node queued")
            indexed.catchUp.forEach { store.sql(it) }
            assertEquals(listOf(listOf("30")), store.sql("SELECT count(*) FROM $tenant"))
            assertAlike(byJson, search(store, indexed, vector), "a partition, caught up")
        }
    }

    @Test
    fun `a property whose name begins with a dollar is packed and searched at the key it is held under`() {
        SqliteStore().use { store ->
            // Store layout 2 holds `$e` under `$$e` (ValueLayout.escape).
            (1L..40L).forEach { nid ->
                store.execute("""INSERT INTO g_node (nid, labels, props) VALUES ($nid, '["Doc"]', '${json.writeValueAsString(mapOf("\$\$" + "e" to embedding()))}')""")
            }
            SqliteDdl("g").createIndex(VectorIndexSpec("Doc", "\$e", dimensions, SimilarityFunction.EUCLIDEAN), null)
                .forEach { store.sql((it as DdlStatement.Text).statement) }
            val dollar = SqliteDdl("g").vectors("Doc", "\$e")
            fun dollarPlan(table: String?) = VectorSearch.plan(
                SearchStore.SQLITE, GraphOptions("g"),
                VectorRequest(listOf("Doc"), "\$e", SimilarityFunction.EUCLIDEAN, topK = 5, size = dimensions, index = VectorIndex(dimensions = dimensions, table = table)),
            ) as VectorPlan
            val vector = embedding()
            val byJson = search(store, dollarPlan(null), vector)
            assertEquals(5, byJson.size)
            val indexed = dollarPlan(dollar)
            indexed.catchUp.forEach { store.sql(it) }
            assertEquals(listOf(listOf("40")), store.sql("SELECT count(*) FROM $dollar"))
            assertAlike(byJson, search(store, indexed, vector), "a dollar property, caught up")
        }
    }

    @Test
    fun `a side table that isn't a name Drivine makes is refused, and a blank one is none`() {
        assertEquals(Refusal("The vector index's side table 'g_v2_x; DROP TABLE g_node' isn't a name Drivine makes."), VectorSearch.plan(
            SearchStore.SQLITE, GraphOptions("g"),
            VectorRequest(listOf("Doc"), "embedding", SimilarityFunction.COSINE, topK = 3, size = dimensions,
                index = VectorIndex(dimensions = dimensions, table = "g_v2_x; DROP TABLE g_node")),
        ))
        // Another store reads no side table, and so refuses none.
        assertTrue(VectorSearch.plan(
            SearchStore.POSTGRES, GraphOptions("g"),
            VectorRequest(listOf("Doc"), "embedding", SimilarityFunction.COSINE, topK = 3, size = dimensions,
                index = VectorIndex(dimensions = dimensions, table = "not a name")),
        ) is VectorPlan)
        val blank = plan(" ", SimilarityFunction.COSINE, 3)
        assertEquals(plan(null, SimilarityFunction.COSINE, 3), blank)
    }
}
