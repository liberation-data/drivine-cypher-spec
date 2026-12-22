package org.drivine.cypher

import org.drivine.cypher.store.SqliteFunctions
import org.drivine.cypher.store.SqliteSql
import org.drivine.cypher.store.ddl.SqliteDdl
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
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

    /** The module's words, as `FullTextSearch.words` writes them: lower-cased, split where a search's terms split, each in hex. */
    private fun words(text: String?): String = (text ?: "").lowercase(java.util.Locale.ROOT)
        .split(Regex("[^\\p{IsAlphabetic}\\p{Nd}_]+")).filter { it.isNotEmpty() }
        .joinToString(" ") { w -> w.toByteArray().joinToString("") { "%02x".format(it) } }

    private fun store() = SqliteStore().also { store ->
        store.register(SqliteFunctions.FTS_WORDS, object : org.sqlite.Function() {
            override fun xFunc() = result(words(value_text(0)))
        }, 1)
    }

    /** Catches the side table up, as a library does before a search. */
    private fun caughtUp(store: SqliteStore) = SqliteSql.fullTextCatchUp(nodes, side, "Doc", listOf("body")).forEach { store.sql(it) }

    /** The side table and statistics row against a reindex of every node of the label from scratch. */
    private fun assertIndexed(store: SqliteStore, after: String) {
        caughtUp(store)
        store.sql("DROP TABLE IF EXISTS ref_v"); store.sql("DROP TABLE IF EXISTS ref")
        store.sql("CREATE VIRTUAL TABLE ref USING fts5(w, tokenize = 'ascii', detail = full, content = '', contentless_delete = 1)")
        store.sql("CREATE VIRTUAL TABLE ref_v USING fts5vocab(ref, 'instance')")
        store.sql("INSERT INTO ref (rowid, w) SELECT c.nid, ${SqliteFunctions.FTS_WORDS}(${SqliteSql.joinedText("c", listOf("body"))}) FROM $nodes c WHERE ${SqliteSql.holdsLabel("c.labels", "Doc")}")
        val vocab = "SELECT term, doc, offset FROM %s ORDER BY term, doc, offset"
        assertEquals(store.sql(vocab.format("ref_v")), store.sql(vocab.format("${side}_v")), "the side table after $after")
        val recount = store.sql("SELECT COUNT(*), COALESCE(SUM(length(${SqliteSql.joinedText("c", listOf("body"))})), 0) FROM $nodes c WHERE ${SqliteSql.holdsLabel("c.labels", "Doc")}")
        assertEquals(recount, store.sql("SELECT n, total_len FROM $stats WHERE object_name = '$side'"), "the statistics after $after")
        assertEquals(listOf(listOf("0")), store.sql(SqliteSql.fullTextBehind(side)), "the queue after $after")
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
}
