package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.api.CompileJson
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The lookup of a SQLite vector index ([VectorSearch.lookup]), run on a real SQLite: the side table and the dimensions where
 * every object the index's create makes is there, the dimensions alone where any was dropped by hand or the record is of form
 * 2, so the search measures each node's JSON in place of a side table behind the nodes, and no row where none is recorded
 * (liberation-data/drivine-cypher-spec#987, #989). Its row, given as it is, is the search's index.
 */
@OptIn(org.drivine.DrivineInternalApi::class)
class VectorIndexLookupTest {
    private val graph = GraphOptions("g")
    private val ddl = SqliteDdl("g")

    private fun make(store: SqliteStore, spec: VectorIndexSpec) =
        ddl.createIndex(spec, null).forEach { store.sql((it as DdlStatement.Text).statement) }

    /** The rows of the lookup of [label]'s [property], each column as text, and as the JSON entry writes it. */
    private fun lookup(store: SqliteStore, label: String, property: String): List<List<String?>> {
        val lookup = VectorSearch.lookup(SearchStore.SQLITE, graph, label, property)!!
        val request = ObjectMapper().writeValueAsString(mapOf("store" to "sqlite", "graph" to mapOf("name" to "g"), "vectorIndex" to mapOf("label" to label, "property" to property)))
        val answer = ObjectMapper().readTree(CompileJson.compile(request))
        assertEquals(lookup.sql, answer["sql"].textValue())
        assertEquals(lookup.parameters, ObjectMapper().convertValue(answer["parameters"], Map::class.java))
        return store.select(lookup.sql, lookup.parameters).map { row -> row.map { it?.toString() } }
    }

    /** The search a library plans given the lookup's [row] as its index, of vectors of [size]. */
    private fun plan(row: List<String?>, size: Int) = VectorSearch.plan(
        SearchStore.SQLITE, graph,
        VectorRequest(listOf("Doc"), "embedding", SimilarityFunction.COSINE, topK = 3, size = size, index = VectorIndex(dimensions = row[1]?.toInt(), table = row[0])),
    ) as VectorPlan

    private fun node(store: SqliteStore) = assertFalse(store.run("CREATE (:Doc {id: 'a', embedding: [1.0, 0.0, 0.0, 0.0]})").startsWith("fails"))

    private val spec = VectorIndexSpec("Doc", "embedding", 4, SimilarityFunction.COSINE)
    private val side = ddl.vectors("Doc", "embedding")

    @Test
    fun `an index made gives its side table and its dimensions, and the search reads the table`() = SqliteStore().use { store ->
        assertEquals(emptyList(), lookup(store, "Doc", "embedding"), "no index recorded, no row")
        node(store)
        make(store, spec)
        val row = lookup(store, "Doc", "embedding").single()
        assertEquals(listOf(side, "4"), row)
        // Given as it is, the search reads the side table where its vector is of the index's size, and each node's JSON otherwise.
        assertNotNull(plan(row, 4).behind, "through the side table")
        assertNull(plan(row, 3).behind, "a vector of another size")
        // Another property, or another label, has no record.
        assertEquals(emptyList(), lookup(store, "Doc", "other"))
        assertEquals(emptyList(), lookup(store, "Other", "embedding"))
    }

    @Test
    fun `an index one of whose objects was dropped by hand gives its dimensions and no table, till it is made again`() {
        for (name in listOf("", "_q", "_i", "_d", "_u").map { side + it }) SqliteStore().use { store ->
            node(store)
            make(store, spec)
            val type = store.sql("SELECT type FROM sqlite_master WHERE name = '$name'").single().single()
            store.sql("DROP ${type!!.uppercase()} $name")
            val row = lookup(store, "Doc", "embedding").single()
            assertEquals(listOf(null, "4"), row, "$name dropped by hand")
            // The search then measures each node's JSON: no side table, no catch-up.
            assertNull(plan(row, 4).behind, "$name dropped by hand")
            assertEquals(emptyList(), plan(row, 4).catchUp, "$name dropped by hand")
            make(store, spec)
            assertEquals(listOf(side, "4"), lookup(store, "Doc", "embedding").single(), "$name dropped by hand and the index made again")
        }
    }

    @Test
    fun `a record of form 2, which names no side table, gives its dimensions and no table`() = SqliteStore().use { store ->
        store.sql(
            "INSERT INTO g_schema (kind, label, properties, name, object_name, details) " +
                "VALUES ('VECTOR_INDEX', 'Doc', '[\"embedding\"]', '${spec.effectiveName}', NULL, '{\"form\": 2, \"dimensions\": 4, \"similarity\": \"COSINE\"}')",
        )
        assertEquals(listOf(listOf(null, "4")), lookup(store, "Doc", "embedding"))
    }

    @Test
    fun `the record is found by the property's own name, a dollar name too, and a label with a quote`() = SqliteStore().use { store ->
        val label = "It's \"Doc\" \\"
        val odd = VectorIndexSpec(label, "\$e", 2, SimilarityFunction.EUCLIDEAN)
        make(store, odd)
        make(store, VectorIndexSpec(label, "e", 3, SimilarityFunction.COSINE))
        // The record holds the property as the user names it, `$e`, where a node's props hold it at `$$e`.
        assertEquals(listOf(listOf(ddl.vectors(label, "\$e"), "2")), lookup(store, label, "\$e"))
        assertEquals(listOf(listOf(ddl.vectors(label, "e"), "3")), lookup(store, label, "e"))
        assertEquals(emptyList(), lookup(store, label, "\$\$e"), "the escaped key names no index")
    }
}
