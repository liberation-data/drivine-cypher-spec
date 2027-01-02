package org.drivine.cypher.search

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import org.drivine.cypher.SqliteStore
import org.drivine.cypher.api.FullTextSearch
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Refusal
import org.drivine.cypher.api.SearchIndex
import org.drivine.cypher.api.SearchPlan
import org.drivine.cypher.api.SearchRequest
import org.drivine.cypher.api.SearchStore
import org.drivine.cypher.store.SqliteSql
import org.drivine.cypher.store.ddl.SqlStoreDdl
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The gate before SQLite's FTS5 index of a full-text index is used (liberation-data/drivine-cypher-spec#834): a search that
 * reads each word's counts from the index gives the same nodes, with the same scores to the last bit, as one that works them
 * out from every node's text. Over every search of search.yaml's cases and the queries of its ranking corpus.
 *
 * The index is made here as the store's DDL is to make it, and filled from the nodes as `ensure` is to fill it.
 */
class Fts5ScoresGateTest {

    private val spec: JsonNode = ObjectMapper(YAMLFactory()).readTree(File("../search.yaml"))

    /** How many searches found some node, and how many nodes they found, both ways alike: so the gate compared something. */
    private var found = 0
    private var hits = 0
    private var byVocab = 0

    @Test
    fun `every search of search_yaml's cases scores alike with the FTS5 index and without it`() {
        SqliteStore().use { store ->
            store.registerSearchFunctions()
            store.rows(spec["graph"].asText())
            val sides = spec["indexes"].mapIndexed { i, index ->
                val label = index["label"].asText()
                val properties = index["properties"].map { it.asText() }
                (label to properties) to made(store, "g_ft_$i", label, properties)
            }.toMap()
            var compared = 0
            for (case in spec["cases"]) for (step in case["steps"]) {
                val search = step["search"] ?: continue
                val label = search["label"].asText()
                val properties = search["properties"].map { it.asText() }
                val side = sides[label to properties] ?: continue
                val labels = listOf(label) + search["labels"]?.map { it.asText() }.orEmpty()
                compareAlike(store, "${case["name"].asText()}: ${search["query"].asText()}", labels, properties, search["query"].asText(), side)
                compared++
            }
            assertTrue(compared > 30, "compared $compared searches")
            assertTrue(found > 25 && hits > 50 && byVocab > 20, "found $found, hits $hits, by the vocabulary $byVocab")
        }
    }

    @Test
    fun `phrases with a word twice, phrases and terms of every sign together, score alike over search_yaml's graph`() {
        SqliteStore().use { store ->
            store.registerSearchFunctions()
            store.rows(spec["graph"].asText())
            store.rows("CREATE (:Doc {id: 'twice', body: 'graph graph data graph graph graph a short a short note'})")
            val side = made(store, "g_ft_doc", "Doc", listOf("body"))
            for (query in listOf(
                "\"graph graph\"", "\"graph graph graph\"", "\"a short a\"", "\"short a short\"", "\"graph data\" graph",
                "\"a short\" walk -note", "+graph +data", "+\"graph data\" -soup", "gra* \"short note\"", "graph OR kiwi* AND bird",
                "\"of sou*\"", "short -\"short walk\"", "graph -\"graph graph\"", "+\"a short\" -\"a short a\"", "data +gra*",
            )) compareAlike(store, query, "Doc", listOf("body"), query, side)
            assertTrue(found >= 10, "found $found")
        }
    }

