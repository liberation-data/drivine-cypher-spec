package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.SearchStore
import org.drivine.cypher.api.VectorIndex
import org.drivine.cypher.api.VectorPlan
import org.drivine.cypher.api.VectorRequest
import org.drivine.cypher.api.VectorSearch
import org.drivine.cypher.store.SqliteSql
import org.drivine.cypher.store.ValueLayout
import org.drivine.cypher.store.ddl.CatalogItem
import org.drivine.cypher.store.ddl.DdlStatement
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.schema.SchemaItemKind
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Phase 2 (b) of drivine-cypher-spec#834: on a connection that has run [SqliteDdl.vectorPackers], a write of a node of a vector
 * index's label packs its embedding into the side table in the same statement, so the queue stays empty and a search reads no
 * JSON; a connection that hasn't, a plain `sqlite3`'s, still queues, and the catch-up packs. Either way the side table and every
 * search's answer are what the catch-up alone gives.
 */
@OptIn(org.drivine.DrivineInternalApi::class)
class VectorPackerTest {
    private val ddl = SqliteDdl(SqliteStore.GRAPH)
    private val nodes = ddl.nodes
    private val spec = VectorIndexSpec("Doc", "e", 3)
    private val side = ddl.vectors("Doc", "e")

    private fun made(store: SqliteStore, index: VectorIndexSpec = spec) =
        ddl.createIndex(index, null).forEach { store.sql((it as DdlStatement.Text).statement) }

    /** Runs the packers on [store]'s connection, as a library does on each connection it writes through. */
    private fun packers(store: SqliteStore) = store.sql(ddl.vectorPackers).forEach { store.sql(it.single()!!) }

    private fun queued(store: SqliteStore) = store.sql("SELECT count(*) FROM ${SqliteSql.vectorQueue(side)}").single().single()!!.toInt()

    private fun rows(store: SqliteStore) = store.sql("SELECT nid, hex(embedding) FROM $side ORDER BY nid")

    /** Every node of the label packed from scratch at [dimensions]: what the side table holds once caught up. */
    private fun reference(store: SqliteStore, dimensions: Int = 3) = store.sql(
        "SELECT c.nid, hex(drivine_vector_pack(c.props -> '$.\"e\"', $dimensions)) FROM $nodes c " +
            "WHERE ${SqliteSql.holdsLabel("c.labels", "Doc")} AND drivine_vector_pack(c.props -> '$.\"e\"', $dimensions) IS NOT NULL ORDER BY c.nid",
    )

    private fun catchUp(store: SqliteStore, dimensions: Int = 3) =
        SqliteSql.vectorCatchUp(nodes, side, "Doc", "e", dimensions).forEach { store.sql(it) }

    private fun written(store: SqliteStore, cypher: String) = store.run(cypher).also { assertTrue(!it.startsWith("fails"), "$cypher: $it") }

