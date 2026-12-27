package org.drivine.cypher

import org.drivine.cypher.api.FullTextSearch
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.SearchIndex
import org.drivine.cypher.api.SearchPlan
import org.drivine.cypher.api.SearchRequest
import org.drivine.cypher.api.SearchStore
import org.drivine.cypher.store.SqliteFunctions
import org.drivine.cypher.store.SqliteSql
import org.drivine.cypher.store.ddl.SqliteDdl
import org.junit.jupiter.api.Test
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A full-text index's FTS5 side table on SQLite holds what a full reindex of the nodes would, after every write that can
 * change a node's indexed text or labels, compiled or a plain `sqlite3`'s, once caught up as a search catches it up
 * (drivine-cypher-spec#834): the per-node counts of each word its vocabulary gives, and the label's count of nodes and
 * summed length in its statistics row.
 */
class FullTextSideTableTest {
    private companion object { const val GRAPH = "g" }
    private val side = SqliteDdl(GRAPH).texts("Doc", listOf("body"))
    private val nodes = "${GRAPH}_node"
    private val stats = SqliteDdl(GRAPH).fullTextStats

    /** A store with the module's host functions, `drivine_fts_words` among them (`HostFunctions.ftsWords`). */
    private fun store() = SqliteStore()

    /** The side table and statistics row of the index on [label]'s [key] against a reindex of every node of the label from scratch. */
    private fun assertIndexed(store: SqliteStore, after: String, label: String = "Doc", key: String = "body") {
        val side = SqliteDdl(GRAPH).texts(label, listOf(key))
        // Caught up, as a library does before a search.
        SqliteSql.fullTextCatchUp(nodes, side, label, listOf(key)).forEach { store.sql(it) }
        store.sql("DROP TABLE IF EXISTS ref_v"); store.sql("DROP TABLE IF EXISTS ref")
        store.sql("CREATE VIRTUAL TABLE ref USING fts5(w, tokenize = 'ascii', detail = full, content = '', contentless_delete = 1)")
        store.sql("CREATE VIRTUAL TABLE ref_v USING fts5vocab(ref, 'instance')")
        store.sql("INSERT INTO ref (rowid, w) SELECT c.nid, ${SqliteFunctions.FTS_WORDS}(${SqliteSql.joinedText("c", listOf(key))}) FROM $nodes c WHERE ${SqliteSql.holdsLabel("c.labels", label)}")
        val vocab = "SELECT term, doc, offset FROM %s ORDER BY term, doc, offset"
        assertEquals(store.sql(vocab.format("ref_v")), store.sql(vocab.format("${side}_v")), "the side table of $label.$key after $after")
        val recount = store.sql("SELECT COUNT(*), COALESCE(SUM(length(${SqliteSql.joinedText("c", listOf(key))})), 0) FROM $nodes c WHERE ${SqliteSql.holdsLabel("c.labels", label)}")
        assertEquals(recount, store.sql("SELECT n, total_len FROM $stats WHERE object_name = '$side'"), "the statistics of $label.$key after $after")
        assertEquals(listOf(listOf("0")), store.sql(SqliteSql.fullTextBehind(side)), "the queue of $label.$key after $after")
    }

    @Test
    fun `the side table is what a full reindex gives after each write, compiled or plain`() = store().use { store ->
        store.run("CREATE (:Doc {id: 'a', body: 'Alpha beta, ALPHA'}), (:Doc {id: 'b', body: 'gamma'}), (:Other {id: 'o', body: 'alpha delta'}), (:Doc {id: 'n'})")
        store.fullTextIndex("Doc", "body")
        assertIndexed(store, "the index was made over the nodes there")
        listOf(
            "a node made" to "CREATE (:Doc {id: 'c', body: 'beta beta epsilon'})",
            "a property set" to "MATCH (n:Doc {id: 'a'}) SET n.body = 'zeta alpha'",
            "a map laid over" to "MATCH (n:Doc {id: 'b'}) SET n += {body: 'eta theta'}",
            "a map set whole" to "MATCH (n:Doc {id: 'c'}) SET n = {id: 'c', body: 'iota'}",
            "a property removed" to "MATCH (n:Doc {id: 'b'}) REMOVE n.body",
            "another property set" to "MATCH (n:Doc {id: 'a'}) SET n.title = 'kappa'",
            "the label gained" to "MATCH (n:Other {id: 'o'}) SET n:Doc",
            "the label lost" to "MATCH (n:Doc {id: 'c'}) REMOVE n:Doc",
            "a node merged" to "MERGE (n:Doc {id: 'm'}) ON CREATE SET n.body = 'lambda mu'",
            "a node merged again" to "MERGE (n:Doc {id: 'm'}) ON MATCH SET n.body = 'nu'",
            "a node deleted" to "MATCH (n:Doc {id: 'a'}) DETACH DELETE n",
            "a node of another label changed" to "MATCH (n:Doc {id: 'c'}) SET n.body = 'xi'",
        ).forEach { (after, cypher) -> store.run(cypher); assertIndexed(store, after) }
    }

    @Test
    fun `a node made and deleted in one statement, or between two catch-ups, leaves nothing in the queue or the side table`() = store().use { store ->
        store.run("CREATE (:Doc {id: 'a', body: 'alpha'})")
        store.fullTextIndex("Doc", "body")
        store.run("CREATE (n:Doc {id: 't', body: 'tau'}) WITH n DELETE n")
        assertEquals(listOf(listOf("0")), store.sql(SqliteSql.fullTextBehind(side)), "a node made and deleted at once is never queued")
        assertIndexed(store, "a node made and deleted in one statement")
        // Made, changed and deleted with no search between: the queue holds it until the delete takes it out.
        store.run("CREATE (:Doc {id: 'u', body: 'upsilon'})")
        store.run("MATCH (n:Doc {id: 'u'}) SET n.body = 'phi'")
        store.run("MATCH (n:Doc {id: 'a'}) SET n.body = 'chi'")
        store.run("MATCH (n:Doc {id: 'u'}) DELETE n")
        assertEquals(listOf(listOf("1")), store.sql(SqliteSql.fullTextBehind(side)), "the node left is queued")
        assertIndexed(store, "a node made, changed and deleted between two catch-ups")
    }

    @Test
    fun `a plain sqlite3 write is queued and caught up`() = store().use { store ->
        store.run("CREATE (:Doc {id: 'a', body: 'alpha'})")
        store.fullTextIndex("Doc", "body")
        // A write as plain sqlite3 makes one, no function of a library's registered: the triggers are SQL alone.
        store.sql("UPDATE $nodes SET props = json_set(props, '$.body', 'omicron pi') WHERE props ->> '$.id' = 'a'")
        store.sql("INSERT INTO $nodes (labels, props) VALUES ('[\"Doc\"]', '{\"id\":\"p\",\"body\":\"rho\"}')")
        assertEquals(listOf(listOf("1")), store.sql(SqliteSql.fullTextBehind(side)), "the queue holds the plain writes")
        assertIndexed(store, "plain sqlite3 writes")
        store.sql("DELETE FROM $nodes WHERE props ->> '$.id' = 'p'")
        assertIndexed(store, "a plain sqlite3 delete")
    }

    @Test
    fun `an index made over a label with no nodes yet has its statistics row, and takes the first node written`() = store().use { store ->
        store.fullTextIndex("Doc", "body")
        // A search reads its statistics from the row: one missing would leave it nothing to score by.
        assertEquals(listOf(listOf("0", "0")), store.sql("SELECT n, total_len FROM $stats WHERE object_name = '$side'"))
        assertIndexed(store, "the index was made over no nodes")
        store.run("CREATE (:Doc {id: 'a', body: 'alpha'})")
        assertIndexed(store, "the first node was made")
    }

    @Test
    fun `the index is made once, and dropped whole`() = store().use { store ->
        store.run("CREATE (:Doc {id: 'a', body: 'alpha'})")
        store.fullTextIndex("Doc", "body")
        store.fullTextIndex("Doc", "body")
        assertIndexed(store, "the index was made twice")
        val catalog = store.sql("SELECT object_name FROM ${GRAPH}_schema WHERE kind = 'FULLTEXT_INDEX'")
        assertEquals(listOf(listOf(side)), catalog, "the record names the side table")
        val made = { store.sql("SELECT name FROM sqlite_master WHERE name LIKE '$side%' ORDER BY name").flatten() }
        assertTrue(made().containsAll(listOf(side, "${side}_v", "${side}_q", "${side}_i", "${side}_d", "${side}_u")), "${made()}")
        // The record is listed while its side table is there, and not once it's gone, so an ensure makes the index again.
        val listed = { store.sql(SqliteDdl(GRAPH).listIndexesQuery(org.drivine.schema.SchemaItemKind.FULLTEXT_INDEX)).flatten().filterNotNull().joinToString() }
        assertTrue("Doc" in listed(), listed())
        store.sql("DROP TABLE $side")
        assertTrue("Doc" !in listed(), listed())
    }

    @Test
    fun `an index made again after its side table was dropped by hand holds every node of the label`() = store().use { store ->
        store.run("CREATE (:Doc {id: 'a', body: 'alpha beta'}), (:Doc {id: 'b', body: 'gamma'})")
        store.fullTextIndex("Doc", "body")
        // The statistics row and the triggers outlive the side table; an ensure makes the index again, as it isn't listed.
        // Till then the lookup finds no FTS5 table, so the library searches without it, as it would fail to read one gone.
        val lookup = FullTextSearch.lookup(SearchStore.SQLITE, GraphOptions(GRAPH), "Doc", listOf("body"))!!
        assertEquals(listOf(listOf<Any?>(side)), store.select(lookup.sql, lookup.parameters), "the lookup of the index made")
        store.sql("DROP TABLE ${side}_v")
        assertEquals(emptyList(), store.select(lookup.sql, lookup.parameters), "the lookup once the vocabulary is dropped")
        store.sql("DROP TABLE $side")
        assertEquals(emptyList(), store.select(lookup.sql, lookup.parameters), "the lookup once the side table is dropped")
        store.fullTextIndex("Doc", "body")
        assertIndexed(store, "the index was made again")
        assertEquals(listOf(listOf<Any?>(side)), store.select(lookup.sql, lookup.parameters), "the lookup of the index made again")
    }

    @Test
    fun `an index one of whose objects was dropped by hand is not listed, and made again it is listed and kept`() {
        val vector = org.drivine.schema.VectorIndexSpec("Doc", "e", 2, org.drivine.schema.SimilarityFunction.COSINE)
        val vectorSide = SqliteDdl(GRAPH).vectors("Doc", "e")
        // The statistics table is every full-text index's, whose triggers write to it.
        val shapes = listOf(
            Triple("full text", side, listOf("", "_q", "_v", "_i", "_d", "_u").map { side + it } + stats),
            Triple("vector", vectorSide, listOf("", "_q", "_i", "_d", "_u").map { vectorSide + it }),
        )
        for ((what, table, names) in shapes) for (name in names) store().use { store ->
            fun make() = if (what == "vector") SqliteDdl(GRAPH).createIndex(vector, null).forEach { store.sql((it as org.drivine.cypher.store.ddl.DdlStatement.Text).statement) }
            else store.fullTextIndex("Doc", "body")
            val kind = if (what == "vector") org.drivine.schema.SchemaItemKind.VECTOR_INDEX else org.drivine.schema.SchemaItemKind.FULLTEXT_INDEX
            fun listed() = store.sql(SqliteDdl(GRAPH).listIndexesQuery(kind)).joinToString().contains("Doc")
            store.run("CREATE (:Doc {id: 'a', body: 'alpha', e: [1.0, 0.0]}), (:Doc {id: 'b', body: 'beta', e: [0.0, 1.0]})")
            make()
            assertTrue(listed(), "$what is listed once made")
            val type = store.sql("SELECT type FROM sqlite_master WHERE name = '$name'").single().single()
            if (name == "${table}_v") store.sql("DROP TABLE $name") else if (type == "trigger") store.sql("DROP TRIGGER $name") else {
                if (name == table) store.sql("DROP TABLE IF EXISTS ${table}_v")
                store.sql("DROP TABLE $name")
            }
            assertFalse(listed(), "$what with $name dropped by hand is not listed, so an ensure makes it again")
            // A search's lookup asks what the listing asks, so it reads no side table an ensure would make again (#987).
            val lookup = FullTextSearch.lookup(SearchStore.SQLITE, GraphOptions(GRAPH), "Doc", listOf("body"))!!
            if (what == "full text") assertEquals(emptyList(), store.select(lookup.sql, lookup.parameters), "the lookup with $name dropped by hand")
            // Written while a trigger is gone, as writes then go on: the side table falls behind them, and made again it is
            // emptied and derived anew, not left holding the rows of the nodes changed meanwhile (#989).
            if (type == "trigger") {
                store.sql("UPDATE $nodes SET props = json_set(props, '$.body', 'epsilon', '$.e', json('[0.5, 0.5]')) WHERE props ->> '$.id' = 'a'")
                store.sql("DELETE FROM $nodes WHERE props ->> '$.id' = 'b'")
            }
            make()
            assertTrue(listed(), "$what made again after $name was dropped")
            if (what == "full text") assertEquals(listOf(listOf<Any?>(table)), store.select(lookup.sql, lookup.parameters), "the lookup once made again after $name was dropped")
            store.sql("UPDATE $nodes SET props = json_set(props, '$.body', 'gamma') WHERE props ->> '$.id' = 'a'")
            store.sql("DELETE FROM $nodes WHERE props ->> '$.id' = 'b'")
            store.sql("INSERT INTO $nodes (labels, props) VALUES ('[\"Doc\"]', '{\"id\": \"c\", \"body\": \"delta\"}')")
            if (what == "full text") assertIndexed(store, "$name dropped by hand and the index made again")
            if (what == "vector") {
                SqliteSql.vectorCatchUp(nodes, vectorSide, "Doc", "e", 2).forEach { store.sql(it) }
                assertEquals(
                    store.sql("SELECT c.nid, hex(${SqliteFunctions.VECTOR_PACK}(c.props -> '$.\"e\"', 2)) FROM $nodes c WHERE ${SqliteSql.holdsLabel("c.labels", "Doc")} AND c.props -> '$.\"e\"' IS NOT NULL ORDER BY c.nid"),
                    store.sql("SELECT nid, hex(embedding) FROM $vectorSide ORDER BY nid"),
                    "the vector side table after $name was dropped by hand and the index made again, against every node packed anew",
                )
            }
        }
    }

    @Test
    fun `an index whose objects are all there is made again as it stands, its side table not emptied`() = store().use { store ->
        val odd = "It's \\label"
        val vector = org.drivine.schema.VectorIndexSpec(odd, "e", 2, org.drivine.schema.SimilarityFunction.COSINE)
        val vectorSide = SqliteDdl(GRAPH).vectors(odd, "e")
        val oddSide = SqliteDdl(GRAPH).texts(odd, listOf("body"))
        fun make() {
            store.fullTextIndex(odd, "body")
            SqliteDdl(GRAPH).createIndex(vector, null).forEach { store.sql((it as org.drivine.cypher.store.ddl.DdlStatement.Text).statement) }
        }
        store.run("CREATE (:`$odd` {id: 'a', body: 'alpha', e: [1.0, 0.0]})")
        make()
        SqliteSql.vectorCatchUp(nodes, vectorSide, odd, "e", 2).forEach { store.sql(it) }
        // A row no node gives, in each side table: the heal, were it to run, would take it out (#989).
        store.sql("UPDATE $vectorSide SET embedding = x'00'")
        store.sql("INSERT INTO $oddSide (rowid, w) VALUES (999, 'marker')")
        make()
        assertEquals(listOf(listOf<String?>("00")), store.sql("SELECT hex(embedding) FROM $vectorSide"), "the vector side table made again")
        assertEquals(listOf(listOf<String?>("1")), store.sql("SELECT COUNT(*) FROM ${oddSide}_v WHERE term = 'marker'"), "the FTS5 table made again")
    }

    @Test
    fun `a node of several labels, a label of quotes and backslashes, and two indexes of one label are each kept`() = store().use { store ->
        val odd = "It's \\label"
        store.run("CREATE (:Doc:`$odd` {id: 'a', body: 'alpha', title: 'one two'}), (:`$odd` {id: 'b', body: 'beta'})")
        store.fullTextIndex("Doc", "body")
        store.fullTextIndex(odd, "body")
        store.fullTextIndex("Doc", "title")
        fun assertAll(after: String) {
            assertIndexed(store, after)
            assertIndexed(store, after, odd, "body")
            assertIndexed(store, after, "Doc", "title")
        }
        assertAll("the indexes were made")
        store.run("MATCH (n:Doc {id: 'a'}) SET n.title = 'three', n.body = 'delta'")
        assertAll("both indexed properties were set")
        store.run("MATCH (n:`$odd` {id: 'b'}) SET n:Doc")
        assertAll("a node of the odd label gained the other")
        store.run("MATCH (n:`$odd` {id: 'a'}) REMOVE n:Doc")
        assertAll("one of two labels was lost")
        store.run("MATCH (n {id: 'b'}) DETACH DELETE n")
        assertAll("the node of several labels was deleted")
    }

    @Test
    fun `an index of form 2, a record alone on a store with no FTS5 table, is dropped`() = store().use { store ->
        // As a version before drivine-cypher-spec#834 recorded it: no side table, no statistics table, no triggers.
        store.sql("INSERT INTO ${GRAPH}_schema (kind, label, properties, name, object_name, details) VALUES ('FULLTEXT_INDEX', 'Doc', '[\"body\"]', 'Doc_body_fulltext', NULL, '{\"form\": 2}')")
        SqliteDdl(GRAPH).dropIndex(org.drivine.cypher.store.ddl.CatalogItem(org.drivine.schema.SchemaItemKind.FULLTEXT_INDEX, "Doc", listOf("body")))
            .forEach { store.sql((it as org.drivine.cypher.store.ddl.DdlStatement.Text).statement) }
        assertEquals(listOf(listOf("0")), store.sql("SELECT COUNT(*) FROM ${GRAPH}_schema WHERE kind = 'FULLTEXT_INDEX'"))
        // And made again in form 3, whole.
        store.run("CREATE (:Doc {id: 'a', body: 'alpha'})")
        store.fullTextIndex("Doc", "body")
        assertIndexed(store, "the index was made again in form 3")
    }

    @Test
    fun `whether the side table is behind is read without SQLite's write lock, which the catch-up takes though it writes nothing`() {
        val file = java.io.File.createTempFile("fts5-lock", ".db")
        try {
            fun open() = java.sql.DriverManager.getConnection("jdbc:sqlite:${file.path}").also { c ->
                c.createStatement().use { it.execute("PRAGMA busy_timeout = 0") }
                org.sqlite.Function.create(c, SqliteFunctions.FTS_WORDS, object : org.sqlite.Function() {
                    @OptIn(org.drivine.DrivineInternalApi::class)
                    override fun xFunc() = result(org.drivine.cypher.api.FullTextSearch.words(value_text(0)))
                }, 1, org.sqlite.Function.FLAG_DETERMINISTIC)
            }
            open().use { searcher ->
                open().use { writer ->
                    searcher.createStatement().use { s ->
                        s.execute("PRAGMA journal_mode = WAL")
                        SqliteDdl(GRAPH).ddl.forEach { s.execute(it.trimIndent()) }
                        SqliteDdl(GRAPH).createIndex(org.drivine.schema.FullTextIndexSpec("Doc", listOf("body")), null)
                            .forEach { s.execute((it as org.drivine.cypher.store.ddl.DdlStatement.Text).statement) }
                    }
                    // Another connection writes: SQLite takes one writer at a time.
                    writer.createStatement().use { it.execute("BEGIN IMMEDIATE") }
                    searcher.createStatement().use { s ->
                        s.executeQuery(SqliteSql.fullTextBehind(side)).use { r -> r.next(); assertEquals(0, r.getInt(1)) }
                        // So a library runs the catch-up only where the table is behind: run before every search, it would wait on every writer.
                        val locked = runCatching { s.execute(SqliteSql.fullTextCatchUp(nodes, side, "Doc", listOf("body")).first()) }.exceptionOrNull()
                        assertTrue(locked?.message?.contains("locked") == true, "$locked")
                    }
                    writer.createStatement().use { it.execute("ROLLBACK") }
                }
            }
        } finally {
            listOf("", "-wal", "-shm").forEach { java.io.File(file.path + it).delete() }
        }
    }

    /** The search plan of [query] over `Doc.body`, with the index's [fts5] side table, or none: a scan of every node of the label. */
    private fun plan(query: String, fts5: String?) =
        FullTextSearch.plan(SearchStore.SQLITE, GraphOptions(GRAPH), SearchRequest(listOf("Doc"), listOf("body"), query, SearchIndex(fts5 = fts5))) as SearchPlan

    /** Each node [plan]'s `sql` finds on [store], by its `id`, and its score. */
    private fun scores(store: SqliteStore, plan: SearchPlan): Map<String, Double> =
        store.select("SELECT s.props ->> '$.id', s.score FROM (\n${plan.sql}\n) s", plan.parameters).associate { it[0] as String to (it[1] as Number).toDouble() }

    /**
     * A searcher and a writer, two connections to one WAL file, each with the functions a library registers: so the writer's
     * write lands while the searcher's transaction is open, as another process's would.
     */
    private fun twoConnections(test: (searcher: SqliteStore, writer: SqliteStore) -> Unit) {
        val file = java.io.File.createTempFile("fts5-snapshot", ".db")
        try {
            SqliteStore(url = "jdbc:sqlite:${file.path}").use { searcher ->
                searcher.execute("PRAGMA journal_mode = WAL")
                searcher.registerSearchFunctions()
                searcher.rows("CREATE (:Doc {id: 'a', body: 'alpha beta'}), (:Doc {id: 'b', body: 'alpha gamma gamma'}), (:Doc {id: 'c', body: 'delta'})")
                searcher.fullTextIndex("Doc", "body")
                SqliteStore(url = "jdbc:sqlite:${file.path}").use { writer -> test(searcher, writer) }
            }
        } finally {
            listOf("", "-wal", "-shm").forEach { java.io.File(file.path + it).delete() }
        }
    }

    /** The write the tests land between `behind` and `sql`: a node of the label, its indexed text unchanged. */
    private fun SqliteStore.touch() = rows("MATCH (n:Doc {id: 'a'}) SET n.extra = 1")

    @Test
    fun `behind, the catch-up and the search read one snapshot in one transaction, so a write between them misses no node`() = twoConnections { searcher, writer ->
        val indexed = plan("alpha", side)
        // The first search reads the new index's words once and stamps its record with the tables' version (#940).
        indexed.catchUp.forEach { searcher.execute(it) }
        // As a library runs a search: BEGIN (deferred), then behind, which takes the snapshot that sql reads too.
        searcher.execute("BEGIN")
        assertEquals(listOf(listOf("0")), searcher.sql(indexed.behind!!), "the side table is caught up as the search begins")
        // Another connection changes a node of the label but not its text: the trigger takes the node out of the side
        // table and queues it, which the searcher's snapshot doesn't see.
        writer.touch()
        assertEquals(listOf(listOf("1")), writer.sql(indexed.behind!!), "the write is queued, for the writer")
        val byIndex = scores(searcher, indexed)
        assertEquals(scores(searcher, plan("alpha", null)), byIndex, "the index's search on the searcher's snapshot")
        assertEquals(setOf("a", "b"), byIndex.keys, "the node the writer touched is still found")
        searcher.execute("COMMIT")
        // The next search sees the write, and catches the side table up before it reads it.
        assertEquals(listOf(listOf("1")), searcher.sql(indexed.behind!!), "the next search finds the queue behind")
        indexed.catchUp.forEach { searcher.execute(it) }
        assertEquals(scores(searcher, plan("alpha", null)), scores(searcher, indexed), "the next search, caught up")
    }

    @Test
    fun `behind and the search run as statements apart read two states, and miss a node whose text never changed`() = twoConnections { searcher, writer ->
        val indexed = plan("alpha", side)
        // The first search reads the new index's words once and stamps its record with the tables' version (#940).
        indexed.catchUp.forEach { searcher.execute(it) }
        // Why the contract asks for one transaction: each statement of its own reads the store as it is then.
        assertEquals(listOf(listOf("0")), searcher.sql(indexed.behind!!), "the side table is caught up as the search begins")
        writer.touch()
        val scanned = scores(searcher, plan("alpha", null))
        assertEquals(setOf("a", "b"), scanned.keys, "the scan finds both nodes")
        assertEquals(setOf("b"), scores(searcher, indexed).keys, "the index's search, after behind gave 0, misses the node out of the side table")
    }

    @Test
    fun `a side table whose figures' row was deleted by hand fails the search, rather than finding nothing`() = store().use { store ->
        store.registerSearchFunctions()
        store.rows("CREATE (:Doc {id: 'a', body: 'alpha beta'}), (:Doc {id: 'b', body: 'alpha'})")
        store.fullTextIndex("Doc", "body")
        val indexed = plan("alpha", side)
        // The first search reads the new index's words once and stamps its record with the tables' version (#940).
        indexed.catchUp.forEach { store.sql(it) }
        assertEquals(setOf("a", "b"), scores(store, indexed).keys, "the index's search with its figures")
        store.sql("DELETE FROM $stats WHERE object_name = '$side'")
        assertEquals(listOf(listOf("0")), store.sql(indexed.behind!!), "nothing is queued")
        val failed = assertFailsWith<SQLException> { scores(store, indexed) }
        assertTrue(failed.message?.contains("figures") == true, "${failed.message}")
        // A search without the index reads no figures, and finds the nodes.
        assertEquals(setOf("a", "b"), scores(store, plan("alpha", null)).keys, "the scan")
    }
}
