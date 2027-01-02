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
 * A search of more labels than the index's scores over the index's nodes, those of its label, as Neo4j's index scores its
 * own, and its other labels only keep some of them as hits (liberation-data/drivine-cypher-spec#1024): search.yaml's
 * "Further labels" on SQLite, with the FTS5 index and without it. Scored over the nodes of every label instead, a term
 * common among the index's nodes but rare among those kept weighed more, and the case's hits came in another order.
 */
class FullTextLabelsTest {

    private val spec: JsonNode = ObjectMapper(YAMLFactory()).readTree(File("../search.yaml"))

    private val case: JsonNode = spec["cases"].single { it["name"].asText() == "Further labels" }

    @Test
    fun `the case's hits come as Neo4j gives them, with the FTS5 index and without it`() {
        forEachIndex { store, index ->
            var checked = 0
            for (step in case["steps"]) {
                val search = step["search"]
                val hits = ranked(store, request(search, index)).take(search["topK"].asInt()).map { it.first }
                step["ranked"]?.let { assertEquals(it.map(JsonNode::asText), hits, "$search ${index.fts5}") }
                step["ids"]?.let { assertEquals(it.map(JsonNode::asText).sorted(), hits.sorted(), "$search ${index.fts5}") }
                checked++
            }
            assertTrue(checked >= 3, "checked $checked")
        }
    }

    @Test
    fun `a further label keeps hits and leaves each score as the index's label alone gives it`() {
        forEachIndex { store, index ->
            val all = ranked(store, SearchRequest(listOf("Memo"), listOf("body"), "kelp moss", index)).toMap()
            val kept = ranked(store, SearchRequest(listOf("Memo", "Pinned"), listOf("body"), "kelp moss", index)).toMap()
            assertEquals(setOf("mp", "mq", "mr"), kept.keys)
            // The best of the index's hits is kept, so each is scored against the same best, and to the last bit.
            assertEquals(kept, all.filterKeys { it in kept })
            // Where the index's best isn't kept, each hit kept is scored against the best of those kept, as Neo4j's head
            // scores them: ms1 holds both words, and of the Pinned mq and mr hold one each.
            val every = ranked(store, SearchRequest(listOf("Memo"), listOf("body"), "moss fern", index))
            assertEquals("ms1", every.first().first)
            val pinned = ranked(store, SearchRequest(listOf("Memo", "Pinned"), listOf("body"), "moss fern", index))
            assertEquals(setOf("mq", "mr"), pinned.map { it.first }.toSet())
            assertEquals(1.0, pinned.first().second)
            val (best, other) = pinned.map { it.first }
            val among = every.toMap()
            assertEquals(among.getValue(other) / among.getValue(best), pinned[1].second, 1e-12)
        }
    }

    @Test
    fun `every query keeps the hits of the index's label that carry the others, each against the best of those kept`() {
        val more = "CREATE (:Memo:Pinned:`It's \\label` {id: 'mx', body: 'kelp moss kelp'}), (:Memo:`It's \\label` {id: 'my', body: 'fern reed'})"
        val queries = listOf(
            "kelp moss", "moss", "+moss kelp", "kelp -fern", "moss -kelp", "ke*", "mo* -reed", "\"kelp fern\"", "\"moss moss\"",
            "\"kelp moss kelp\" fern", "fern reed",
        )
        forEachIndex(more) { store, index ->
            for (query in queries) {
                val every = ranked(store, SearchRequest(listOf("Memo"), listOf("body"), query, index))
                for (further in listOf(listOf("Pinned"), listOf("It's \\label"), listOf("Pinned", "It's \\label"), listOf("Nowhere"))) {
                    val carriers = store.select("SELECT props ->> '$.id', labels FROM g_node").filter { (_, labels) ->
                        further.all { (labels as String).contains(ObjectMapper().writeValueAsString(it)) }
                    }.map { it[0] as String }.toSet()
                    assertEquals(further == listOf("Nowhere"), carriers.isEmpty(), "$further")
                    val expected = every.filter { it.first in carriers }
                    val kept = ranked(store, SearchRequest(listOf("Memo") + further, listOf("body"), query, index))
                    val what = "$query $further ${index.fts5}"
                    assertEquals(expected.map { it.first }.toSet(), kept.map { it.first }.toSet(), what)
                    if (expected.isEmpty()) continue
                    val best = expected.maxOf { it.second }
                    assertEquals(1.0, kept.first().second, what)
                    expected.forEach { (id, score) -> assertEquals(score / best, kept.toMap().getValue(id), 1e-12, "$what $id") }
                }
            }
        }
    }

    /** Runs [check] over search.yaml's graph and [more] on SQLite, with no FTS5 index given, and then with the one made. */
    private fun forEachIndex(more: String? = null, check: (SqliteStore, SearchIndex) -> Unit) {
        SqliteStore().use { store ->
            store.registerSearchFunctions()
            store.rows(spec["graph"].asText())
            more?.let { store.rows(it) }
            check(store, SearchIndex())
            store.fullTextIndex("Memo", "body")
            val side = store.sql("SELECT object_name FROM g_schema WHERE kind = 'FULLTEXT_INDEX' AND label = 'Memo'").single().single()
            check(store, SearchIndex(fts5 = requireNotNull(side)))
        }
    }

    private fun request(search: JsonNode, index: SearchIndex) = SearchRequest(
        listOf(search["label"].asText()) + search["labels"]?.map(JsonNode::asText).orEmpty(),
        search["properties"].map(JsonNode::asText),
        search["query"].asText(),
        index,
    )

    /** The hits of [request], each `id` and score, best first and by `nid` among equals, as a library orders them. */
    private fun ranked(store: SqliteStore, request: SearchRequest): List<Pair<String, Double>> {
        val plan = FullTextSearch.plan(SearchStore.SQLITE, GraphOptions(SqliteStore.GRAPH), request) as SearchPlan
        plan.catchUp.forEach { store.execute(it) }
        return store.select("SELECT s.props ->> '$.id', s.score FROM (\n${plan.sql}\n) s ORDER BY s.score DESC, s.nid", plan.parameters)
            .map { (it[0] as String) to (it[1] as Number).toDouble() }
    }
}
