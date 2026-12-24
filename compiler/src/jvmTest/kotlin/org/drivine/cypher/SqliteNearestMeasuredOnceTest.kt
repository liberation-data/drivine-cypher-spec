package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.api.AmongNeighbours
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.SearchStore
import org.drivine.cypher.api.VectorAmong
import org.drivine.cypher.api.VectorPlan
import org.drivine.cypher.api.VectorRequest
import org.drivine.cypher.api.VectorSearch
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import org.junit.jupiter.api.Test
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#949: on SQLite a nearest search measures each node once, however long its embedding.
 * SQLite 3.53 and later made the cosine's test of a length, an `EXISTS` over the embedding's items, a join, and with the
 * order and `LIMIT` in the same query worked the score out at each item: 300 nodes of 384 floats were measured 95,667 times.
 * Each search here runs on [SqliteStore] with a `drivine_similarity` that counts its calls, measuring as drivine4j's does,
 * and is held to one call a candidate and to the exact top k.
 */
@OptIn(org.drivine.DrivineInternalApi::class)
class SqliteNearestMeasuredOnceTest {

    private val dimensions = 384
    private val nodes = 240
    private val json = ObjectMapper()

    /** `drivine_similarity` as drivine4j's `SqliteSimilarityFunction` measures, counting each call. */
    private class Counting : org.sqlite.Function() {
        private val json = ObjectMapper()
        var calls = 0

        override fun xFunc() {
            calls++
            val a = value_text(0)?.let { vector(it) }
            val b = value_text(1)?.let { vector(it) }
            if (a == null || b == null || a.size != b.size) return result()
            val score = when (SimilarityFunction.valueOf(value_text(2)!!)) {
                SimilarityFunction.COSINE -> cosine(a, b)?.let { (1 + it) / 2 }
                SimilarityFunction.EUCLIDEAN -> 1 / (1 + a.indices.sumOf { (a[it] - b[it]) * (a[it] - b[it]) })
            }
            if (score == null) result() else result(score)
        }

        private fun vector(text: String): DoubleArray? {
            val node = json.readTree(text)
            if (!node.isArray || node.any { !it.isNumber }) return null
            return DoubleArray(node.size()) { node[it].doubleValue() }
        }
    }

    private val random = Random(949)
    private fun embedding(): List<Double> = List(dimensions) { random.nextDouble(-1.0, 1.0) }

    /** The embeddings of the Doc nodes of the vector's size, by nid; the store also holds one of no length, one of another size, and a node of another label. */
    private val embeddings: Map<Long, List<Double>> = (1L..nodes).associateWith { embedding() }
    private val zero = List(dimensions) { 0.0 }

    private fun store(indexes: List<VectorIndexSpec> = emptyList()): Pair<SqliteStore, Counting> {
        val store = SqliteStore(indexes)
        embeddings.forEach { (nid, e) ->
            store.execute("""INSERT INTO g_node (nid, labels, props) VALUES ($nid, '["Doc"]', '${json.writeValueAsString(mapOf("id" to nid, "embedding" to e))}')""")
        }
        store.execute("""INSERT INTO g_node (nid, labels, props) VALUES (${nodes + 1}, '["Doc"]', '${json.writeValueAsString(mapOf("id" to nodes + 1, "embedding" to zero))}')""")
        store.execute("""INSERT INTO g_node (nid, labels, props) VALUES (${nodes + 2}, '["Doc"]', '{"id":${nodes + 2},"embedding":[1.0,0.5]}')""")
        store.execute("""INSERT INTO g_node (nid, labels, props) VALUES (${nodes + 3}, '["Other"]', '${json.writeValueAsString(mapOf("embedding" to embedding()))}')""")
        val counting = Counting()
        store.register(org.drivine.cypher.store.SqliteFunctions.SIMILARITY, counting, 3)
        return store to counting
    }

