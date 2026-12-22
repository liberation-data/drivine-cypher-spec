package org.drivine.cypher.search

import org.drivine.cypher.SqliteStore
import org.drivine.cypher.api.FullTextSearch
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.SearchIndex
import org.drivine.cypher.api.SearchPlan
import org.drivine.cypher.api.SearchRequest
import org.drivine.cypher.api.SearchStore
import org.drivine.cypher.store.SqliteSql
import org.drivine.cypher.store.ddl.SqlStoreDdl
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.math.pow
import kotlin.random.Random
import kotlin.test.assertEquals

/**
 * How long a SQLite search takes with an FTS5 index of its full-text index and without one, over 30,000 texts whose words
 * are drawn as natural language's are, the commonest the most often (liberation-data/drivine-cypher-spec#834). Not a check:
 * run with FTS5_TIMING=true. It checks only that both give the same scores.
 */
class Fts5TimingTest {

    @Test
    fun `a search times with the FTS5 index and without it`() {
        assumeTrue(System.getenv("FTS5_TIMING") == "true", "FTS5_TIMING=true to time")
        val docs = (System.getenv("FTS5_TIMING_DOCS") ?: "30000").toInt()
        val random = Random(834)
        val vocabulary = 5000
        // Zipf's law, exponent 1: the k-th commonest word drawn with weight 1/k.
        val weights = DoubleArray(vocabulary) { 1.0 / (it + 1).toDouble().pow(1.0) }
        val total = weights.sum()
        val cumulative = DoubleArray(vocabulary).also { c -> var s = 0.0; for (i in 0 until vocabulary) { s += weights[i] / total; c[i] = s } }
        fun word(): String {
            val found = cumulative.binarySearch(random.nextDouble())
            val i = (if (found >= 0) found else -found - 1).coerceAtMost(vocabulary - 1)
            return "w${i + 1}"
        }
        // CF's corpus of the prototype (liberation-data/drivine-cypher-spec#834): a title, and a body of 20 to 200 words.
        val rows = (1..docs).map { d -> mapOf("id" to "a$d", "title" to "t$d", "body" to (1 until random.nextInt(20, 201) + 1).joinToString(" ") { word() }) }
        SqliteStore().use { store ->
            store.registerSearchFunctions()
            rows.chunked(2000).forEach { store.rows("UNWIND \$rows AS r CREATE (:Doc {id: r.id, title: r.title, body: r.body})", mapOf("rows" to it)) }
            val properties = listOf("title", "body")
            val keys = SqlStoreDdl.storedKeys(properties)
            val joined = SqliteSql.joinedText("c", keys)
            val labelled = SqliteSql.hasLabel("c", "Doc")
            val built = System.nanoTime()
            store.execute("CREATE VIRTUAL TABLE g_ft_t USING fts5(w, tokenize = 'ascii', detail = full, content = '', contentless_delete = 1, prefix = '2 4 6')")
            store.execute("CREATE VIRTUAL TABLE g_ft_t_v USING fts5vocab(g_ft_t, 'instance')")
            store.execute("CREATE TABLE g_ft_stats (object_name TEXT PRIMARY KEY, n INTEGER NOT NULL, total_len INTEGER NOT NULL)")
            store.execute("INSERT INTO g_ft_t (rowid, w) SELECT c.nid, drivine_fts_words($joined) FROM g_node c WHERE $labelled")
            store.execute("INSERT INTO g_ft_stats SELECT 'g_ft_t', COUNT(*), COALESCE(SUM(length($joined)), 0) FROM g_node c WHERE $labelled")
            println("FTS5 timing: $docs docs; index made and filled in ${(System.nanoTime() - built) / 1_000_000} ms")
            for (query in listOf("w3000", "w1", "w1 w3000", "w40", "w1 w40", "w12*", "\"w1 w2\"", "\"w1 w1\"", "\"w40 w1 w40\"", "+w40 w1 -w3")) {
                fun timed(index: SearchIndex): Pair<Long, Map<Long, Double>> {
                    val plan = FullTextSearch.plan(SearchStore.SQLITE, GraphOptions(SqliteStore.GRAPH), SearchRequest(listOf("Doc"), properties, query, index)) as SearchPlan
                    val sql = "SELECT s.nid, s.score FROM (\n${plan.sql}\n) s ORDER BY s.score DESC, s.nid LIMIT 10"
                    if (System.getenv("FTS5_EXPLAIN") == query && index.fts5 != null) {
                        println("FTS5 plan for '$query':\n" + store.select("EXPLAIN QUERY PLAN $sql", plan.parameters).joinToString("\n") { it.joinToString(" | ") })
                        println("FTS5 sql:\n$sql")
                    }
                    store.select(sql, plan.parameters) // warm
                    val start = System.nanoTime()
                    val rows = store.select(sql, plan.parameters)
                    return (System.nanoTime() - start) / 1_000_000 to rows.associate { (it[0] as Number).toLong() to (it[1] as Number).toDouble() }
                }
                val (scan, scanned) = timed(SearchIndex())
                val (fts, indexed) = timed(SearchIndex(fts5 = "g_ft_t"))
                assertEquals(scanned, indexed, query)
                println("FTS5 timing: '$query' scan $scan ms, fts5 $fts ms, top ${scanned.size}")
            }
        }
    }
}
