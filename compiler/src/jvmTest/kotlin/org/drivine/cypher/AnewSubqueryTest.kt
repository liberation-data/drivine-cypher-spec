package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A subquery, `COUNT { … }` or `EXISTS { … }`, whose query makes a value anew (`rand()`, `randomUUID()`) is worked out again
 * for each row, as Neo4j works it out: it reads a UUID made first for the row, as a `CALL { … }`'s query does (#412). One that
 * read nothing of the row was worked out once by each store, and gave every row the same answer; one that read the row
 * still made its values once, on SQLite, in a query of its own kept apart (drivine-cypher-spec#797).
 */
class AnewSubqueryTest {

    private val uuid = mapOf("postgres" to Regex("""gen_random_uuid\("""), "oracle" to Regex("""\bUUID\(\)"""), "sqlite" to Regex("""drivine_uuid\("""))

    private fun compilers() = listOf("postgres" to PostgresCypherCompiler("g"), "oracle" to OracleCypherCompiler("g"), "sqlite" to SqliteCypherCompiler("g"))

    @Test
    fun `a subquery that makes a value anew reads a UUID made first for the row`() {
        // Each statement, and the UUIDs it makes: one for each row's seed, beside each randomUUID() it calls itself.
        listOf(
            "UNWIND range(1, 30) AS i RETURN COUNT { UNWIND range(1, 10) AS z WITH z WHERE rand() < 0.5 RETURN z } AS c" to 1,
            "MATCH (a:A) RETURN COUNT { MATCH (x:A) WHERE rand() < 0.5 } AS c" to 1,
            "MATCH (a:A) RETURN COUNT { (x:A) WHERE rand() < 0.5 } AS c" to 1,
            "MATCH (a:A) RETURN COUNT { MATCH (x:A) WHERE left(randomUUID(), 1) < '8' } AS c" to 2,
            "MATCH (a:A) RETURN EXISTS { MATCH (x:A) WHERE rand() < 0.5 } AS c" to 1,
            "MATCH (a:A) RETURN EXISTS { (x:A) WHERE rand() < 0.5 } AS c" to 1,
            "MATCH (a:A) WHERE COUNT { MATCH (x:A) WHERE rand() < 0.5 } > 15 RETURN a" to 1,
            "MATCH (a:A) WITH a, COUNT { MATCH (x:A) WHERE rand() < 0.5 } AS c RETURN c" to 1,
            "MATCH (a:A) RETURN a.k AS k ORDER BY COUNT { MATCH (x:A) WHERE rand() < 0.5 }" to 1,
            "MATCH (a:A) RETURN COUNT { MATCH (x:A) WHERE rand() < 0.5 RETURN x UNION MATCH (x:A) WHERE rand() < 0.5 RETURN x } AS c" to 1,
            "MATCH (a:A) CALL { RETURN COUNT { MATCH (x:A) WHERE rand() < 0.5 } AS c } RETURN c" to 2,
            // One that reads the row is seeded too: SQLite made its values once, kept apart, for every row.
            "MATCH (a:A) RETURN COUNT { MATCH (x:A) WHERE x.k <> a.k AND rand() < 0.5 } AS c" to 1,
            // A subquery within one: the outer one reads the row's UUID, and the inner one the UUID of each row of the outer one's.
            "MATCH (a:A) RETURN COUNT { MATCH (x:A) WHERE EXISTS { MATCH (y:A) WHERE rand() < 0.5 } } AS c" to 2,
            // Within a comprehension's body: beside the row's UUID and the item.
            "MATCH (a:A) RETURN [i IN range(1, 3) | COUNT { MATCH (x:A) WHERE rand() < 0.5 }] AS c" to 1,
            // Within a pattern comprehension's, beside its path, which is no value a list may hold.
            "MATCH (h:H) RETURN [(h)-[:R]->(a) | COUNT { MATCH (x:A) WHERE rand() < 0.5 }] AS c" to 1,
            "MATCH (h:H) RETURN [(h)-[:R]->(a) WHERE EXISTS { MATCH (x:A) WHERE rand() < 0.5 } | a.k] AS c" to 1,
            // Within a reduce's step, which Oracle works out in a function given the row's values it reads, the UUID among them.
            "MATCH (a:A) RETURN reduce(s = 0, i IN range(1, 3) | s + COUNT { MATCH (x:A) WHERE x.k = i AND rand() < 0.5 }) AS c" to 1,
            // One within a comprehension within the step, and one within a subquery there, which reads the outer one's UUID.
            "MATCH (a:A) RETURN reduce(s = 0, i IN range(1, 3) | s + size([j IN range(1, 2) | COUNT { MATCH (x:A) WHERE rand() < 0.5 }])) AS c" to 1,
            "MATCH (a:A) RETURN reduce(s = 0, i IN range(1, 3) | s + COUNT { MATCH (x:A) WHERE EXISTS { MATCH (y:A) WHERE rand() < 0.5 } }) AS c" to 2,
        ).forEach { (cypher, calls) ->
            compilers().forEach { (store, compiler) ->
                val sql = compiler.compile(cypher, emptyMap()).sql
                assertEquals(calls, uuid.getValue(store).findAll(sql).count(), "$store: $cypher\n$sql")
            }
        }
    }

    @Test
    fun `a pattern's EXISTS that makes a value anew is compiled as EXISTS { MATCH … }, its query unwinding the row's UUID`() {
        // With its condition alone reading the row's UUID, in a CASE, Oracle at times worked `EXISTS { (x:A) WHERE rand() < 0.03 }`
        // out once and gave all 31 rows one truth. The query form, which unwinds the UUID to a row of its own first, held.
        val seedRow = mapOf(
            "postgres" to Regex("""json_build_array\(w\d+\.c\d+\)"""),
            "oracle" to Regex("""JSON_ARRAY\(w\d+\.c\d+ NULL ON NULL"""),
            "sqlite" to Regex("""json_array\(json\(w\d+\.c\d+\)\)"""),
        )
        listOf(
            "EXISTS { (x:A) WHERE rand() < 0.5 }" to "EXISTS { MATCH (x:A) WHERE rand() < 0.5 }",
            // A variable of the row's, bound in the pattern, still reads the row.
            "EXISTS { (a)-[:R]->(x) WHERE rand() < 0.5 }" to "EXISTS { MATCH (a)-[:R]->(x) WHERE rand() < 0.5 }",
            "EXISTS { (x:A) WHERE x.k = a.k AND left(randomUUID(), 1) < '8' }" to "EXISTS { MATCH (x:A) WHERE x.k = a.k AND left(randomUUID(), 1) < '8' }",
        ).forEach { (pattern, query) ->
            compilers().forEach { (store, compiler) ->
                val sql = compiler.compile("MATCH (a:A) RETURN $pattern AS c", emptyMap()).sql
                assertTrue(seedRow.getValue(store).containsMatchIn(sql), "$store: $pattern\n$sql")
                assertEquals(compiler.compile("MATCH (a:A) RETURN $query AS c", emptyMap()).sql, sql, "$store: $pattern")
            }
        }
    }

    @Test
    fun `a pattern's EXISTS that makes a value anew keeps its truth, its variables bound outside read from the row`() {
        // A condition made anew that always holds, or never, gives what `true` or `false` gives: the pattern's nodes and
        // relationship bound outside are the row's, not matched anew, wherever the EXISTS stands.
        SqliteStore().use { store ->
            store.rows("UNWIND range(1, 31) AS i CREATE (:A {k: i})", emptyMap())
            store.rows("CREATE (h:H) WITH h MATCH (a:A) WHERE a.k <= 15 CREATE (h)-[:R]->(a)", emptyMap())
            store.rows("MATCH (a:A) WHERE a.k <= 8 CREATE (a)-[:S]->(:B {k: a.k})", emptyMap())
            listOf(
                "MATCH (h:H), (a:A) RETURN a.k AS k, EXISTS { (h)-[:R]->(a) WHERE COND } AS e ORDER BY k",
                "MATCH (h:H), (a:A) WHERE NOT EXISTS { (h)-[:R]->(a) WHERE COND } RETURN a.k AS k ORDER BY k",
                "MATCH (h:H), (a:A) RETURN a.k AS k, CASE WHEN EXISTS { (h)-[:R]->(a) WHERE COND } THEN 'y' ELSE 'n' END AS e ORDER BY k",
                "MATCH (h:H), (a:A) RETURN a.k AS k, [i IN range(1, 2) | EXISTS { (h)-[:R]->(a) WHERE i = 1 AND COND }] AS e ORDER BY k",
                "MATCH (h:H)-[r:R]->(a:A) MATCH (b:A) RETURN a.k AS k, b.k AS bk, EXISTS { (h)-[r]->(b) WHERE COND } AS e ORDER BY k, bk",
                "MATCH (h:H), (a:A) RETURN a.k AS k, EXISTS { (h)-[:R]->(x), (x)-[:S]->(y) WHERE x = a AND COND } AS e ORDER BY k",
            ).forEach { form ->
                listOf("true" to "rand() < 2", "false" to "rand() < -1").forEach { (plain, anew) ->
                    assertEquals(store.rows(form.replace("COND", plain), emptyMap()), store.rows(form.replace("COND", anew), emptyMap()), "$form: $anew")
                }
            }
        }
    }

    @Test
    fun `a subquery within a comprehension's body reads the item itself`() {
        // Oracle keeps a scalar subquery's answer for the outer values it reads, and Postgres works one out again only for
        // new ones: the subquery reads the item's column, not the row's UUID alone, so each item of a row has its own count.
        val cypher = "UNWIND range(1, 30) AS n RETURN [i IN range(1, 3) | COUNT { UNWIND range(1, 10) AS z WITH z WHERE rand() < 0.5 RETURN z }] AS c"
        listOf(
            OracleCypherCompiler("g") to Regex("""JSON_TABLE\(sh\d+\.v1, '\$\[\*\]' COLUMNS \(item_no FOR ORDINALITY, item JSON PATH '\$'\)\) (x\d+)"""),
            PostgresCypherCompiler("g") to Regex("""jsonb_array_elements\(sh\d+\.v1\) WITH ORDINALITY (x\d+)"""),
        ).forEach { (compiler, items) ->
            val sql = compiler.compile(cypher, emptyMap()).sql
            val item = items.find(sql)?.groupValues?.get(1) ?: error("no comprehension:\n$sql")
            val subquery = sql.substringAfter("count(*) FROM (").substringBefore("ORDER BY $item.item_no")
            assertTrue(Regex("""\b$item\.item\b""").containsMatchIn(subquery), sql)
        }
    }

    @Test
    fun `a reduce step's subquery that makes a value anew compiles on each store, on Oracle through the step's function`() {
        val cypher = "UNWIND range(1, 30) AS n WITH reduce(s = 0, i IN range(1, 3) | s + COUNT { UNWIND range(1, 20) AS z WITH z WHERE rand() < 0.5 RETURN z }) AS t RETURN count(DISTINCT t) > 1"
        compilers().forEach { (name, compiler) ->
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue(uuid.getValue(name).containsMatchIn(sql), "$name:\n$sql")
            if (name == "oracle") assertTrue(Regex("""(?i)\bFUNCTION\b""").containsMatchIn(sql), sql)
        }
    }

    @Test
    fun `a subquery that makes no value anew is compiled with no UUID`() {
        listOf(
            "MATCH (a:A) RETURN COUNT { MATCH (x:A) WHERE x.k > 3 } AS c",
            "MATCH (a:A) RETURN EXISTS { (x:A) WHERE x.k = a.k } AS c",
            "MATCH (a:A) WHERE COUNT { UNWIND range(1, 10) AS z WITH z WHERE z < 5 RETURN z } > 2 RETURN a",
        ).forEach { cypher ->
            compilers().forEach { (store, compiler) ->
                val sql = compiler.compile(cypher, emptyMap()).sql
                assertEquals(0, uuid.getValue(store).findAll(sql).count(), "$store: $cypher\n$sql")
            }
        }
    }

    @Test
    fun `a subquery that makes a value anew gives each row an answer of its own`() {
        SqliteStore().use { store ->
            store.rows("UNWIND range(1, 31) AS i CREATE (:A {k: i})", emptyMap())
            store.rows("CREATE (h:H) WITH h MATCH (a:A) CREATE (h)-[:R]->(a)", emptyMap())
            // Over 30 or 31 rows, each a count of 10 or more values kept with chance one half, or a truth with chance one half:
            // that every row has the same is below 1e-8.
            listOf(
                "UNWIND range(1, 30) AS i RETURN COUNT { UNWIND range(1, 10) AS z WITH z WHERE rand() < 0.5 RETURN z } AS c",
                "MATCH (a:A) RETURN COUNT { MATCH (x:A) WHERE rand() < 0.5 } AS c",
                "MATCH (a:A) RETURN COUNT { (x:A) WHERE rand() < 0.5 } AS c",
                "MATCH (a:A) RETURN COUNT { MATCH (x:A) WHERE left(randomUUID(), 1) < '8' } AS c",
                "MATCH (a:A) RETURN EXISTS { MATCH (x:A) WHERE x.k = 1 AND rand() < 0.5 } AS c",
                "MATCH (a:A) RETURN EXISTS { (x:A) WHERE x.k = 1 AND rand() < 0.5 } AS c",
                "MATCH (a:A) RETURN EXISTS { (:H)-[:R]->(a) WHERE rand() < 0.5 } AS c",
                "MATCH (a:A) WITH a, COUNT { MATCH (x:A) WHERE rand() < 0.5 } AS c RETURN c",
                "MATCH (a:A) RETURN COUNT { MATCH (x:A) WHERE rand() < 0.5 RETURN x UNION MATCH (x:A) WHERE rand() < 0.5 RETURN x } AS c",
                "MATCH (a:A) RETURN COUNT { MATCH (x:A) WITH x, rand() AS r WHERE r < 0.5 RETURN x } AS c",
                "MATCH (a:A) CALL { RETURN COUNT { MATCH (x:A) WHERE rand() < 0.5 } AS c } RETURN c",
                "MATCH (a:A) RETURN COUNT { MATCH (x:A) WHERE EXISTS { MATCH (y:A) WHERE y.k = 1 AND rand() < 0.5 } } AS c",
                "MATCH (a:A) RETURN size([(:H)-[:R]->(x:A) WHERE rand() < 0.5 | x.k]) AS c",
            ).forEach { cypher ->
                val rows = store.rows(cypher, emptyMap())
                assertTrue(rows.size >= 30 && rows.toSet().size > 1, "$cypher: $rows")
            }
            // One that reads the row: not two counts alone, one for the rows the others' values keep and one for those they don't.
            val read = store.rows("MATCH (a:A) RETURN COUNT { MATCH (x:A) WHERE x.k <> a.k AND rand() < 0.5 } AS c", emptyMap())
            assertTrue(read.toSet().size > 2, "$read")
            // In a WHERE, kept for some rows and not others.
            val kept = store.rows("MATCH (a:A) WHERE COUNT { MATCH (x:A) WHERE x.k = 1 AND rand() < 0.5 } > 0 RETURN count(*)", emptyMap()).single().toInt()
            assertTrue(kept in 1..30, "$kept")
            // Gathered by an aggregate, each row's own.
            val gathered = store.rows("UNWIND range(1, 30) AS i RETURN collect(COUNT { MATCH (x:A) WHERE rand() < 0.5 }) AS cs", emptyMap()).single()
            assertTrue(gathered.trim('[', ']').split(",").let { it.size == 30 && it.toSet().size > 1 }, gathered)
            // Sorted by, the rows come in the order of the counts they are given, not of counts made again.
            listOf(
                "MATCH (a:A) RETURN COUNT { MATCH (x:A) WHERE rand() < 0.5 } AS c ORDER BY c",
                "MATCH (a:A) RETURN COUNT { MATCH (x:A) WHERE rand() < 0.5 } AS c ORDER BY c + size(toString(a.k)) * 0",
                "MATCH (a:A) WITH COUNT { MATCH (x:A) WHERE rand() < 0.5 } AS c ORDER BY c RETURN c",
            ).forEach { cypher ->
                val counts = store.rows(cypher, emptyMap()).map(String::toInt)
                assertTrue(counts.size == 31 && counts.toSet().size > 1 && counts == counts.sorted(), "$cypher: $counts")
            }
            // queries.yaml's steps, "Functions of numbers".
            assertEquals(listOf("true"), store.rows("UNWIND range(1, 30) AS i WITH COUNT { UNWIND range(1, 20) AS z WITH z WHERE rand() < 0.5 RETURN z } AS c RETURN count(DISTINCT c) > 1", emptyMap()))
            assertEquals(listOf("2"), store.rows("UNWIND range(1, 60) AS i WITH EXISTS { UNWIND [1] AS z WITH z WHERE rand() < 0.5 RETURN z } AS b RETURN count(DISTINCT b)", emptyMap()))
            assertEquals(listOf("true"), store.rows("UNWIND range(1, 30) AS n WITH reduce(s = 0, i IN range(1, 3) | s + COUNT { UNWIND range(1, 20) AS z WITH z WHERE rand() < 0.5 RETURN z }) AS t RETURN count(DISTINCT t) > 1", emptyMap()))
            // Within a comprehension's body, an answer of its own for each item too.
            val lists = store.rows("MATCH (a:A) RETURN [i IN range(1, 3) | COUNT { MATCH (x:A) WHERE rand() < 0.5 }] AS c", emptyMap())
            assertTrue(lists.toSet().size > 1 && lists.any { it.trim('[', ']').split(",").toSet().size > 1 }, "$lists")
            val paths = store.rows("MATCH (h:H) RETURN [(h)-[:R]->(a) | COUNT { MATCH (x:A) WHERE rand() < 0.5 }] AS c", emptyMap()).single()
            assertTrue(paths.trim('[', ']').split(",").let { it.size == 31 && it.toSet().size > 1 }, paths)
            val folded = store.rows("MATCH (a:A) RETURN reduce(s = 0, i IN range(1, 3) | s + COUNT { MATCH (x:A) WHERE x.k <= 10 AND rand() < 0.5 }) AS c", emptyMap())
            assertTrue(folded.size == 31 && folded.toSet().size > 1, "$folded")
        }
    }
}