    /** The exact score of [e] against [vector] by [similarity], as the graph engines score it. */
    private fun exact(e: List<Double>, vector: List<Double>, similarity: SimilarityFunction): Double? = when (similarity) {
        SimilarityFunction.COSINE -> cosine(e.toDoubleArray(), vector.toDoubleArray())?.let { (1 + it) / 2 }
        SimilarityFunction.EUCLIDEAN -> 1 / (1 + e.indices.sumOf { (e[it] - vector[it]) * (e[it] - vector[it]) })
    }

    /** The exact nearest [k] of the nodes of the vector's size, best first, a tie by nid; the node of no length is measured only by Euclidean. */
    private fun exactNearest(vector: List<Double>, similarity: SimilarityFunction, k: Int): List<Long> {
        val measured = embeddings + if (similarity == SimilarityFunction.EUCLIDEAN) mapOf(nodes + 1L to zero) else emptyMap()
        return measured.mapNotNull { (nid, e) -> exact(e, vector, similarity)?.let { nid to it } }
            .sortedWith(compareByDescending<Pair<Long, Double>> { it.second }.thenBy { it.first }).take(k).map { it.first }
    }

    /** How many nodes a nearest search by [similarity] measures: the Doc nodes of the vector's size, and by Euclidean the one of no length too. */
    private fun candidates(similarity: SimilarityFunction) = nodes + if (similarity == SimilarityFunction.EUCLIDEAN) 1 else 0

    @Test
    fun `a library's nearest search measures each candidate once, and gives the exact top k`() {
        for (similarity in SimilarityFunction.entries) for (searchK in listOf(null, 25)) {
            val (store, counting) = store()
            store.use {
                val vector = embedding()
                val plan = VectorSearch.plan(
                    SearchStore.SQLITE, GraphOptions("g"),
                    VectorRequest(listOf("Doc"), "embedding", similarity, topK = 10, searchK = searchK, size = dimensions),
                ) as VectorPlan
                val rows = store.select(plan.sql!!, plan.parameters + (plan.vector!! to json.writeValueAsString(vector)))
                val context = "$similarity searchK=$searchK"
                assertEquals(candidates(similarity), counting.calls, "$context: one call a candidate, not one an item\n${plan.sql}")
                assertEquals(exactNearest(vector, similarity, searchK ?: 10), rows.map { (it[0] as Number).toLong() }, context)
                assertEquals(listOf("nid", "labels", "props", "stamp", "score").size, rows.first().size, context)
            }
        }
    }

    @Test
    fun `a nearest search of a partition measures each node of the partition once`() {
        val (store, counting) = store()
        store.use {
            // Half the nodes carry the partition's label too.
            store.execute("""UPDATE g_node SET labels = '["Doc","P"]' WHERE nid % 2 = 0 AND nid <= $nodes""")
            val vector = embedding()
            val plan = VectorSearch.plan(
                SearchStore.SQLITE, GraphOptions("g"),
                VectorRequest(listOf("Doc"), "embedding", SimilarityFunction.COSINE, topK = 5, size = dimensions, partitionLabel = "P"),
            ) as VectorPlan
            val rows = store.select(plan.sql!!, plan.parameters + (plan.vector!! to json.writeValueAsString(vector)))
            assertEquals(nodes / 2, counting.calls, plan.sql)
            val expected = embeddings.filterKeys { it % 2 == 0L }.map { (nid, e) -> nid to exact(e, vector, SimilarityFunction.COSINE)!! }
                .sortedWith(compareByDescending<Pair<Long, Double>> { it.second }.thenBy { it.first }).take(5).map { it.first }
            assertEquals(expected, rows.map { (it[0] as Number).toLong() })
        }
    }