    @Test
    fun `words that lower to several characters, marks and symbols, a node with no text, score alike`() {
        SqliteStore().use { store ->
            store.registerSearchFunctions()
            store.rows(spec["graph"].asText())
            store.rows(
                "CREATE (:Doc {id: 'turkish', body: 'İstanbul İSTANBUL istanbul'}), (:Doc {id: 'strasse', body: 'STRASSE Straße straße'})," +
                    " (:Doc {id: 'marks', body: 'école école bⓐb x² x2 ǅemal'}), (:Doc {id: 'emoji', body: 'a😀b 😀 𝐀𝐁 kiwi'})," +
                    " (:Doc {id: 'empty'}), (:Doc {id: 'blank', body: ''})," +
                    // A final Σ, which lowers to ς at a word's end and to σ within one, and Georgian Mtavruli (#916).
                    " (:Doc {id: 'greek', body: 'ΟΔΟΣ ΣΑΣ Σ οδος ΑΣΑ'}), (:Doc {id: 'georgian', body: 'ᲐᲑᲒ აბგ'})",
            )
            val side = made(store, "g_ft_doc", "Doc", listOf("body"))
            for (query in listOf(
                "İstanbul", "istanbul", "i̇stanbul", "İst*", "straße", "STRASSE", "stra*", "école", "école", "ecole", "b",
                "bⓐb", "x", "x2", "ǅemal", "ǆemal", "a😀b", "𝐀𝐁", "\"𝐀𝐁 kiwi\"", "kiwi -😀", "+kiwi -bird", "-kiwi graph",
                "ΟΔΟΣ", "οδος", "οδοσ", "ΣΑΣ", "σ", "ασα", "ΟΔΟ*", "ᲐᲑᲒ", "აბგ",
            )) compareAlike(store, query, "Doc", listOf("body"), query, side)
            assertTrue(found >= 12, "found $found")
        }
    }

    @Test
    fun `repeated terms, prefixes of longer words, operators, fields, digits and ties score alike`() {
        SqliteStore().use { store ->
            store.registerSearchFunctions()
            store.rows(spec["graph"].asText())
            store.rows(
                "CREATE (:Doc {id: 'kf', body: 'kiwi kiwifruit kiwi kiwifruit kiwifruit'}), (:Doc {id: 'n1', body: 'order 2024 and 42 and 2024'})," +
                    " (:Doc {id: 'n2', body: 'a 2 a2 4 b 2024x'}), (:Doc {id: 'tie1', body: 'zzz'}), (:Doc {id: 'tie2', body: 'zzz'})",
            )
            val side = made(store, "g_ft_doc", "Doc", listOf("body"))
            for (query in listOf(
                "kiwi kiwi", "kiwi \"kiwi\"", "kiwi \"kiwi bird\"", "bird \"kiwi bird\" kiwi", "kiw* kiwi", "kiw*", "kiwi*", "kiwif*",
                "a*", "a", "b*", "2*", "2", "2024", "42", "\"2024 and\"", "\"kiwi kiwifruit\"", "\"kiwifruit kiwi\" kiwi",
                "kiwi OR NOT bird", "NOT kiwi OR bird", "-kiwi -bird soup", "+kiwi -kiwi", "+kiwi NOT kiwi graph", "body:kiwi", "title:kiwi bird",
                "zzz", "zzz zzz", "+zzz", "zz*", "graph AND graph", "+graph +graph data", "-graph graph data", "\"a short\" a short",
            )) compareAlike(store, query, "Doc", listOf("body"), query, side)
            assertTrue(found >= 25, "found $found")
        }
    }

    @Test
    fun `a query of very many terms scores alike, and past SQLite's 500 selects in one union without the index`() {
        SqliteStore().use { store ->
            store.registerSearchFunctions()
            store.rows(spec["graph"].asText())
            val side = made(store, "g_ft_doc", "Doc", listOf("body"))
            // 300 terms were 1.1 MB of SQL, past SQLite's 1,000,000 bytes, while each source named every term's column.
            // The query's words are n and graph's, a short's and kiw's: four more.
            for (n in listOf(1, 300, Bm25.MOST_INDEXED_WORDS - 4, Bm25.MOST_INDEXED_WORDS - 3, 700)) {
                val query = (1..n).joinToString(" ") { "w$it" } + " graph \"a short\" kiw*"
                val sql = (FullTextSearch.plan(SearchStore.SQLITE, GraphOptions(SqliteStore.GRAPH), SearchRequest(listOf("Doc"), listOf("body"), query, SearchIndex(fts5 = side))) as SearchPlan).sql!!
                assertEquals(n + 4 <= Bm25.MOST_INDEXED_WORDS, sql.contains("${side}_v"), "$n terms")
                compareAlike(store, "$n terms", "Doc", listOf("body"), query, side)
            }
            assertEquals(5, found)
        }
    }

