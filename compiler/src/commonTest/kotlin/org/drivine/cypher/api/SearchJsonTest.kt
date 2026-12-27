package org.drivine.cypher.api

import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.ObjectNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A full-text search asked of [CompileJson.compile] ([SearchJson]) where the golden doesn't reach: a request that is no
 * request, the routing beside a `cypher` request, a label given alone, a blank index name, and [FullTextSearch.indexLimit], with a root label beyond the first.
 */
@OptIn(org.drivine.DrivineInternalApi::class)
class SearchJsonTest {

    private fun search(store: String, search: String, graph: String? = "{\"name\": \"g\"}") =
        CompileJson.compile("{\"store\": \"$store\"${graph?.let { ", \"graph\": $it" } ?: ""}, \"search\": $search}")

    private fun error(message: String) = "{\"error\":${CypherJson.writeValueAsString(message)}}"

    @Test
    fun aSearchRequestThatIsNoRequestSaysWhatItLacks() {
        val cases = listOf(
            search("redis", "{\"labels\": [\"A\"], \"properties\": [\"t\"], \"query\": \"x\"}") to
                "No store redis: postgres, oracle, sqlite, neo4j, memgraph or falkordb.",
            search("postgres", "{\"labels\": [\"A\"], \"properties\": [\"t\"], \"query\": \"x\"}", graph = null) to
                "A request gives its graph: {\"name\": …}.",
            search("postgres", "{\"labels\": [\"A\"], \"properties\": [\"t\"]}") to "A request's search gives its query as text.",
            search("postgres", "{\"labels\": [\"A\"], \"properties\": [\"t\"], \"query\": 1}") to "A request gives query as text.",
            search("postgres", "{\"properties\": [\"t\"], \"query\": \"x\"}") to "A request's search names its labels: \"labels\": […].",
            search("postgres", "{\"labels\": \"A\", \"properties\": [\"t\"], \"query\": \"x\"}") to "A request's search gives its labels as [\"…\", …].",
            search("postgres", "{\"labels\": [\"A\"], \"label\": \"A\", \"properties\": [\"t\"], \"query\": \"x\"}") to
                "A request's search names its labels or its label, not both.",
            search("postgres", "{\"labels\": [], \"properties\": [\"t\"], \"query\": \"x\"}") to "A full-text search names the root's labels.",
            search("postgres", "{\"labels\": [\"A\"], \"properties\": [], \"query\": \"x\"}") to "A full-text search names the properties its index covers.",
            search("postgres", "{\"labels\": [\"A\"], \"properties\": [\"t\"], \"query\": \"x\", \"index\": {\"trigram\": \"yes\"}}") to
                "A request gives trigram as true or false.",
            search("postgres", "{\"labels\": [\"A\"], \"properties\": [\"t\"], \"query\": \"x\", \"index\": []}") to
                "A request's search index is a JSON object.",
            search("oracle", "[1]") to "A request's search is a JSON object.",
            search("neo4j", "{\"labels\": [\"A\"], \"properties\": [\"t\"], \"query\": \"x\"}", graph = null) to
                "A full-text search on neo4j gives its topK.",
            search("neo4j", "{\"labels\": [\"A\"], \"properties\": [\"t\"], \"query\": \"x\", \"topK\": -1}", graph = null) to
                "A request's search gives its topK as a whole number.",
            // 2^64 + 10: past a long's range, not read as its low 64 bits, 10 (#462).
            search("neo4j", "{\"labels\": [\"A\"], \"properties\": [\"t\"], \"query\": \"x\", \"topK\": 18446744073709551626}", graph = null) to
                "A request's search gives its topK as a whole number.",
            search("neo4j", "{\"labels\": [\"A\"], \"properties\": [\"t\"], \"query\": \"x\", \"topK\": 1.5}", graph = null) to
                "A request's search gives its topK as a whole number.",
            CompileJson.compile("{\"store\": \"postgres\", \"graph\": {\"name\": \"g\"}, \"searchIndex\": {\"properties\": [\"t\"]}}") to
                "A request's searchIndex names its label.",
        )
        for ((answer, message) in cases) assertEquals(error(message), answer)
    }

    @Test
    fun aRequestAsksForOneOfCypherSearchAndSearchIndex() {
        val search = "{\"labels\": [\"A\"], \"properties\": [\"t\"], \"query\": \"x\"}"
        val both = listOf(
            "{\"store\": \"postgres\", \"graph\": {\"name\": \"g\"}, \"cypher\": \"RETURN 1\", \"search\": $search}",
            "{\"store\": \"postgres\", \"graph\": {\"name\": \"g\"}, \"search\": $search, \"searchIndex\": {\"label\": \"A\", \"properties\": [\"t\"]}}",
        )
        for (request in both) assertEquals(error("A request gives one of cypher, search, searchIndex, vector, vectorIndex, vectorRecords, settings, fragment, read, temporalKey, layout, expand, write, rewrite, repairRow, storeStatements, schemaPlan, idSql, migrate, repair and bulkStatements."), CompileJson.compile(request), request)
        // Neither is a Cypher request that lacks its statement; a Cypher request alone is compiled.
        assertEquals(error("A request gives its statement as cypher."), CompileJson.compile("{\"store\": \"postgres\", \"graph\": {\"name\": \"g\"}}"))
        assertTrue(CompileJson.compile("{\"store\": \"postgres\", \"graph\": {\"name\": \"g\"}, \"cypher\": \"RETURN 1\"}").startsWith("{\"sql\":"))
    }

    @Test
    fun oneLabelIsTheLabelsOfOne() {
        for (store in listOf("postgres", "oracle", "sqlite", "neo4j", "memgraph", "falkordb")) {
            val one = search(store, "{\"label\": \"Chunk\", \"properties\": [\"text\"], \"query\": \"graph\", \"topK\": 5}")
            assertEquals(search(store, "{\"labels\": [\"Chunk\"], \"properties\": [\"text\"], \"query\": \"graph\", \"topK\": 5}"), one, store)
            assertTrue(one.startsWith(if (store in listOf("neo4j", "memgraph", "falkordb")) "{\"cypher\":" else "{\"sql\":"), "$store: $one")
        }
    }

    @Test
    fun aGraphNameTheStoreCantTakeIsRefusedAndAGraphEngineNeedsNone() {
        val refused = CypherJson.readTree(search("postgres", "{\"labels\": [\"A\"], \"properties\": [\"t\"], \"query\": \"x\"}", "{\"name\": \"9g\"}")) as ObjectNode
        assertTrue(refused.has("refusal") && refused["refusal"]!!.textValue()!!.contains("9g"), "$refused")
        val head = CypherJson.readTree(search("falkordb", "{\"labels\": [\"A\"], \"properties\": [\"t\"], \"query\": \"x\", \"topK\": 3}", graph = null)) as ObjectNode
        assertTrue(head["cypher"]!!.textValue()!!.startsWith("CALL db.idx.fulltext.queryNodes('A', \$_cy_ft1)"), "$head")
        // FalkorDB is given the query in RediSearch's syntax (liberation-data/drivine4j#666).
        assertEquals(mapOf("_cy_ft1" to "(\"x\")", "_cy_ft2" to 3L), TypedJson.value(head["parameters"]!!))
        // A query with no word to score is the SQL stores' refusal, and FalkorDB's, which reads it as they do; Neo4j and
        // Memgraph are given it as it is.
        assertTrue(search("neo4j", "{\"labels\": [\"A\"], \"properties\": [\"t\"], \"query\": \"-only\", \"topK\": 3}", graph = null).startsWith("{\"cypher\":"))
        assertEquals(
            "A full-text query needs a word to look for: '-only' has none.",
            (CypherJson.readTree(search("falkordb", "{\"labels\": [\"A\"], \"properties\": [\"t\"], \"query\": \"-only\", \"topK\": 3}", graph = null)) as ObjectNode)["refusal"]?.textValue(),
        )
    }

    @Test
    fun aBlankIndexNameIsNoneAsDrivine4jReadsIt() {
        for (store in listOf("neo4j", "memgraph")) {
            val named = { name: String -> search(store, "{\"labels\": [\"A\"], \"properties\": [\"t\", \"u\"], \"query\": \"x\", \"topK\": 3, \"index\": {\"name\": $name}}", graph = null) }
            assertEquals(named("null"), named("\"\""), store)
            assertEquals(named("\"A_t_u_fulltext\""), named("\" \""), store)
            assertTrue(named("\"\"").contains("'A_t_u_fulltext'"), store)
        }
    }

    @Test
    fun theLookupIsNullWhereTheStoreKeepsNoRecordOfTheIndex() {
        for (store in listOf("neo4j", "memgraph", "falkordb")) {
            assertEquals(
                "{\"sql\":null,\"parameters\":{}}",
                CompileJson.compile("{\"store\": \"$store\", \"graph\": {\"name\": \"g\"}, \"searchIndex\": {\"label\": \"A\", \"properties\": [\"t\"]}}"),
                store,
            )
            assertEquals(null, FullTextSearch.lookup(SearchStore.of(store)!!, GraphOptions("g"), "A", listOf("t")))
        }
        val oracle = CypherJson.readTree(CompileJson.compile("{\"store\": \"oracle\", \"graph\": {\"name\": \"g\"}, \"searchIndex\": {\"label\": \"A\", \"properties\": [\"t\", \"u\\\"v\"]}}")) as ObjectNode
        assertEquals(mapOf("_cy_ft1" to "FULLTEXT_INDEX", "_cy_ft2" to "A", "_cy_ft3" to "[\"t\",\"u\\\"v\"]"), TypedJson.value(oracle["parameters"]!!))
    }

    @Test
    fun onSqliteTheLookupFindsTheFts5TableTheCatalogRecords() {
        // liberation-data/drivine-cypher-spec#834: the index's FTS5 table, the record's object_name, where it, its vocabulary and its queue are there.
        assertEquals(
            "{\"sql\":\"SELECT object_name FROM g_schema c WHERE kind = \$_cy_ft1 AND label = \$_cy_ft2 AND properties = \$_cy_ft3 AND object_name IS NOT NULL" +
                " AND (SELECT count(*) FROM sqlite_master WHERE name IN (c.object_name, c.object_name || '_q', c.object_name || '_v', c.object_name || '_i', c.object_name || '_d', c.object_name || '_u', 'g_ft_stats')) = 7\"," +
                "\"parameters\":{\"_cy_ft1\":\"FULLTEXT_INDEX\",\"_cy_ft2\":\"A\",\"_cy_ft3\":\"[\\\"t\\\"]\"}}",
            CompileJson.compile("{\"store\": \"sqlite\", \"graph\": {\"name\": \"g\"}, \"searchIndex\": {\"label\": \"A\", \"properties\": [\"t\"]}}"),
        )
    }

    @Test
    fun onSqliteASearchGivenItsFts5TableFindsItsNodesByItAndRefusesATableDrivineDoesntMake() {
        fun sql(index: String) = CompileJson.compile(
            "{\"store\": \"sqlite\", \"graph\": {\"name\": \"g\"}, \"search\": {\"labels\": [\"A\"], \"properties\": [\"t\"], \"query\": \"kiwi\", \"index\": $index}}",
        )
        val made = sql("{\"fts5\": \"g_ft_1\"}")
        assertTrue(made.contains("g_ft_1 MATCH") && made.contains("g_ft_1_v") && made.contains("g_ft_stats"), made)
        // What the library runs first: every node of the label queued where the table's words were read by other tables, and
        // its record given this version's (#940); the table's catch-up of the nodes its queue names; and the test of whether
        // it's behind, either way.
        val plan = CypherJson.readTree(made) as ObjectNode
        val catchUp = TypedJson.value(plan["catchUp"]!!) as List<*>
        assertTrue(catchUp[0].toString().startsWith("INSERT OR IGNORE INTO g_ft_1_q (nid) SELECT c.nid FROM g_node c"), made)
        assertTrue(catchUp[1].toString().startsWith("UPDATE g_schema SET details = json_set(details, '$.words', "), made)
        assertEquals(
            listOf("DELETE FROM g_ft_1 WHERE rowid IN (SELECT nid FROM g_ft_1_q)", "DELETE FROM g_ft_1_q"),
            listOf(catchUp[2], catchUp.last()),
        )
        assertTrue(catchUp[3].toString().contains("drivine_fts_words("), made)
        assertTrue(TypedJson.value(plan["behind"]!!).toString().startsWith("SELECT EXISTS (SELECT 1 FROM g_ft_1_q) OR EXISTS (SELECT 1 FROM g_schema WHERE "), made)
        // None made: every node of the label scored, as before, with nothing to run first.
        assertEquals(sql("{}"), sql("{\"fts5\": null}"))
        assertTrue(!sql("{}").contains("MATCH") && !sql("{}").contains("catchUp") && !sql("{}").contains("behind"))
        // A query the index doesn't count is scored without it, and needs no catch-up either.
        val twice = CompileJson.compile(
            "{\"store\": \"sqlite\", \"graph\": {\"name\": \"g\"}, \"search\": {\"labels\": [\"A\"], \"properties\": [\"t\"], \"query\": \"\\\"kiwi kiwi\\\"\", \"index\": {\"fts5\": \"g_ft_1\"}}}",
        )
        assertTrue(!twice.contains("MATCH") && !twice.contains("catchUp"), twice)
        assertTrue(sql("{\"fts5\": \"g; DROP TABLE g_node\"}").contains("refusal"))
    }

    @Test
    fun aFilteredSearchAsksItsIndexForTenTimesAsManyHitsAndNoMoreThanAnInt() {
        assertEquals(25, FullTextSearch.indexLimit(25, filtered = false))
        assertEquals(250, FullTextSearch.indexLimit(25, filtered = true))
        assertEquals(Int.MAX_VALUE, FullTextSearch.indexLimit(Int.MAX_VALUE, filtered = true))
        assertEquals(Int.MAX_VALUE, FullTextSearch.indexLimit(Int.MAX_VALUE, filtered = false))
    }

    @Test
    fun aRootLabelBeyondTheFirstAsksTheIndexForTenTimesAsManyHitsUnfiltered() {
        for (store in listOf(SearchStore.NEO4J, SearchStore.MEMGRAPH, SearchStore.FALKORDB)) {
            val plan = FullTextSearch.plan(store, GraphOptions("g"), SearchRequest(listOf("Chunk", "Doc"), listOf("text"), "x", topK = 25)) as SearchPlan
            val query = if (store == SearchStore.FALKORDB) "(\"x\")" else "x"
            assertEquals(mapOf("_cy_ft1" to query, "_cy_ft2" to 250), plan.parameters, store.id)
        }
    }
}