    @Test
    fun `a k past the candidates gives each of them, and a search of no candidates gives no row`() {
        for (similarity in SimilarityFunction.entries) {
            val (store, counting) = store()
            store.use {
                val vector = embedding()
                fun nearest(labels: List<String>, k: Int): List<Long> {
                    val plan = VectorSearch.plan(SearchStore.SQLITE, GraphOptions("g"), VectorRequest(labels, "embedding", similarity, topK = k, size = dimensions)) as VectorPlan
                    return store.select(plan.sql!!, plan.parameters + (plan.vector!! to json.writeValueAsString(vector))).map { (it[0] as Number).toLong() }
                }
                assertEquals(exactNearest(vector, similarity, 1000), nearest(listOf("Doc"), 1000), "$similarity: k past the candidates")
                assertEquals(candidates(similarity), counting.calls, "$similarity: k past the candidates")
                counting.calls = 0
                assertEquals(emptyList(), nearest(listOf("None"), 10), "$similarity: no candidates")
                assertEquals(0, counting.calls, "$similarity: no candidates")
            }
        }
    }

    @Test
    fun `nodes that tie at the k-th score come by nid, through the join back to their rows`() {
        val counting = Counting()
        SqliteStore(emptyList()).use { store ->
            store.register(org.drivine.cypher.store.SqliteFunctions.SIMILARITY, counting, 3)
            // Two nodes of the query's own embedding, then three that tie below them, then one below those; written out of nid order.
            val embeddings = mapOf(7L to "[1,0,0]", 3L to "[1,0,0]", 9L to "[1,1,0]", 2L to "[1,1,0]", 5L to "[1,1,0]", 1L to "[0,1,0]")
            embeddings.forEach { (nid, e) -> store.execute("""INSERT INTO g_node (nid, labels, props) VALUES ($nid, '["Doc"]', '{"id":$nid,"embedding":$e}')""") }
            for (similarity in SimilarityFunction.entries) {
                counting.calls = 0
                val plan = VectorSearch.plan(SearchStore.SQLITE, GraphOptions("g"), VectorRequest(listOf("Doc"), "embedding", similarity, topK = 4, size = 3)) as VectorPlan
                val rows = store.select(plan.sql!!, plan.parameters + (plan.vector!! to "[1,0,0]"))
                assertEquals(listOf(3L, 7L, 2L, 5L), rows.map { (it[0] as Number).toLong() }, "$similarity\n${plan.sql}")
                assertEquals(listOf("""["Doc"]""", """{"id":3,"embedding":[1,0,0]}"""), rows.first().subList(1, 3), "$similarity: the winner's own row")
                assertEquals(embeddings.size, counting.calls, "$similarity")
            }
        }
    }

    @Test
    fun `a threshold and a filter keep what passes of the k nearest, as the library and a compiled statement add them`() {
        val indexes = listOf(VectorIndexSpec("Doc", "embedding", dimensions, SimilarityFunction.COSINE, name = "doc_cos"))
        val (store, counting) = store(indexes)
        store.use {
            val vector = embedding()
            val scores = embeddings.mapValues { (_, e) -> exact(e, vector, SimilarityFunction.COSINE)!! }
            val nearest = exactNearest(vector, SimilarityFunction.COSINE, 25)
            val threshold = scores.getValue(nearest[12])
            // As a library adds them to the candidates: its threshold, ORDER BY score DESC, nid, and with searchK its LIMIT topK.
            val plan = VectorSearch.plan(
                SearchStore.SQLITE, GraphOptions("g"),
                VectorRequest(listOf("Doc"), "embedding", SimilarityFunction.COSINE, topK = 10, searchK = 25, size = dimensions),
            ) as VectorPlan
            val library = store.select(
                "SELECT v.nid FROM (\n${plan.sql}\n) v WHERE v.score >= \$t AND v.nid % 2 = 0 ORDER BY v.score DESC, v.nid LIMIT 10",
                plan.parameters + mapOf(plan.vector!! to json.writeValueAsString(vector), "t" to threshold),
            ).map { (it[0] as Number).toLong() }
            assertEquals(nearest.take(13).filter { it % 2 == 0L }.take(10), library, "the library's")
            assertEquals(nodes, counting.calls, "the library's")
            counting.calls = 0
            val compiled = store.table(
                "CALL db.index.vector.queryNodes('doc_cos', 25, \$v) YIELD node, score WHERE score >= \$t AND node.id % 2 = 0 RETURN node.id AS id",
                mapOf("v" to vector, "t" to threshold),
            ).map(::firstId)
            assertEquals(nearest.take(13).filter { it % 2 == 0L }, compiled, "the compiled statement's")
            assertEquals(nodes, counting.calls, "the compiled statement's")
        }
    }