    @Test
    fun `very many excluded terms, a phrase of very many words, and phrases of many words in all, score alike`() {
        SqliteStore().use { store ->
            store.registerSearchFunctions()
            store.rows(spec["graph"].asText())
            fun run(from: Int, to: Int) = (from..to).joinToString(" ") { "p$it" }
            store.rows("CREATE (:Doc {id: 'long', body: '${run(1, 600)} graph'}), (:Doc {id: 'x', body: 'graph x7'})")
            val side = made(store, "g_ft_doc", "Doc", listOf("body"))
            // FTS5 nested a NOT for each excluded term a level deeper, and refused the query past 256 levels; a phrase
            // counted by the index's positions is a SELECT of each word in one UNION ALL, which SQLite refused past 500.
            val excluded = (1..300).joinToString(" ") { "-x$it" }
            for ((query, byIndex) in listOf(
                "graph $excluded" to true,
                "+graph ${(1..300).joinToString(" ") { "NOT x$it" }} kiwi" to true,
                "\"${run(1, Bm25.MOST_INDEXED_WORDS)}\"" to true,
                "\"${run(1, Bm25.MOST_INDEXED_WORDS + 1)}\"" to false,
                "\"${run(1, 600)}\"" to false,
                "graph -\"${run(1, 600)}\"" to true,
                (0 until 4).joinToString(" ") { "\"${run(it * 100 + 1, it * 100 + 100)}\"" } + " graph" to true,
                (0 until 5).joinToString(" ") { "\"${run(it * 100 + 1, it * 100 + 100)}\"" } to false,
            )) {
                assertEquals(byIndex, Bm25.countsByIndex(TextQuery.parse(query)), query.take(60))
                compareAlike(store, "${query.take(40)}… of ${query.length}", "Doc", listOf("body"), query, side)
            }
            assertEquals(8, found)
        }
    }

    @Test
    fun `a node's words replaced or taken out of the index score as its text does, once the plan's catch-up has run`() {
        SqliteStore().use { store ->
            store.registerSearchFunctions()
            store.rows(spec["graph"].asText())
            val side = made(store, "g_ft_doc", "Doc", listOf("body"))
            // The node table's triggers queue each write, and the statistics follow it; the plan's catch-up writes the words.
            store.rows("MATCH (d:Doc {id: 'graphs'}) SET d.body = 'kiwi kiwi soup'")
            store.rows("MATCH (d:Doc {id: 'about'}) DETACH DELETE d")
            store.rows("CREATE (:Doc {id: 'new', body: 'graph soup'})")
            val plan = FullTextSearch.plan(SearchStore.SQLITE, GraphOptions(SqliteStore.GRAPH), SearchRequest(listOf("Doc"), listOf("body"), "kiwi", SearchIndex(fts5 = side))) as SearchPlan
            assertEquals(listOf(listOf("1")), store.sql(plan.behind!!), "the writes are queued")
            for (query in listOf("graph", "kiwi", "soup", "\"graph data\"", "data", "gra*", "kiwi -bird")) {
                compareAlike(store, query, "Doc", listOf("body"), query, side)
            }
            assertEquals(listOf(listOf("0")), store.sql(plan.behind!!), "the catch-up emptied the queue")
            assertTrue(found >= 5, "found $found")
        }
    }

