package org.drivine.cypher

import org.drivine.cypher.store.SqliteFunctions
import org.drivine.cypher.store.SqliteSql
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.cypher.text.SearchText
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A full-text index's FTS5 side table on SQLite whose words were read by other tables than this version's, or by tables its
 * record doesn't name, as an index made before the record kept them, is read again by the search that next catches it up,
 * and its record given this version's (liberation-data/drivine-cypher-spec#940): its words are then what a full reindex
 * gives, and the next search isn't held up by it.
 */
class FullTextRetokenizeTest {
    private companion object { const val GRAPH = "g" }
    private val ddl = SqliteDdl(GRAPH)
    private val side = ddl.texts("Doc", listOf("body"))
    private val nodes = ddl.nodes

    private fun behind(store: SqliteStore) = store.sql(SqliteSql.fullTextBehind(side, ddl.catalog)).single().single()

    /** What a search runs where [behind] tells. */
    private fun caughtUp(store: SqliteStore) =
        (SqliteSql.fullTextRetokenized(nodes, side, "Doc", ddl.catalog) + SqliteSql.fullTextCatchUp(nodes, side, "Doc", listOf("body"))).forEach { store.sql(it) }

    private fun words(store: SqliteStore) = store.sql("SELECT details ->> '$.words' FROM ${ddl.catalog} WHERE object_name = '$side'").single().single()

    /** The side table's vocabulary against a reindex of every node of the label from scratch. */
    private fun assertReindexed(store: SqliteStore, after: String) {
        store.sql("DROP TABLE IF EXISTS ref_v"); store.sql("DROP TABLE IF EXISTS ref")
        store.sql("CREATE VIRTUAL TABLE ref USING fts5(w, tokenize = 'ascii', detail = full, content = '', contentless_delete = 1)")
        store.sql("CREATE VIRTUAL TABLE ref_v USING fts5vocab(ref, 'instance')")
        store.sql("INSERT INTO ref (rowid, w) SELECT c.nid, ${SqliteFunctions.FTS_WORDS}(${SqliteSql.joinedText("c", listOf("body"))}) FROM $nodes c WHERE ${SqliteSql.holdsLabel("c.labels", "Doc")}")
        val vocab = "SELECT term, doc, offset FROM %s ORDER BY term, doc, offset"
        assertEquals(store.sql(vocab.format("ref_v")), store.sql(vocab.format("${side}_v")), "the side table after $after")
    }

    @Test
    fun `an index whose record names no tables, as one made before it kept them, is read again once and given this version's`() = SqliteStore().use { store ->
        store.run("CREATE (:Doc {body: 'Alpha beta'}), (:Doc {body: 'ΟΔΟΣ gamma'}), (:Other {body: 'delta'})")
        store.fullTextIndex("Doc", "body")
        assertEquals(null, words(store))
        assertEquals("1", behind(store), "a record that names no tables")
        caughtUp(store)
        assertEquals(SearchText.tablesVersion, words(store))
        assertEquals("0", behind(store), "the record names this version's, and the queue is empty")
        assertReindexed(store, "it was read again")
    }

    @Test
    fun `an index read by other tables is read again, its words what a reindex gives, and its record this version's`() = SqliteStore().use { store ->
        store.run("CREATE (:Doc {body: 'Alpha beta'}), (:Doc {body: 'ΟΔΟΣ gamma'})")
        store.fullTextIndex("Doc", "body")
        caughtUp(store)
        // Words read otherwise, as other tables would have: one node's replaced, and the record naming another version.
        store.sql("DELETE FROM $side WHERE rowid = (SELECT MIN(nid) FROM $nodes)")
        store.sql("INSERT INTO $side (rowid, w) SELECT MIN(nid), 'stale words' FROM $nodes")
        store.sql("UPDATE ${ddl.catalog} SET details = json_set(details, '$.words', 'another') WHERE object_name = '$side'")
        assertEquals("1", behind(store))
        caughtUp(store)
        assertEquals(SearchText.tablesVersion, words(store))
        assertEquals("0", behind(store))
        assertReindexed(store, "it was read again")
    }

    @Test
    fun `each index of a label is read again by its own record, another's left as it was`() = SqliteStore().use { store ->
        store.run("CREATE (:Doc {body: 'Alpha beta', title: 'Gamma'})")
        store.fullTextIndex("Doc", "body")
        store.fullTextIndex("Doc", "title")
        val title = ddl.texts("Doc", listOf("title"))
        fun wordsOf(side: String) = store.sql("SELECT details ->> '$.words' FROM ${ddl.catalog} WHERE object_name = '$side'").single().single()
        caughtUp(store)
        assertEquals(SearchText.tablesVersion, wordsOf(side))
        assertEquals(null, wordsOf(title), "the title's record, which the body's catch-up doesn't stamp")
        assertEquals(listOf(listOf("1")), store.sql(SqliteSql.fullTextBehind(title, ddl.catalog)))
        (SqliteSql.fullTextRetokenized(nodes, title, "Doc", ddl.catalog) + SqliteSql.fullTextCatchUp(nodes, title, "Doc", listOf("title"))).forEach { store.sql(it) }
        assertEquals(SearchText.tablesVersion, wordsOf(title))
        assertEquals(listOf(listOf("0")), store.sql(SqliteSql.fullTextBehind(title, ddl.catalog)))
        assertEquals(listOf(listOf("1")), store.sql("SELECT COUNT(*) FROM ${title}_v WHERE term = (SELECT term FROM ${title}_v LIMIT 1)"))
    }

    @Test
    fun `an index read by this version's tables is not read again`()= SqliteStore().use { store ->
        store.run("CREATE (:Doc {body: 'Alpha beta'})")
        store.fullTextIndex("Doc", "body")
        caughtUp(store)
        // A side table left as it is: were it read again, the words put here would be gone.
        store.sql("INSERT INTO $side (rowid, w) VALUES (999, 'kept')")
        assertEquals("0", behind(store))
        caughtUp(store)
        assertEquals(listOf(listOf("1")), store.sql("SELECT COUNT(*) FROM ${side}_v WHERE term = 'kept'"))
    }

    @Test
    fun `a record of a later release is left as it is, and one of an earlier release or other tables of this one read again`() = SqliteStore().use { store ->
        store.run("CREATE (:Doc {body: 'Alpha beta'})")
        store.fullTextIndex("Doc", "body")
        caughtUp(store)
        val release = SearchText.tablesRelease
        for ((words, stale) in listOf(
            "${release + 1}:0000000000000000" to false, // a library of a later version wrote it: left as it is
            "${release - 1}:0000000000000000" to true,  // an earlier release
            "$release:0000000000000000" to true,        // this release, other tables
            "0123456789abcdef" to true,                 // no release, as a version of no release would read
            "" to true,                                 // none at all
            "x$release:0000000000000000" to true,       // a release that isn't a number
            SearchText.tablesVersion to false,
        )) {
            store.sql("UPDATE ${ddl.catalog} SET details = json_set(details, '$.words', '$words') WHERE object_name = '$side'")
            assertEquals(if (stale) "1" else "0", behind(store), words)
            caughtUp(store)
            assertEquals(if (stale) SearchText.tablesVersion else words, words(store), words)
        }
        // A number rather than a text, even of a later release, names no tables: read again.
        store.sql("UPDATE ${ddl.catalog} SET details = json_set(details, '$.words', ${release + 1}) WHERE object_name = '$side'")
        assertEquals("1", behind(store))
        caughtUp(store)
        assertEquals(SearchText.tablesVersion, words(store))
    }
}
