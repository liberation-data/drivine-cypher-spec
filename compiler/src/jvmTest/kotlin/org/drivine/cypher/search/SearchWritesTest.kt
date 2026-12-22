package org.drivine.cypher.search

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import org.drivine.cypher.SqliteStore
import org.drivine.cypher.api.FullTextSearch
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.SearchIndex
import org.drivine.cypher.api.SearchPlan
import org.drivine.cypher.api.SearchRequest
import org.drivine.cypher.api.SearchStore
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * search.yaml's `writes` on SQLite (liberation-data/drivine-cypher-spec#834): after each write, compiled or plain SQL, a
 * search through the FTS5 index the triggers and the plan's catch-up keep gives Neo4j's nodes, scored to the last bit as
 * a search that reads every node's text, and as the same search of a store made afresh with the nodes as they stand.
 */
class SearchWritesTest {

    private val writes: JsonNode = ObjectMapper(YAMLFactory()).readTree(File("../search.yaml"))["writes"]
    private val label = writes["index"]["label"].asText()
    private val properties = writes["index"]["properties"].map { it.asText() }

    @Test
    fun `each search after search_yaml's writes gives Neo4j's nodes, scored as a scan and as an index made afresh`() {
        SqliteStore().use { store ->
            store.registerSearchFunctions()
            store.rows(writes["graph"].asText())
            val side = indexed(store)
            var searched = 0
            var plain = 0
            for (step in writes["steps"]) {
                step["write"]?.let { store.rows(it.asText()) }
                step["plain"]?.let { store.execute(it["sqlite"].asText().replace("{nodes}", "${SqliteStore.GRAPH}_node")); plain++ }
                val search = step["search"] ?: continue
                val query = search["query"].asText()
                val kept = scores(store, query, SearchIndex(fts5 = side))
                assertEquals(step["ids"].map { it.asText() }.sorted(), kept.keys.sorted(), "the nodes '$query' finds after the steps before it")
                assertEquals(kept, scores(store, query, SearchIndex()), "'$query' through the index and by every node's text")
                assertEquals(kept, afresh(store, query), "'$query' through the index kept and through one made afresh")
                searched++
            }
            assertTrue(searched >= 20 && plain == 3, "searched $searched, plain writes $plain")
        }
    }

    /** Makes the section's index as `ensure` makes it, and gives its FTS5 table. */
    private fun indexed(store: SqliteStore): String {
        store.fullTextIndex(label, *properties.toTypedArray())
        return requireNotNull(store.sql("SELECT object_name FROM ${SqliteStore.GRAPH}_schema WHERE kind = 'FULLTEXT_INDEX' AND label = '$label'").single().single())
    }

    /**
     * Each node [query] finds, by its `id`, and its score, as a library runs the plan: where it reads the FTS5 table, its
     * `behind` asked first, and its catch-up run only where that gives 1.
     */
    private fun scores(store: SqliteStore, query: String, index: SearchIndex): Map<String, Double> {
        val plan = FullTextSearch.plan(SearchStore.SQLITE, GraphOptions(SqliteStore.GRAPH), SearchRequest(listOf(label), properties, query, index)) as SearchPlan
        plan.behind?.let { behind -> if (store.sql(behind).single().single() == "1") plan.catchUp.forEach { store.execute(it) } }
        return store.select(
            "SELECT c.props ->> '\$.id', s.score FROM (\n${plan.sql}\n) s JOIN ${SqliteStore.GRAPH}_node c ON c.nid = s.nid",
            plan.parameters,
        ).associate { it[0] as String to (it[1] as Number).toDouble() }
    }

    /** [query]'s scores on a new store holding [store]'s nodes as they stand, each under its own `nid`, indexed from scratch. */
    private fun afresh(store: SqliteStore, query: String): Map<String, Double> = SqliteStore().use { fresh ->
        fresh.registerSearchFunctions()
        for (row in store.select("SELECT nid, labels, props FROM ${SqliteStore.GRAPH}_node ORDER BY nid")) {
            fun text(value: Any?) = "'" + (value as String).replace("'", "''") + "'"
            fresh.execute("INSERT INTO ${SqliteStore.GRAPH}_node (nid, labels, props) VALUES (${row[0]}, ${text(row[1])}, ${text(row[2])})")
        }
        scores(fresh, query, SearchIndex(fts5 = indexed(fresh)))
    }
}