    /** The id a compiled statement's row gives first: its one value, or the first of the JSON list of its values. */
    private fun firstId(row: List<String>): Long = json.readTree(row.first()).let { if (it.isArray) it[0] else it }.asLong()

    @Test
    fun `a compiled db_index_vector_queryNodes measures each candidate once, as the first clause and joined for each row`() {
        val indexes = listOf(
            VectorIndexSpec("Doc", "embedding", dimensions, SimilarityFunction.COSINE, name = "doc_cos"),
            VectorIndexSpec("Doc", "embedding", dimensions, SimilarityFunction.EUCLIDEAN, name = "doc_l2"),
        )
        for ((index, similarity) in listOf("doc_cos" to SimilarityFunction.COSINE, "doc_l2" to SimilarityFunction.EUCLIDEAN)) {
            val (store, counting) = store(indexes)
            store.use {
                val vector = embedding()
                val first = store.table(
                    "CALL db.index.vector.queryNodes('$index', 10, \$v) YIELD node, score RETURN node.id AS id, score",
                    mapOf("v" to vector),
                )
                assertEquals(candidates(similarity), counting.calls, "$similarity: as the first clause")
                assertEquals(exactNearest(vector, similarity, 10), first.map(::firstId), "$similarity: as the first clause")

                counting.calls = 0
                val vectors = listOf(embedding(), embedding())
                val joined = store.table(
                    "UNWIND \$vs AS v CALL db.index.vector.queryNodes('$index', 3, v) YIELD node, score RETURN node.id AS id",
                    mapOf("vs" to vectors),
                )
                assertEquals(2 * candidates(similarity), counting.calls, "$similarity: joined for each of two rows")
                assertEquals(vectors.flatMap { exactNearest(it, similarity, 3) }, joined.map(::firstId), "$similarity: joined")
            }
        }
    }

    @Test
    fun `a search among ids measures each pair of roots once`() {
        val roots = 30
        for (similarity in SimilarityFunction.entries) for (neighbours in listOf(AmongNeighbours.All, AmongNeighbours.After)) {
            val (store, counting) = store()
            store.use {
                // The roots: the first 30 nodes, the node of no length (no root by cosine), and the one of another size (no pair).
                val ids = (1..roots).map { it.toString() } + listOf((nodes + 1).toString(), (nodes + 2).toString())
                val plan = VectorSearch.plan(
                    SearchStore.SQLITE, GraphOptions("g"),
                    VectorRequest(listOf("Doc"), "embedding", similarity, topK = 3, among = VectorAmong(ids, "id", neighbours = neighbours)),
                ) as VectorPlan
                val rows = store.select(plan.sql!!, plan.parameters)
                val members = roots + 1 + if (similarity == SimilarityFunction.EUCLIDEAN) 1 else 0
                val pairs = if (neighbours == AmongNeighbours.After) members * (members - 1) / 2 else members * (members - 1)
                assertEquals(pairs, counting.calls, "$similarity $neighbours: one call a pair\n${plan.sql}")
                assertEquals(members, rows.size, "$similarity $neighbours")
            }
        }
    }

    private companion object {
        fun cosine(a: DoubleArray, b: DoubleArray): Double? {
            var dot = 0.0
            var normA = 0.0
            var normB = 0.0
            for (i in a.indices) {
                dot += a[i] * b[i]
                normA += a[i] * a[i]
                normB += b[i] * b[i]
            }
            return if (normA == 0.0 || normB == 0.0) null else dot / (sqrt(normA) * sqrt(normB))
        }
    }
}
