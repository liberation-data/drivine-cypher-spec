package org.drivine.cypher

import org.drivine.cypher.store.SqliteSql
import org.drivine.cypher.store.ddl.DdlStatement
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.schema.VectorIndexSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A vector index's side table on SQLite holds, once caught up, what packing every node of its label from scratch gives, after
 * every write that can change a node's embedding or labels, compiled or a plain `sqlite3`'s: each node whose property is a
 * list of numbers of the index's size, packed, and no other (drivine-cypher-spec#834).
 */
class VectorSideTableTest {
    private companion object { const val GRAPH = "g" }
    private val ddl = SqliteDdl(GRAPH)
    private val spec = VectorIndexSpec("Doc", "e", 3)
    private val side = ddl.vectors("Doc", "e")
    private val nodes = ddl.nodes

    private fun indexed(store: SqliteStore) = store.execute("SELECT 1").also {
        ddl.createIndex(spec, null).forEach { store.sql((it as DdlStatement.Text).statement) }
    }

    /** The side table, caught up as a library does before a search, against every node of the label packed from scratch. */
    private fun assertPacked(store: SqliteStore, after: String) {
        SqliteSql.vectorCatchUp(nodes, side, "Doc", "e", 3).forEach { store.sql(it) }
        val reference = store.sql(
            "SELECT c.nid, hex(drivine_vector_pack(c.props -> '$.\"e\"', 3)) FROM $nodes c " +
                "WHERE ${SqliteSql.holdsLabel("c.labels", "Doc")} AND drivine_vector_pack(c.props -> '$.\"e\"', 3) IS NOT NULL ORDER BY c.nid",
        )
        assertEquals(reference, store.sql("SELECT nid, hex(embedding) FROM $side ORDER BY nid"), "the side table after $after")
        assertEquals(listOf(listOf("0")), store.sql(SqliteSql.vectorBehind(side)), "the queue after $after")
    }

    @Test
    fun `the side table is what packing every node of the label gives, after each write, compiled or plain`() = SqliteStore().use { store ->
        store.run("CREATE (:Doc {id: 'a', e: [1.0, 0.0, 0.0]}), (:Doc {id: 'b', e: [0.1, 0.2, 0.3]}), (:Doc {id: 'short', e: [1.0, 2.0]}), " +
            "(:Doc {id: 'text', e: 'x'}), (:Other {id: 'o', e: [1.0, 1.0, 1.0]}), (:Doc {id: 'none'})")
        indexed(store)
        assertPacked(store, "the index was made over the nodes there")
        listOf(
            "a node made" to "CREATE (:Doc {id: 'c', e: [0.0, 1.0, 0.0]})",
            "an embedding set" to "MATCH (n:Doc {id: 'a'}) SET n.e = [0.5, 0.5, 0.0]",
            "an embedding set to another size" to "MATCH (n:Doc {id: 'b'}) SET n.e = [1.0]",
            "an embedding set where there was none" to "MATCH (n:Doc {id: 'none'}) SET n.e = [0.0, 0.0, 1.0]",
            "an embedding removed" to "MATCH (n:Doc {id: 'c'}) REMOVE n.e",
            "another property set" to "MATCH (n:Doc {id: 'a'}) SET n.title = 'kept'",
            "a label added" to "MATCH (n:Other {id: 'o'}) SET n:Doc",
            "a label removed" to "MATCH (n:Doc {id: 'a'}) REMOVE n:Doc",
            "a node deleted" to "MATCH (n:Doc {id: 'none'}) DETACH DELETE n",
        ).forEach { (what, cypher) -> store.run(cypher); assertPacked(store, what) }
        // A plain sqlite3's writes, which run no host function: the triggers queue them all the same.
        store.sql("INSERT INTO $nodes (labels, props, stamp) VALUES ('[\"Doc\"]', '{\"id\": \"p\", \"e\": [2.0, 0.0, 0.0]}', '{}')")
        store.sql("UPDATE $nodes SET props = json_set(props, '$.e', json('[0.0, 2.0, 0.0]')) WHERE props ->> '$.id' = 'p'")
        assertPacked(store, "a plain sqlite3's writes")
        // INSERT OR REPLACE deletes the row it replaces without its delete trigger: the insert's queues the node all the same.
        store.sql("INSERT OR REPLACE INTO $nodes (nid, labels, props, stamp) SELECT nid, labels, json_set(props, '$.e', json('[0.0, 0.0, 3.0]')), stamp FROM $nodes WHERE props ->> '$.id' = 'p'")
        assertPacked(store, "a plain sqlite3's INSERT OR REPLACE")
    }

