package org.drivine.cypher.search

import org.drivine.cypher.SqliteStore
import org.drivine.cypher.api.FullTextSearch
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Refusal
import org.drivine.cypher.api.SearchIndex
import org.drivine.cypher.api.SearchPlan
import org.drivine.cypher.api.SearchRequest
import org.drivine.cypher.api.SearchStore
import org.junit.jupiter.api.Test
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Queries drawn at random from a grammar of words, prefixes, phrases, signs, operators, fields and FTS5's own syntax
 * written as a user's text, from one term to 600:
 * each gives the same nodes and scores, to the last bit, with the FTS5 index and without it, or is refused alike
 * (liberation-data/drivine-cypher-spec#834). So a limit of the index's that a search without it doesn't meet is found
 * by any query that meets it, not by one written for it: Bm25.countsByIndex is to keep every such query from the index.
 *
 * A fixed set of seeds runs in CI; FTS5_FUZZ_SEED and FTS5_FUZZ_QUERIES widen it.
 */
class Fts5FuzzTest {

    private val texts = listOf(
        "graph databases store graph data", "recipes for soup and bread", "a short note about a graph", "data about a graph",
        "a short walk", "kiwi bird", "kiwifruit and kiwis", "Zebra Crossing", "एक किताब", "page ٣٤", "École normale",
        "snake_case names", "part PN-4471-B in stock", "kiwi kiwi kiwi pie", "graph graph data graph graph", "a short a short note",
        "İstanbul STRASSE straße ΟΔΟΣ", "x² ǅ bⓐb 😀 kiwi", "2024 and 42 and 2", "", "data data kiwi graph short",
        "the " + "w".repeat(17000) + " end", "w".repeat(16383) + " graph", (1..600).joinToString(" ") { "p$it" } + " kiwi",
    )

    private val words = listOf(
        "graph", "databases", "store", "data", "recipes", "soup", "bread", "a", "short", "note", "about", "walk", "kiwi",
        "bird", "kiwifruit", "kiwis", "zebra", "crossing", "एक", "किताब", "page", "٣٤", "école", "normale", "snake_case",
        "names", "part", "pn", "4471", "b", "in", "stock", "pie", "istanbul", "strasse", "straße", "οδος", "x", "2024", "and",
        "42", "2", "the", "end", "zzq", "w".repeat(17000), "w".repeat(16383),
    )

    @Test
    fun `random queries score alike with the FTS5 index and without it`() {
        val seeds = System.getenv("FTS5_FUZZ_SEED")?.let { listOf(it.toLong()) } ?: listOf(834L, 835L, 836L)
        val queries = (System.getenv("FTS5_FUZZ_QUERIES") ?: "150").toInt()
        SqliteStore().use { store ->
            store.registerSearchFunctions()
            store.fullTextIndex("Doc", "body")
            store.rows("UNWIND \$rows AS r CREATE (:Doc {id: r.id, body: r.body})", mapOf("rows" to texts.mapIndexed { i, t -> mapOf("id" to "d$i", "body" to t) }))
            val side = requireNotNull(store.sql("SELECT object_name FROM g_schema WHERE kind = 'FULLTEXT_INDEX' AND label = 'Doc'").single().single())
            var indexed = 0
            var found = 0
            for (seed in seeds) {
                val random = Random(seed)
                repeat(queries) {
                    val query = query(random)
                    val scanned = scores(store, query, SearchIndex())
                    val byIndex = scores(store, query, SearchIndex(fts5 = side))
                    assertEquals(scanned, byIndex, "seed $seed: ${query.take(300)}")
                    if (byIndex is Map<*, *> && byIndex.isNotEmpty()) found++
                    if (byIndex !is String && Bm25.countsByIndex(TextQuery.parse(query))) indexed++
                }
            }
            assertTrue(found > queries / 3 && indexed > queries / 2, "found $found, by the index $indexed")
        }
    }

    /**
     * A query of one to eight terms, now and then 400 to 600, or a scoring term and 257 to 400 more nearly all excluded,
     * past the 256 levels FTS5 nested a `NOT` of each in: each a word, a prefix, a phrase or a field's word, signed or not.
     */
    private fun query(random: Random): String {
        val shape = random.nextInt(50)
        val count = when (shape) {
            0 -> random.nextInt(400, 601)
            1 -> random.nextInt(258, 401)
            else -> random.nextInt(1, 9)
        }
        return (1..count).joinToString("") { i ->
            val joiner = if (i == 1) "" else listOf(" ", " ", " ", " AND ", " OR ", " && ", " || ").random(random)
            val sign = when {
                shape == 1 && i == 1 -> ""
                shape == 1 && random.nextInt(10) > 0 -> listOf("-", "NOT ").random(random)
                else -> listOf("", "", "", "+", "-", "NOT ").random(random)
            }
            joiner + sign + term(random)
        }
    }

    private fun word(random: Random): String = if (random.nextInt(40) == 0) words.takeLast(2).random(random) else words.dropLast(2).random(random)

    private fun term(random: Random): String = when (random.nextInt(11)) {
        0, 1 -> word(random).let { w -> w.take(random.nextInt(1, w.length + 1)) + "*" }
        2, 3 -> (1..random.nextInt(2, 4)).joinToString(" ", "\"", "\"") { if (random.nextInt(4) == 0) "graph" else word(random) }
        4 -> "body:" + word(random)
        5 -> listOf("KIWI", "Graph", "ÉCOLE", "İSTANBUL", "STRASSE", "PN-4471-B", "snake-case", "a.short").random(random)
        // FTS5's own syntax as a user writes it: its operators as words, and its special characters, none of which is
        // FTS5's to read, as a term goes to the index as its words' tokens, quoted.
        6 -> listOf(
            "NEAR", "near", "\"and or\"", "NEAR(kiwi bird)", "kiwi:bird", "(kiwi)", "kiwi^2", "\"kiwi\"*", "{kiwi}", "kiwi)", "(graph data",
            "\\\"kiwi\\\"", "*", "kiwi**", "graph AND NOT data", "- kiwi", "\"NEAR AND OR\"", "col:kiwi", "kiwi~", "kiwi~2",
            "^kiwi", "NEAR/2", "\"kiwi\" + \"bird\"", "*kiwi", "{body}: kiwi", "- {w} : kiwi", "AND", "OR", "NOT", "w : kiwi*",
        ).random(random)
        // A phrase of different words, a few or up to 600 of one text's, so past the 500 SELECTs of one UNION ALL that
        // counting it by the index's positions takes; now and then, written with hyphens, ending in the start of a word.
        7 -> if (random.nextInt(8) > 0) word(random) else {
            val from = random.nextInt(1, 600)
            val to = random.nextInt(from + 1, minOf(600, from + if (random.nextBoolean()) 12 else 600) + 1)
            val run = (from..to).map { "p$it" }
            if (random.nextInt(4) == 0) run.joinToString("-").dropLast(1) + "*" else run.joinToString(" ", "\"", "\"")
        }
        else -> word(random)
    }

    /** The search's nodes and scores, or its refusal's message: with the index, caught up first where it is behind. */
    private fun scores(store: SqliteStore, query: String, index: SearchIndex): Any =
        when (val plan = FullTextSearch.plan(SearchStore.SQLITE, GraphOptions(SqliteStore.GRAPH), SearchRequest(listOf("Doc"), listOf("body"), query, index))) {
            is Refusal -> plan.message
            is SearchPlan -> {
                if (plan.behind != null && store.sql(plan.behind!!) == listOf(listOf("1"))) plan.catchUp.forEach { store.execute(it) }
                store.select("SELECT s.nid, s.score FROM (\n${plan.sql}\n) s", plan.parameters).associate { (it[0] as Number).toLong() to (it[1] as Number).toDouble() }
            }
            else -> error("unexpected $plan")
        }
}
