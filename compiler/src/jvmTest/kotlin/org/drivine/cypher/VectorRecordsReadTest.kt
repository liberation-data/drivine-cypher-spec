package org.drivine.cypher

import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.SearchStore
import org.drivine.cypher.api.VectorRecord
import org.drivine.cypher.api.VectorRecordsParsed
import org.drivine.cypher.api.VectorSearch
import org.drivine.cypher.store.ddl.DdlStatement
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The read of a graph's vector index records ([VectorSearch.records]) run on a real SQLite, its rows parsed
 * ([VectorSearch.parseRecords]) into the compile request's vector indexes and side tables: each index made gives its side
 * table, and one any of whose objects was dropped by hand gives none, so a compiled queryNodes measures each node's JSON
 * (liberation-data/drivine-cypher-spec#991, #987, #989).
 */
@OptIn(org.drivine.DrivineInternalApi::class)
class VectorRecordsReadTest {
    private val ddl = SqliteDdl("g")
    private val read = VectorSearch.records(SearchStore.SQLITE, GraphOptions("g"))!!

    private fun make(store: SqliteStore, spec: VectorIndexSpec) =
        ddl.createIndex(spec, null).forEach { store.sql((it as DdlStatement.Text).statement) }

    /** What the library does before compiling a statement that calls queryNodes: [made][read], then the records, parsed. */
    private fun parsed(store: SqliteStore): VectorRecordsParsed {
        assertEquals(listOf(listOf("1")), store.sql(read.made, read.madeParameters), "the catalog is there")
        val rows = store.sql(read.records).map { VectorRecord(it[0], it[1], it[2], it[3], it[4]) }
        return VectorSearch.parseRecords("g", rows)
    }

    private val doc = VectorIndexSpec("Doc", "embedding", 4, SimilarityFunction.COSINE)
    private val chunk = VectorIndexSpec("It's \"Chunk\"", "vec", 3, SimilarityFunction.EUCLIDEAN, name = "chunk_api")

    @Test
    fun `each index made gives its own name and its side table`() = SqliteStore().use { store ->
        assertEquals(VectorRecordsParsed(emptyList(), emptyMap(), emptyList()), parsed(store), "no index, none")
        make(store, doc)
        make(store, chunk)
        val got = parsed(store)
        assertEquals(listOf(doc.effectiveName, "chunk_api"), got.vectorIndexes.map { it.effectiveName })
        assertEquals(listOf(doc, chunk), got.vectorIndexes.map { it.copy(name = it.name?.takeUnless { n -> n == doc.effectiveName }) })
        assertEquals(mapOf(doc.effectiveName to ddl.vectors("Doc", "embedding"), "chunk_api" to ddl.vectors(chunk.label, "vec")), got.vectorTables)
        // The catalog of a graph not made is counted none, and the library reads no records.
        assertEquals(listOf(listOf("0")), store.sql(read.made, listOf("other_schema")))
    }

    @Test
    fun `an index one of whose objects was dropped by hand gives no side table, the other index its own`() {
        val side = ddl.vectors("Doc", "embedding")
        for (name in listOf("", "_q", "_i", "_d", "_u").map { side + it }) SqliteStore().use { store ->
            make(store, doc)
            make(store, chunk)
            val type = store.sql("SELECT type FROM sqlite_master WHERE name = '$name'").single().single()
            store.sql("DROP ${type!!.uppercase()} $name")
            val got = parsed(store)
            assertEquals(listOf(doc.effectiveName, "chunk_api"), got.vectorIndexes.map { it.effectiveName }, "$name dropped by hand")
            assertEquals(mapOf("chunk_api" to ddl.vectors(chunk.label, "vec")), got.vectorTables, "$name dropped by hand")
            make(store, doc)
            assertEquals(side, parsed(store).vectorTables[doc.effectiveName], "$name dropped by hand and the index made again")
        }
    }

    @Test
    fun `a column that holds no text is read as none, and the records come unnamed first, then by name, byte by byte`() = SqliteStore().use { store ->
        fun record(name: String, label: String, details: String) = store.sql(
            "INSERT INTO g_schema (kind, label, properties, name, object_name, details) VALUES ('VECTOR_INDEX', '$label', '[\"embedding\"]', $name, NULL, $details)",
        )
        record("'b_vec'", "Lower", "'{\"dimensions\": 2, \"aliases\": [\"shared\"]}'")
        record("'B_vec'", "Upper", "'{\"dimensions\": 2, \"aliases\": [\"shared\"]}'")
        record("NULL", "Unnamed", "'{\"dimensions\": 2}'")
        // Details held as a number, not text, are none: the record is left out, and holds its name.
        record("'blob_vec'", "Blob", "3")
        record("'other_vec'", "Other", "'{\"dimensions\": 2, \"aliases\": [\"blob_vec\"]}'")
        assertEquals(listOf(null, "B_vec", "b_vec", "blob_vec", "other_vec"), store.sql(read.records).map { it[0] })
        val got = parsed(store)
        assertEquals(listOf("Unnamed_embedding_vector", "B_vec", "b_vec", "other_vec", "shared"), got.vectorIndexes.map { it.effectiveName })
        assertEquals("Upper", got.vectorIndexes.single { it.effectiveName == "shared" }.label, "B is 0x42, b 0x62")
        assertEquals(emptyMap(), got.vectorTables, "records of form 2 name no side table")
    }
}