    @Test
    fun `a search of more labels than the index's is answered by it and scores alike`() {
        SqliteStore().use { store ->
            store.registerSearchFunctions()
            store.rows(spec["graph"].asText())
            store.rows("CREATE (:Doc:Blog {id: 'b1', body: 'graph data graph'}), (:Doc:Blog {id: 'b2', body: 'kiwi soup'}), (:Doc:Blog {id: 'b3', body: 'a short note'})")
            val side = made(store, "g_ft_doc", "Doc", listOf("body"))
            // Written after the index was made: the search's catch-up, of the index's label, writes them first.
            store.rows("MATCH (d:Blog {id: 'b2'}) SET d.body = 'graph kiwi'")
            store.rows("CREATE (:Doc:Blog {id: 'b4', body: 'graph data soup'})")
            store.rows("MATCH (d:Doc {id: 'graphs'}) SET d:Blog")
            val first = FullTextSearch.plan(SearchStore.SQLITE, GraphOptions(SqliteStore.GRAPH), SearchRequest(listOf("Doc", "Blog"), listOf("body"), "graph", SearchIndex(fts5 = side))) as SearchPlan
            assertEquals(
                SqliteSql.fullTextRetokenized("${SqliteStore.GRAPH}_node", side, "Doc", "${SqliteStore.GRAPH}_schema") +
                    SqliteSql.fullTextCatchUp("${SqliteStore.GRAPH}_node", side, "Doc", SqlStoreDdl.storedKeys(listOf("body"))),
                first.catchUp,
            )
            assertEquals(listOf(listOf("1")), store.sql(first.behind!!), "the writes are queued")
            for (query in listOf("graph", "graph data", "+graph -kiwi", "\"short note\"", "kiw*", "soup -kiwi", "\"graph graph\"")) {
                val plan = FullTextSearch.plan(SearchStore.SQLITE, GraphOptions(SqliteStore.GRAPH), SearchRequest(listOf("Doc", "Blog"), listOf("body"), query, SearchIndex(fts5 = side)))
                val sql = (plan as SearchPlan).sql!!
                // Answered by the index as a search of its label alone is, whose nodes it scores over (#1024).
                assertEquals(Bm25.countsByIndex(TextQuery.parse(query)), sql.contains("$side MATCH"), sql)
                assertEquals(Bm25.countsByIndex(TextQuery.parse(query)), sql.contains("g_ft_stats"), sql)
                compareAlike(store, query, listOf("Doc", "Blog"), listOf("body"), query, side)
            }
            assertEquals(listOf(listOf("0")), store.sql(first.behind!!), "the catch-up emptied the queue")
            assertTrue(found >= 5, "found $found")
        }
    }

    @Test
    fun `a word past FTS5's longest token, which the index holds cut, scores alike, as the search of one is scored without the index`() {
        SqliteStore().use { store ->
            store.registerSearchFunctions()
            store.rows(spec["graph"].asText())
            // FTS5 keeps the first 32,768 bytes of a token: the hex of a word's first 16,384 bytes. So the index holds the
            // first two words cut to one token, which is the third's whole, and finds a node of either by its search.
            val cut = Fts5.LONGEST_TOKEN / 2
            val long = "a".repeat(cut + 100)
            val longer = "a".repeat(cut + 50) + "b"
            val exact = "a".repeat(cut)
            val shorter = "a".repeat(cut - 1)
            store.rows("CREATE (:Doc {id: 'l1', body: 'kiwi $long'}), (:Doc {id: 'l2', body: 'kiwi soup $longer'}), (:Doc {id: 'l3', body: 'kiwi $exact'}), (:Doc {id: 'l4', body: '$shorter bird'})")
            val side = made(store, "g_ft_doc", "Doc", listOf("body"))
            for (query in listOf(long, longer, exact, shorter, "kiwi -$long", "kiwi -$exact", "+kiwi +$exact", "$shorter*", "$exact*", "\"kiwi $long\"", "kiwi")) {
                compareAlike(store, "${query.take(20)}… of ${query.length}", "Doc", listOf("body"), query, side)
            }
            assertTrue(!Bm25.countsByIndex(TextQuery.parse(exact)) && Bm25.countsByIndex(TextQuery.parse(shorter)), "the longest word the index is asked")
            assertTrue(!Bm25.countsByIndex(TextQuery.parse("kiwi -$exact")), "an excluded word past it")
            assertTrue(found >= 8, "found $found")
        }
    }

    @Test
    fun `a query with a phrase that holds a word twice is scored without the index, which is still checked`() {
        for (query in listOf("\"graph graph\"", "kiwi \"a short a\"")) {
            val plan = FullTextSearch.plan(SearchStore.SQLITE, GraphOptions(SqliteStore.GRAPH), SearchRequest(listOf("Doc"), listOf("body"), query, SearchIndex(fts5 = "g_ft_1")))
            assertTrue(!(plan as SearchPlan).sql!!.contains("MATCH"), plan.sql)
            val refused = FullTextSearch.plan(SearchStore.SQLITE, GraphOptions(SqliteStore.GRAPH), SearchRequest(listOf("Doc"), listOf("body"), query, SearchIndex(fts5 = "g; DROP TABLE g_node")))
            assertTrue(refused is Refusal, "$refused")
        }
    }