    @Test
    fun `the packers the store builds are the module's, for names with a quote, a double quote, a backslash, a dollar, a dot, a backtick, unicode, and a long one`() = SqliteStore().use { store ->
        val long = "L".repeat(300)
        val labels = listOf("Doc", "Do'c", "Do\"c", "Do\\c", "\$Doc", "Do.c", "a'b\"c\\d\$e.f", "Do`c", "Dök 文書 🙂", long, "\$\$")
        val properties = listOf("e", "e'x", "e\"x", "e\\x", "\$e", "e.x", "\$a'b\"c\\d.e", "e`x", "é 埋め込み 🙂", long, "\$\$")
        val specs = labels.zip(properties).mapIndexed { i, (label, property) -> VectorIndexSpec(label, property, 2 + i) }
        specs.forEach { made(store, it) }
        val expected = specs.map { SqliteSql.vectorPacker(nodes, ddl.catalog, ddl.vectors(it.label, it.property), it.label, ValueLayout.escape(it.property), it.dimensions) }
        val got = store.sql(ddl.vectorPackers).map { it.single()!! }
        assertEquals(expected.sorted(), got.sorted())
        got.forEach { store.sql(it) }
        // Each runs, and packs a node of its label written through Cypher in the statement that writes it.
        for (index in specs) {
            val table = ddl.vectors(index.label, index.property)
            val embedding = List(index.dimensions) { (it + 1).toDouble() }.joinToString(", ", "[", "]")
            written(store, "CREATE (:`${index.label.replace("`", "``")}` {`${index.property.replace("`", "``")}`: $embedding})")
            assertEquals(listOf(listOf("0")), store.sql(SqliteSql.vectorBehind(table)), "${index.label}.${index.property}: queued")
            assertEquals(1, store.sql("SELECT nid FROM $table").size, "${index.label}.${index.property}: packed")
        }
    }

    @Test
    fun `on a connection that ran the packers, a write packs in its own statement, as the catch-up would`() = SqliteStore().use { store ->
        written(store, "CREATE (:Doc {id: 'before', e: [1.0, 0.0, 0.0]})")
        made(store)
        catchUp(store)
        packers(store)
        listOf(
            "a node made" to "CREATE (:Doc {id: 'a', e: [0.5, 0.25, 0.125]})",
            "an embedding set" to "MATCH (n:Doc {id: 'a'}) SET n.e = [0.0, 1.0, 0.0]",
            "an embedding set on a node packed by the catch-up" to "MATCH (n:Doc {id: 'before'}) SET n.e = [0.0, 0.0, 2.0]",
            "another property set" to "MATCH (n:Doc {id: 'a'}) SET n.title = 'kept'",
            "a node of another label" to "CREATE (:Other {id: 'o', e: [1.0, 1.0, 1.0]})",
            "a label added" to "MATCH (n:Other {id: 'o'}) SET n:Doc",
            "a label removed" to "MATCH (n:Doc {id: 'before'}) REMOVE n:Doc",
            "a node deleted" to "MATCH (n:Doc {id: 'o'}) DETACH DELETE n",
            "a relationship made, with a node" to "MATCH (a:Doc {id: 'a'}) CREATE (a)-[:R {e: [1.0, 1.0, 1.0]}]->(:Doc {id: 'r', e: [2.0, 0.0, 1.0]})",
            "a relationship's property set" to "MATCH (:Doc {id: 'a'})-[r:R]->() SET r.e = [0.0, 0.0, 1.0]",
            "many nodes in one statement" to "UNWIND range(1, 25) AS i CREATE (:Doc {id: 'many' + i, e: [toFloat(i), 1.0, 0.0]})",
            "many embeddings set in one statement" to "MATCH (n:Doc) WHERE n.id STARTS WITH 'many' SET n.e = [0.0, toFloat(size(n.id)), 1.0]",
        ).forEach { (what, cypher) ->
            written(store, cypher)
            assertEquals(0, queued(store), "$what: queued")
            assertEquals(reference(store), rows(store), "$what: the side table")
        }
        // A plain write on the same connection is packed too: the trigger is on the queue, which the store's own triggers fill.
        store.sql("INSERT INTO $nodes (labels, props) VALUES ('[\"Doc\"]', '{\"id\": \"plain\", \"e\": [3.0, 0.0, 0.0]}')")
        assertEquals(0, queued(store), "a plain insert: queued")
        assertEquals(reference(store), rows(store), "a plain insert: the side table")
    }

    @Test
    fun `a write rolled back, whole or to a savepoint, takes its packing with it, and the packers run in a transaction work`() = SqliteStore().use { store ->
        made(store)
        store.sql("BEGIN")
        packers(store)
        written(store, "CREATE (:Doc {id: 'a', e: [1.0, 2.0, 3.0]})")
        store.sql("COMMIT")
        assertEquals(0, queued(store), "packed in the transaction the packers were made in")
        val before = rows(store)
        assertEquals(1, before.size)
        store.sql("BEGIN")
        written(store, "MATCH (n:Doc {id: 'a'}) SET n.e = [3.0, 2.0, 1.0]")
        written(store, "CREATE (:Doc {id: 'b', e: [0.0, 1.0, 0.0]})")
        store.sql("ROLLBACK")
        assertEquals(0, queued(store), "rolled back: queued")
        assertEquals(before, rows(store), "rolled back: the side table")
        assertEquals(reference(store), rows(store), "rolled back: the reference")
        store.sql("BEGIN")
        written(store, "CREATE (:Doc {id: 'kept', e: [0.0, 0.0, 1.0]})")
        store.sql("SAVEPOINT s")
        written(store, "MATCH (n:Doc {id: 'a'}) SET n.e = 'x'")
        written(store, "CREATE (:Doc {id: 'gone', e: [1.0, 1.0, 1.0]})")
        store.sql("ROLLBACK TO s")
        store.sql("COMMIT")
        assertEquals(0, queued(store), "rolled back to a savepoint: queued")
        assertEquals(reference(store), rows(store), "rolled back to a savepoint: the side table")
        assertEquals(2, rows(store).size)
    }

    @Test
    fun `a node replaced in place, with recursive triggers and foreign keys on or off, keeps no stale row`() = SqliteStore().use { store ->
        made(store)
        packers(store)
        for (recursive in listOf("OFF", "ON")) for (foreignKeys in listOf("OFF", "ON")) {
            val what = "recursive triggers $recursive, foreign keys $foreignKeys"
            store.sql("PRAGMA recursive_triggers = $recursive")
            store.sql("PRAGMA foreign_keys = $foreignKeys")
            store.sql("INSERT INTO $nodes (labels, props) VALUES ('[\"Doc\"]', '{\"e\": [1.0, 2.0, 3.0]}')")
            val nid = store.sql("SELECT max(nid) FROM $nodes").single().single()
            assertEquals(0, queued(store), "$what: packed")
            store.sql("INSERT OR REPLACE INTO $nodes (nid, labels, props) VALUES ($nid, '[\"Doc\"]', '{\"e\": [3.0, 2.0, 1.0]}')")
            assertEquals(0, queued(store), "$what: replaced by a vector, queued")
            assertEquals(reference(store), rows(store), "$what: replaced by a vector")
            // Replaced by no vector, the node's old row is gone or the node stays queued, as the catch-up alone leaves it, so a
            // search never reads the old embedding.
            store.sql("INSERT OR REPLACE INTO $nodes (nid, labels, props) VALUES ($nid, '[\"Doc\"]', '{\"e\": \"x\"}')")
            val waiting = store.sql("SELECT nid FROM ${SqliteSql.vectorQueue(side)}").map { it.single() }.toSet()
            assertEquals(reference(store), rows(store).filter { it[0] !in waiting }, "$what: replaced by no vector, before the catch-up")
            catchUp(store)
            assertEquals(reference(store), rows(store), "$what: replaced by no vector")
        }
    }

    @Test
    fun `two graphs in one file each pack their own`() = SqliteStore().use { store ->
        val other = SqliteDdl("h")
        other.ddl.forEach { store.sql(it.trimIndent()) }
        made(store)
        other.createIndex(spec, null).forEach { store.sql((it as DdlStatement.Text).statement) }
        packers(store)
        store.sql(other.vectorPackers).forEach { store.sql(it.single()!!) }
        assertEquals(2, store.sql("SELECT count(*) FROM temp.sqlite_master WHERE type = 'trigger'").single().single()!!.toInt())
        store.sql("INSERT INTO $nodes (labels, props) VALUES ('[\"Doc\"]', '{\"e\": [1.0, 2.0, 3.0]}')")
        store.sql("INSERT INTO ${other.nodes} (labels, props) VALUES ('[\"Doc\"]', '{\"e\": [4.0, 5.0, 6.0]}'), ('[\"Doc\"]', '{\"e\": [7.0, 8.0, 9.0]}')")
        val otherSide = other.vectors("Doc", "e")
        assertEquals(0, queued(store))
        assertEquals(listOf(listOf("0")), store.sql(SqliteSql.vectorBehind(otherSide)))
        assertEquals(reference(store), rows(store))
        assertEquals(
            store.sql("SELECT nid, hex(drivine_vector_pack(props -> '$.\"e\"', 3)) FROM ${other.nodes} ORDER BY nid"),
            store.sql("SELECT nid, hex(embedding) FROM $otherSide ORDER BY nid"),
        )
    }

    @Test
    fun `an embedding that isn't one stays queued, and the catch-up clears it as before`() = SqliteStore().use { store ->
        made(store)
        packers(store)
        written(store, "CREATE (:Doc {id: 'a', e: [1.0, 2.0, 3.0]})")
        for ((what, value) in listOf("another size" to "[1.0, 2.0]", "text" to "'x'", "a list of texts" to "['x', 'y', 'z']")) {
            written(store, "MATCH (n:Doc {id: 'a'}) SET n.e = $value")
            assertEquals(1, queued(store), "$what: queued")
            assertEquals(emptyList(), rows(store), "$what: its row is gone")
            catchUp(store)
            assertEquals(0, queued(store), "$what: caught up")
            assertEquals(reference(store), rows(store), "$what: the side table after the catch-up")
            written(store, "MATCH (n:Doc {id: 'a'}) SET n.e = [1.0, 2.0, 3.0]")
            assertEquals(0, queued(store), "$what, then a vector again: queued")
            assertEquals(reference(store), rows(store), "$what, then a vector again")
        }
        // Set to a vector while still queued, it stays queued: the store's trigger finds it there, inserts nothing, and the catch-up packs it.
        written(store, "MATCH (n:Doc {id: 'a'}) SET n.e = 'x'")
        written(store, "MATCH (n:Doc {id: 'a'}) SET n.e = [3.0, 2.0, 1.0]")
        assertEquals(1, queued(store), "set to a vector while queued")
        catchUp(store)
        assertEquals(0, queued(store), "caught up")
        assertEquals(reference(store), rows(store), "the side table after the catch-up")
    }

    @Test
    fun `a connection without the packers queues, another's drop leaves writes working, and a remake at another size recovers`() {
        val file = Files.createTempFile("packers", ".db").toFile().also { it.deleteOnExit() }
        val url = "jdbc:sqlite:${file.absolutePath}"
        SqliteStore(url = url).use { packing -> SqliteStore(url = url).use { plain ->
            made(plain)
            packers(packing)
            written(plain, "CREATE (:Doc {id: 'plain', e: [1.0, 0.0, 0.0]})")
            assertEquals(1, queued(packing), "a write without the packers is queued")
            written(packing, "CREATE (:Doc {id: 'packed', e: [0.0, 1.0, 0.0]})")
            assertEquals(1, queued(packing), "a write with them is not")
            catchUp(plain)
            assertEquals(0, queued(packing), "caught up")
            assertEquals(reference(packing), rows(packing), "the side table, caught up")

            // Dropped on the other connection: the packing one's writes still work, and leave nothing of the index.
            val record = plain.sql("SELECT name FROM ${ddl.catalog} WHERE kind = 'VECTOR_INDEX'").single().single()
            ddl.dropIndex(CatalogItem(SchemaItemKind.VECTOR_INDEX, "Doc", listOf("e"), record)).forEach { plain.sql((it as DdlStatement.Text).statement) }
            written(packing, "CREATE (:Doc {id: 'after drop', e: [0.0, 0.0, 1.0]})")
            assertEquals(emptyList(), packing.sql("SELECT name FROM sqlite_master WHERE name LIKE '$side%'"), "nothing of the index is left")
            assertEquals(emptyList(), packing.sql(ddl.vectorPackers), "no packer for a dropped index")

            // Made again at another size: the old packer packs nothing, of either size, and the packers run again pack the new.
            made(plain, VectorIndexSpec("Doc", "e", 4))
            catchUp(plain, 4)
            written(packing, "CREATE (:Doc {id: 'old size', e: [0.0, 0.0, 3.0]}), (:Doc {id: 'new size', e: [1.0, 2.0, 3.0, 4.0]})")
            assertEquals(2, queued(packing), "before the packers run again, both are queued")
            packers(packing)
            written(packing, "CREATE (:Doc {id: 'old size again', e: [0.0, 3.0, 0.0]}), (:Doc {id: 'new size again', e: [4.0, 3.0, 2.0, 1.0]})")
            assertEquals(3, queued(packing), "the packers run again pack the new size alone")
            catchUp(packing, 4)
            assertEquals(0, queued(packing), "caught up at the new size")
            assertEquals(reference(packing, 4), rows(packing), "the side table at the new size")
            written(packing, "MATCH (n:Doc {id: 'new size'}) SET n.e = [9.0, 9.0, 9.0, 9.0]")
            assertEquals(0, queued(packing), "a write at the new size is packed in its statement")
            assertEquals(reference(packing, 4), rows(packing), "the side table after it")
            // The old size's trigger, still on the queue beside the new one's, touches nothing, whichever fires first.
            assertEquals(2, packing.sql("SELECT count(*) FROM temp.sqlite_master WHERE type = 'trigger'").single().single()!!.toInt())
            written(packing, "UNWIND range(1, 5) AS i CREATE (:Doc {id: 'both ' + i, e: [toFloat(i), 1.0, 2.0, 3.0]})")
            assertEquals(0, queued(packing), "beside the stale trigger: queued")
            assertEquals(reference(packing, 4), rows(packing), "beside the stale trigger: the side table")
        } }
    }

    @Test
    fun `a stale packer packs nothing after the index is made again at another size, the catch-up packs at the new size, and the packers run again pack it at once`() {
        val file = Files.createTempFile("packers", ".db").toFile().also { it.deleteOnExit() }
        val url = "jdbc:sqlite:${file.absolutePath}"
        SqliteStore(url = url).use { packing -> SqliteStore(url = url).use { other ->
            made(other)
            packers(packing)
            written(packing, "CREATE (:Doc {id: 'a', e: [1.0, 0.0, 0.0]})")
            assertEquals(0, queued(packing), "packed at the first size")

            // Made again at 4 on the other connection: the side table keeps its name, and the packing connection's trigger is stale.
            val record = other.sql("SELECT name FROM ${ddl.catalog} WHERE kind = 'VECTOR_INDEX'").single().single()
            ddl.dropIndex(CatalogItem(SchemaItemKind.VECTOR_INDEX, "Doc", listOf("e"), record)).forEach { other.sql((it as DdlStatement.Text).statement) }
            made(other, VectorIndexSpec("Doc", "e", 4))
            catchUp(other, 4)
            assertEquals(reference(other, 4), rows(other), "caught up at the new size")

            written(packing, "CREATE (:Doc {id: 'old size', e: [0.0, 1.0, 0.0]})")
            assertEquals(1, queued(packing), "an old-size embedding written through the stale trigger stays queued")
            assertEquals(reference(packing, 4), rows(packing), "and is not packed at the old size")
            written(packing, "CREATE (:Doc {id: 'new size', e: [1.0, 2.0, 3.0, 4.0]})")
            assertEquals(2, queued(packing), "the stale trigger packs no new-size write either")
            catchUp(packing, 4)
            assertEquals(0, queued(packing), "caught up")
            assertEquals(reference(packing, 4), rows(packing), "the side table is packing from scratch at the new size")
            // Replaced in place by no vector, where no delete trigger takes its row out, the stale trigger leaves the node queued.
            packing.sql("PRAGMA foreign_keys = OFF")
            val nid = packing.sql("SELECT nid FROM $nodes WHERE props ->> '$.id' = 'new size'").single().single()
            packing.sql("INSERT OR REPLACE INTO $nodes (nid, labels, props) VALUES ($nid, '[\"Doc\"]', '{\"id\": \"new size\", \"e\": \"x\"}')")
            packing.sql("PRAGMA foreign_keys = ON")
            assertEquals(1, queued(packing), "replaced by no vector through the stale trigger: queued")
            catchUp(packing, 4)
            assertEquals(reference(packing, 4), rows(packing), "the side table after the catch-up")

            packers(packing)
            written(packing, "CREATE (:Doc {id: 'new size again', e: [4.0, 3.0, 2.0, 1.0]})")
            assertEquals(0, queued(packing), "the packers run again make the new size's trigger, which packs at once")
            assertEquals(reference(packing, 4), rows(packing), "the side table after it")
        } }
    }

    @Test
    fun `a packer packs nothing while the index's record is at another form, and the node stays queued for the catch-up`() = SqliteStore().use { store ->
        made(store)
        packers(store)
        written(store, "CREATE (:Doc {id: 'a', e: [1.0, 2.0, 3.0]})")
        assertEquals(0, queued(store), "packed at the side table's form")
        store.sql("UPDATE ${ddl.catalog} SET details = json_set(details, '$.form', ${SqliteDdl.VECTOR_FORM + 1}) WHERE kind = 'VECTOR_INDEX'")
        assertEquals(emptyList(), store.sql(ddl.vectorPackers), "no packer for a record at another form")
        written(store, "CREATE (:Doc {id: 'b', e: [0.0, 1.0, 0.0]})")
        assertEquals(1, queued(store), "a write while the record is at another form is queued")
        assertEquals(1, rows(store).size, "and not packed")
        catchUp(store)
        assertEquals(0, queued(store), "caught up")
        assertEquals(reference(store), rows(store), "the side table after the catch-up")
    }

    @Test
    fun `a search answers alike with the packers and without them, before the catch-up and after it`() {
        val json = ObjectMapper()
        val writes = listOf(
            "UNWIND range(1, 40) AS i CREATE (:Doc {id: i, e: [toFloat(i % 7), toFloat(i % 5) - 2.0, toFloat(i % 3) + 0.5]})",
            "CREATE (:Doc {id: 100, e: [1.0, 2.0]}), (:Doc {id: 101, e: 'x'}), (:Doc {id: 102}), (:Other {id: 103, e: [1.0, 1.0, 1.0]})",
            "MATCH (n:Doc) WHERE n.id % 4 = 0 SET n.e = [toFloat(n.id), 1.0, -1.0]",
            "MATCH (n:Doc) WHERE n.id % 9 = 0 REMOVE n:Doc",
            "MATCH (n:Doc) WHERE n.id % 11 = 0 DETACH DELETE n",
        )
        val stores = listOf(true, false).associateWith { packed ->
            SqliteStore().also { store ->
                made(store)
                if (packed) packers(store)
                writes.forEach { written(store, it) }
            }
        }
        try {
            // With the packers, only 101 and 102, which hold no embedding of the size, and 100, which was queued so and then set
            // to one: the store's trigger finds it queued already, so nothing is inserted into the queue, and it waits for the catch-up.
            val packed = stores.getValue(true)
            assertEquals(listOf("100", "101", "102"), packed.sql("SELECT c.props ->> '$.id' FROM ${SqliteSql.vectorQueue(side)} q JOIN $nodes c ON c.nid = q.nid ORDER BY 1").map { it.single() })
            assertTrue(queued(stores.getValue(false)) > 30, "without them, the writes are queued")
            for (caughtUp in listOf(false, true)) {
                if (caughtUp) stores.values.forEach { catchUp(it) }
                // Before the catch-up, the side table holds every node of the reference the queue doesn't name, packed alike.
                val waiting = packed.sql("SELECT nid FROM ${SqliteSql.vectorQueue(side)}").map { it.single() }.toSet()
                assertEquals(reference(packed).filter { it[0] !in waiting }, rows(packed), "with the packers, the side table, caught up: $caughtUp")
                for (similarity in SimilarityFunction.entries) for (vector in listOf(listOf(1.0, 0.0, 0.0), listOf(-2.0, 3.0, 0.5))) {
                    val plan = VectorSearch.plan(
                        SearchStore.SQLITE, GraphOptions(SqliteStore.GRAPH),
                        VectorRequest(listOf("Doc"), "e", similarity, topK = 12, size = 3, index = VectorIndex(dimensions = 3, table = side)),
                    ) as VectorPlan
                    val answers = stores.mapValues { (_, store) ->
                        store.select(plan.sql!!, plan.parameters + (plan.vector!! to json.writeValueAsString(vector))).map { listOf(it[0], it[it.size - 1]) }
                    }
                    assertEquals(answers.getValue(false), answers.getValue(true), "$similarity $vector, caught up: $caughtUp")
                    assertEquals(12, answers.getValue(true).size, "$similarity $vector")
                }
            }
            assertEquals(rows(stores.getValue(false)), rows(stores.getValue(true)), "the side tables, caught up")
        } finally {
            stores.values.forEach { it.close() }
        }
    }
}