    @Test
    fun `made again over a side table there, nothing is queued twice, and dropped, its tables and triggers are gone`() = SqliteStore().use { store ->
        store.run("CREATE (:Doc {id: 'a', e: [1.0, 0.0, 0.0]})")
        indexed(store)
        assertPacked(store, "the index was made")
        indexed(store)
        assertEquals(listOf(listOf("0")), store.sql(SqliteSql.vectorBehind(side)), "made again: the node packed is not queued")
        val record = store.sql("SELECT kind, label, properties, name, object_name, details FROM ${ddl.catalog} WHERE kind = 'VECTOR_INDEX'").single()
        val item = org.drivine.cypher.store.ddl.CatalogItem(org.drivine.schema.SchemaItemKind.VECTOR_INDEX, "Doc", listOf("e"), record[3])
        ddl.dropIndex(item).forEach { store.sql((it as DdlStatement.Text).statement) }
        assertEquals(emptyList(), store.sql("SELECT name FROM sqlite_master WHERE name LIKE '$side%' ORDER BY name"))
    }

    @Test
    fun `the record is listed while its side table is there, and not once it's gone, so an ensure makes the index again`() = SqliteStore().use { store ->
        indexed(store)
        val listed = { store.sql(ddl.listIndexesQuery(org.drivine.schema.SchemaItemKind.VECTOR_INDEX)).flatten().filterNotNull().joinToString() }
        assertTrue("Doc" in listed(), listed())
        store.sql("DROP TABLE $side")
        assertTrue("Doc" !in listed(), listed())
    }

    @Test
    fun `on xerial, as a library registers them, a BLOB that is no packed embedding is no vector, an empty one too`() = SqliteStore().use { store ->
        // xerial hands an empty BLOB over as null, where the native extension hands over no bytes: each is no vector.
        for (blob in listOf("x''", "x'00'", "x'020000803f'", "x'010000803f00'")) {
            assertEquals(listOf(listOf<Any?>(null)), store.select("SELECT drivine_similarity($blob, x'010000803f', 'COSINE')"), blob)
            assertEquals(listOf(listOf<Any?>(null)), store.select("SELECT drivine_similarity('[1.0]', $blob, 'EUCLIDEAN')"), blob)
        }
        assertEquals(listOf(listOf<Any?>(1.0)), store.select("SELECT drivine_similarity(x'010000803f', '[2.0]', 'COSINE')"))
    }

    @Test
    fun `a record of form 2 built in place keeps its name and its aliases`() = SqliteStore().use { store ->
        store.sql(
            "INSERT INTO ${ddl.catalog} (kind, label, properties, name, object_name, details) VALUES ('VECTOR_INDEX', 'Doc', '[\"e\"]', 'doc_e', NULL, " +
                "'{\"form\": 2, \"dimensions\": 3, \"similarity\": \"COSINE\", \"aliases\": [\"old_e\"]}')",
        )
        val found = org.drivine.cypher.store.ddl.CatalogItem(org.drivine.schema.SchemaItemKind.VECTOR_INDEX, "Doc", listOf("e"), "doc_e")
        ddl.builtInPlace(spec, found)!!.forEach { store.sql((it as DdlStatement.Text).statement) }
        assertEquals(
            listOf(listOf("doc_e", side, "3", "[\"old_e\"]")),
            store.sql("SELECT name, object_name, details ->> '$.form', details -> '$.aliases' FROM ${ddl.catalog} WHERE kind = 'VECTOR_INDEX'"),
        )
    }
}
