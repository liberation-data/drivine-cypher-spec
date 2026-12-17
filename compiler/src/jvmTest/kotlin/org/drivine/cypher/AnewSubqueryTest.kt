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
            // A value made anew in a pattern's map, named or not, in a pattern's COUNT { … } or EXISTS { … } too (drivine-cypher-spec#807).
            "MATCH (a:A) RETURN COUNT { MATCH (x:A {k: toInteger(rand() * 31) + 1}) } AS c" to 1,
            "MATCH (a:A) RETURN COUNT { MATCH (:A {k: toInteger(rand() * 31) + 1}) } AS c" to 1,
            "MATCH (a:A) RETURN COUNT { (x:A {k: toInteger(rand() * 31) + 1}) } AS c" to 1,
            "MATCH (a:A) RETURN EXISTS { (:A {k: toInteger(rand() * 31) + 1}) } AS c" to 1,
            "MATCH (h:H) RETURN COUNT { MATCH (h)-[:R {w: rand() < 0.5}]->(x) } AS c" to 1,
            "MATCH (h:H) RETURN COUNT { MATCH (h)-[r:R {w: rand() < 0.5}]->(x) } AS c" to 1,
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
    fun `a subquery within a comprehension's body reads the item's place in the list`() {
        // Oracle keeps a scalar subquery's answer for the outer values it reads, and Postgres works one out again only for
        // new ones: the subquery reads the item's place, not the row's UUID alone, so each item of a row has its own count.
        // Not the item's value: Oracle gave items that are equal one count, `[k IN [1, 1, 1] | …]` (drivine-cypher-spec#807).
        listOf(
            "UNWIND range(1, 30) AS n RETURN [i IN range(1, 3) | COUNT { UNWIND range(1, 10) AS z WITH z WHERE rand() < 0.5 RETURN z }] AS c",
            "UNWIND range(1, 30) AS n RETURN [k IN [1, 1, 1, 1] | COUNT { UNWIND range(1, 10) AS z WITH z WHERE rand() < 0.5 RETURN z }] AS c",
        ).forEach { cypher ->
            listOf(
                OracleCypherCompiler("g") to Regex("""'\$\[\*\]' COLUMNS \(item_no FOR ORDINALITY, item JSON PATH '\$'\)\) (x\d+)"""),
                PostgresCypherCompiler("g") to Regex("""\) WITH ORDINALITY (x\d+)"""),
            ).forEach { (compiler, items) ->
                val sql = compiler.compile(cypher, emptyMap()).sql
                val item = items.find(sql)?.groupValues?.get(1) ?: error("no comprehension:\n$sql")
                val subquery = sql.substringAfter("count(*) FROM (").substringBefore("ORDER BY $item.item_no")
                assertTrue(Regex("""\b$item\.item_no\b""").containsMatchIn(subquery), sql)
            }
        }
    }

    @Test
    fun `a subquery within a comprehension's or a quantifier's body unwinds the item's place beside the row's UUID`() {
        // The row of the seed, on each store: the row's UUID, then the place of each item of a comprehension or a quantifier it is
        // within, a comprehension's items `x`, a quantifier's `q`. Equal items have equal values, which Oracle's cache of a
        // subquery's answers shared (drivine-cypher-spec#807).
        val placed = mapOf(
            "postgres" to Regex("""json_build_array\(w\d+\.c\d+, to_jsonb\([xq]\d+\.item_no\)"""),
            "oracle" to Regex("""JSON_ARRAY\(w\d+\.c\d+, JSON_SCALAR\([xq]\d+\.item_no\)"""),
            "sqlite" to Regex("""json_array\(json\(w\d+\.c\d+\), json\(NULLIF\(json_quote\(\([xq]\d+\.key \+ 1\)\)"""),
        )
        listOf(
            "UNWIND range(1, 10) AS i RETURN [k IN [1, 1, 1, 1, 1, 1, 1, 1] | COUNT { UNWIND range(1, 20) AS z WITH z WHERE rand() < 0.5 RETURN z }] AS c",
            "UNWIND range(1, 10) AS i RETURN [k IN [1, 1, 1, 1] WHERE COUNT { UNWIND range(1, 20) AS z WITH z WHERE rand() < 0.5 RETURN z } > 10] AS c",
            "UNWIND range(1, 10) AS i RETURN any(k IN [1, 1, 1, 1] WHERE COUNT { UNWIND range(1, 20) AS z WITH z WHERE rand() < 0.5 RETURN z } > 12) AS c",
            "MATCH (a:A) WITH collect(a) AS l RETURN [n IN l + l | COUNT { UNWIND range(1, 20) AS z WITH z WHERE rand() < 0.5 RETURN z }] AS c",
        ).forEach { cypher ->
            compilers().forEach { (store, compiler) ->
                val sql = compiler.compile(cypher, emptyMap()).sql
                assertTrue(placed.getValue(store).containsMatchIn(sql), "$store: $cypher\n$sql")
            }
        }
    }

    @Test
    fun `a subquery within a reduce's step within a comprehension's body reads the comprehension's item's place`() {
        // Oracle works the step out in a function given what it reads of the row: the place of the comprehension's item among it.
        val cypher = "UNWIND range(1, 3) AS n RETURN [i IN [1, 1] | reduce(s = 0, j IN [1, 1] | s + COUNT { UNWIND range(1, 10) AS z WITH z WHERE rand() < 0.5 RETURN z })] AS c"
        compilers().forEach { (store, compiler) -> compiler.compile(cypher, emptyMap()).sql.also { if (store == "oracle") assertTrue("'#place i' VALUE JSON_SCALAR(x" in it, it) } }
    }

    @Test
    fun `a value made anew in a subquery's pattern's map is met as its WHERE is`() {
        // As Neo4j works it out for each node or relationship it tests, the map's other properties kept, before any WHERE of its own.
        listOf(
            "COUNT { MATCH (x:A {k: toInteger(rand() * 31) + 1}) }" to "COUNT { MATCH (x:A) WHERE x.k = toInteger(rand() * 31) + 1 }",
            "COUNT { (x:A {k: toInteger(rand() * 31) + 1}) }" to "COUNT { MATCH (x:A) WHERE x.k = toInteger(rand() * 31) + 1 }",
            "COUNT { MATCH (x:A {j: 1, k: toInteger(rand() * 31) + 1}) WHERE x.k > 2 }" to "COUNT { MATCH (x:A {j: 1}) WHERE x.k = toInteger(rand() * 31) + 1 AND x.k > 2 }",
            "EXISTS { (x:A {k: toInteger(rand() * 31) + 1}) }" to "EXISTS { MATCH (x:A) WHERE x.k = toInteger(rand() * 31) + 1 }",
            "COUNT { MATCH (a)-[r:R {w: rand() < 0.5}]->(x) }" to "COUNT { MATCH (a)-[r:R]->(x) WHERE r.w = (rand() < 0.5) }",
        ).forEach { (mapped, condition) ->
            compilers().forEach { (store, compiler) ->
                val sql = compiler.compile("MATCH (a:A) RETURN $mapped AS c", emptyMap()).sql
                assertEquals(compiler.compile("MATCH (a:A) RETURN $condition AS c", emptyMap()).sql, sql, "$store: $mapped")
            }
        }
        // Not where the last pattern is a shortest path, whose WHERE is met for each path it tries: x's test would be too.
        compilers().forEach { (store, compiler) ->
            val mapped = compiler.compile("MATCH (x:A {k: toInteger(rand() * 3)}), p = shortestPath((a:A)-[*]-(b:B)) RETURN x, length(p)", emptyMap()).sql
            val tried = compiler.compile("MATCH (x:A), p = shortestPath((a:A)-[*]-(b:B)) WHERE x.k = toInteger(rand() * 3) RETURN x, length(p)", emptyMap()).sql
            assertTrue(mapped != tried, store)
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
            // A value made anew in a pattern's map, worked out for each node it tests: a count of 0 to 4 or so, not 1 for every row
            // (drivine-cypher-spec#807). Over 31 rows, that each has the same count is below 1e-13.
            store.rows("MATCH (:H)-[r:R]->(a) SET r.w = a.k", emptyMap())
            listOf(
                "MATCH (a:A) RETURN COUNT { MATCH (x:A {k: toInteger(rand() * 31) + 1}) } AS c",
                "MATCH (a:A) RETURN COUNT { MATCH (:A {k: toInteger(rand() * 31) + 1}) } AS c",
                "MATCH (a:A) RETURN COUNT { (x:A {k: toInteger(rand() * 31) + 1}) } AS c",
                "MATCH (a:A) RETURN EXISTS { (:A {k: toInteger(rand() * 62) + 1}) } AS c",
                "MATCH (a:A) RETURN COUNT { MATCH (:H)-[:R {w: toInteger(rand() * 31) + 1}]->(x) } AS c",
            ).forEach { cypher ->
                val rows = store.rows(cypher, emptyMap())
                assertTrue(rows.size == 31 && rows.toSet().size > 1, "$cypher: $rows")
            }
            // A node it names as no variable is, to test the map, is not among those `*` gives.
            assertEquals(
                store.rows("UNWIND range(1, 3) AS j OPTIONAL MATCH (:A {k: 0}) RETURN *", emptyMap()),
                store.rows("UNWIND range(1, 3) AS j OPTIONAL MATCH (:A {k: toInteger(rand() * 0)}) RETURN *", emptyMap()),
            )
            // Within a comprehension's body, an answer of its own for each item too.
            val lists = store.rows("MATCH (a:A) RETURN [i IN range(1, 3) | COUNT { MATCH (x:A) WHERE rand() < 0.5 }] AS c", emptyMap())
            assertTrue(lists.toSet().size > 1 && lists.any { it.trim('[', ']').split(",").toSet().size > 1 }, "$lists")
            // Each of items that are equal too, read by its place in the list (drivine-cypher-spec#807).
            val equal = store.rows("UNWIND range(1, 10) AS i RETURN [k IN [1, 1, 1, 1, 1, 1, 1, 1] | COUNT { UNWIND range(1, 20) AS z WITH z WHERE rand() < 0.5 RETURN z }] AS c", emptyMap())
            assertTrue(equal.size == 10 && equal.all { it.trim('[', ']').split(",").let { counts -> counts.size == 8 && counts.toSet().size > 1 } }, "$equal")
            val paths = store.rows("MATCH (h:H) RETURN [(h)-[:R]->(a) | COUNT { MATCH (x:A) WHERE rand() < 0.5 }] AS c", emptyMap()).single()
            assertTrue(paths.trim('[', ']').split(",").let { it.size == 31 && it.toSet().size > 1 }, paths)
            val folded = store.rows("MATCH (a:A) RETURN reduce(s = 0, i IN range(1, 3) | s + COUNT { MATCH (x:A) WHERE x.k <= 10 AND rand() < 0.5 }) AS c", emptyMap())
            assertTrue(folded.size == 31 && folded.toSet().size > 1, "$folded")
        }
    }
}