    @Test
    fun `every query of the ranking corpus scores alike with the FTS5 index and without it`() {
        val ranking = spec["ranking"]
        val corpus = ObjectMapper().readTree(File("../" + ranking["corpus"].asText())).map { doc ->
            mapOf("id" to doc["id"].asText(), "title" to doc["title"].asText(), "body" to doc["body"].asText())
        }
        SqliteStore().use { store ->
            store.registerSearchFunctions()
            store.rows(ranking["write"].asText(), mapOf("rows" to corpus))
            val label = ranking["search"]["label"].asText()
            val properties = ranking["search"]["properties"].map { it.asText() }
            val side = made(store, "g_ft_ranking", label, properties)
            for (query in ranking["queries"]) compareAlike(store, query["query"].asText(), label, properties, query["query"].asText(), side)
            assertTrue(found >= 20 && hits > 100 && byVocab >= 20, "found $found, hits $hits, by the vocabulary $byVocab")
        }
    }

    /** Makes and fills the FTS5 index of [label]'s [properties] as [side], its vocabulary and its row of the label's figures. */
    private fun made(store: SqliteStore, @Suppress("UNUSED_PARAMETER") side: String, label: String, properties: List<String>): String {
        // As `ensure` makes it: the store's DDL makes the FTS5 side table, its vocabulary, its queue and its figures' row,
        // and fills it from the nodes there are (liberation-data/drivine-cypher-spec#834).
        store.fullTextIndex(label, *properties.toTypedArray())
        val made = store.sql(
            "SELECT object_name FROM g_schema WHERE kind = 'FULLTEXT_INDEX' AND label = '${label.replace("'", "''")}' " +
                "AND properties = '${properties.joinToString(",", "[", "]") { "\"$it\"" }}'",
        ).single().single()
        return requireNotNull(made) { "no FTS5 table made for $label $properties" }
    }

    /** The search of [query] over [label]'s [properties], without the index and with [side]: the same nodes and scores. */
    private fun compareAlike(store: SqliteStore, what: String, label: String, properties: List<String>, query: String, side: String) =
        compareAlike(store, what, listOf(label), properties, query, side)

    /** The search of [query] over the nodes of every one of [labels], without the index of the first and with it, [side]. */
    private fun compareAlike(store: SqliteStore, what: String, labels: List<String>, properties: List<String>, query: String, side: String) {
        fun scores(index: SearchIndex): Map<Long, Double>? =
            when (val result = FullTextSearch.plan(SearchStore.SQLITE, GraphOptions(SqliteStore.GRAPH), SearchRequest(labels, properties, query, index))) {
                is Refusal -> null
                is SearchPlan -> {
                    // With the index, the nodes are found by it, never every node of the label read.
                    if (index.fts5 != null && Bm25.countsByIndex(TextQuery.parse(query))) {
                        assertTrue(result.sql!!.contains("$side MATCH"), result.sql)
                        if (result.sql!!.contains("${side}_v")) byVocab++
                    }
                    // As a library runs it: the plan's catch-up first, where it reads the index, in the search's transaction.
                    assertEquals(index.fts5 != null && Bm25.countsByIndex(TextQuery.parse(query)), result.catchUp.isNotEmpty(), "the catch-up of $what")
                    result.catchUp.forEach { store.execute(it) }
                    store.select("SELECT s.nid, s.score FROM (\n${result.sql}\n) s", result.parameters).associate { (it[0] as Number).toLong() to (it[1] as Number).toDouble() }
                }
                else -> error("unexpected $result")
            }
        val scanned = scores(SearchIndex())
        val indexed = scores(SearchIndex(fts5 = side))
        assertEquals(scanned, indexed, what)
        if (!scanned.isNullOrEmpty()) { found++; hits += scanned.size }
    }
}
