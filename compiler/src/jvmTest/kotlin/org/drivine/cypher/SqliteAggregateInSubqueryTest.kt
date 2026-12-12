package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * drivine-cypher-spec#686: a term that reads an aggregate in a subquery its SQL holds, an `IN`'s search of its list or
 * `keys()`'s read of a map's keys, failed on SQLite as a misuse of the aggregate, and on Postgres where the aggregate was
 * `count(*)`, which a subquery takes as its own. The aggregates are worked out first, in a query of their own, and the term
 * reads their columns, as it did where a long aggregate was bound. This runs each shape on SQLite in memory, with what Neo4j
 * gives, and checks that Postgres and Oracle read no aggregate in such a subquery.
 */
class SqliteAggregateInSubqueryTest {

    private fun store() = SqliteStore().also {
        it.rows("CREATE (:T {vs: 'a', vn: 3})")
        it.rows("CREATE (:G {k: 1}), (:G {k: 1}), (:G {k: 2})")
    }

    @Test
    fun `an IN whose left side reads an aggregate gives Cypher's three-valued answer`() = store().use { store ->
        assertEquals("[false]", store.run("MATCH (n:T) RETURN collect(n.vs)[0] IN [1]"))
        assertEquals("[false]", store.run("MATCH (n:T) RETURN collect(n.vs)[0] IN [1, 2]"))
        assertEquals("[false]", store.run("MATCH (n:T) RETURN collect(n.vs)[0] IN \$l", mapOf("l" to listOf(1))))
        assertEquals("[true]", store.run("MATCH (n:T) RETURN collect(n.vs)[0] IN \$l", mapOf("l" to listOf("a"))))
        assertEquals("[true]", store.run("MATCH (n:T) RETURN collect(n.vs)[0] IN ['a', 1]"))
        assertEquals("[null]", store.run("MATCH (n:T) RETURN collect(n.vs)[0] IN [1, null]"))
        assertEquals("[true]", store.run("MATCH (n:T) RETURN count(*) IN [1]"))
        assertEquals("[null]", store.run("MATCH (n:T) RETURN count(*) IN [2, null]"))
        assertEquals("[true]", store.run("MATCH (n:T) RETURN collect(n.vn)[0] IN [3]"))
        // Over no rows: collect() is [], its first item null, and null IN a list that isn't empty is null; count(*) is 0.
        assertEquals("[null]", store.run("MATCH (n:U) RETURN collect(n.vs)[0] IN [1]"))
        assertEquals("[true]", store.run("MATCH (n:U) RETURN count(*) IN [0]"))
    }

    @Test
    fun `keys() and labels() of a value worked out of an aggregate read it`() = store().use { store ->
        assertEquals("[[\"a\"]]", store.run("MATCH (n:T) RETURN keys(collect({a: n.vn})[0])"))
        assertEquals("[[\"a\"]]", store.run("MATCH (n:T) RETURN keys({a: count(*)})"))
        assertEquals("[[\"vn\",\"vs\"]]", store.run("MATCH (n:T) RETURN keys(collect(n)[0])"))
        assertEquals("[[\"T\"]]", store.run("MATCH (n:T) RETURN labels(collect(n)[0])"))
        // keys() of a number fails, as in Neo4j, not as a misuse of the aggregate.
        assertTrue(store.run("MATCH (n:T) RETURN keys(collect(n.vn)[0])").contains("keys() takes a map, a node or a relationship, as in Neo4j, not a number"))
    }

    @Test
    fun `such a term in a CASE, a WITH, beside a key and in an ORDER BY reads the aggregate of its group`() = store().use { store ->
        assertEquals("[\"y\"]", store.run("MATCH (n:T) RETURN CASE WHEN count(*) IN [1] THEN 'y' ELSE 'n' END"))
        assertEquals("[false]", store.run("MATCH (n:T) WITH collect(n.vs)[0] IN [1] AS b RETURN b"))
        assertEquals("[[\"a\",true]]", store.run("MATCH (n:T) RETURN n.vs, collect(n.vn)[0] IN [3]"))
        assertEquals("[[1,true], [2,false]]", store.run("MATCH (n:G) RETURN n.k AS k, count(*) IN [2] AS b ORDER BY k"))
        assertEquals("[[1,[\"k\"]], [2,[\"k\"]]]", store.run("MATCH (n:G) RETURN n.k AS k, keys(collect(n {.k})[0]) AS b ORDER BY k"))
        assertEquals("[[2,1], [1,2]]", store.run("MATCH (n:G) RETURN n.k AS k, count(*) AS c ORDER BY count(*) IN [2], k"))
    }

    @Test
    fun `a term that reads its aggregate outside any subquery runs as it did`() = store().use { store ->
        assertEquals("[[\"a\"]]", store.run("MATCH (n:T) RETURN collect(n.vs)[0..1]"))
        assertEquals("[true]", store.run("MATCH (n:T) RETURN 3 IN collect(n.vn)"))
        assertEquals("[\"y\"]", store.run("MATCH (n:T) RETURN CASE count(*) WHEN 1 THEN 'y' ELSE 'n' END"))
        assertEquals("[\"ab\"]", store.run("MATCH (n:T) RETURN collect(n.vs)[0] + 'b'"))
        assertEquals("[1]", store.run("MATCH (n:T) RETURN size(collect(n.vs))"))
        // Its SQL is as it was: no query of its own works the aggregate out first.
        val sql = SqliteCypherCompiler("g").compile("MATCH (n:T) RETURN size(collect(n.vs))").sql
        assertEquals(1, Regex("""\bFROM \(""").findAll(sql).count(), sql)
    }

    @Test
    fun `DISTINCT, several aggregates, a WITH's WHERE, a LIMIT and an order term that names a key read the aggregates of each group`() = store().use { store ->
        assertEquals("[true]", store.run("MATCH (n:G) RETURN DISTINCT count(*) IN [3]"))
        assertEquals("[true]", store.run("MATCH (n:G) RETURN count(DISTINCT n.k) IN [2]"))
        assertEquals("[true]", store.run("MATCH (n:G) RETURN collect(DISTINCT n.k)[0] IN [1]"))
        assertEquals("[true]", store.run("MATCH (n:G) RETURN count(*) + sum(n.k) IN [7]"))
        assertEquals("[[\"a\",\"b\"]]", store.run("MATCH (n:G) RETURN keys({a: count(*), b: sum(n.k)})"))
        assertEquals("[[1,true], [2,false]]", store.run("MATCH (n:G) RETURN DISTINCT n.k AS k, count(*) IN [2] AS b ORDER BY k"))
        assertEquals("[1]", store.run("MATCH (n:G) WITH n.k AS k, count(*) IN [2] AS b WHERE b RETURN k"))
        assertEquals("[1]", store.run("MATCH (n:G) WITH n.k AS k, count(*) AS c WHERE count(*) IN [2] RETURN k"))
        assertEquals("[[false,2]]", store.run("MATCH (n:G) RETURN count(*) IN [2] AS b, n.k AS k ORDER BY k SKIP 1 LIMIT 1"))
        // The order term reads the key k by its item's name beside the aggregate: k 1 has 2 rows, in [2]; k 2 has 1, not in [3].
        assertEquals("[[2,1], [1,2]]", store.run("MATCH (n:G) RETURN n.k AS k, count(*) AS c ORDER BY count(*) IN [k + 1], k"))
    }

    @Test
    fun `a quoted text that holds a subquery's opening is no subquery, so an aggregate beside it is read in place`() {
        // Each text opens a subquery and leaves two parentheses open, were it read as SQL; and quotes a quote.
        listOf(
            "MATCH (n:T) RETURN ['(SELECT ((it\\'s', count(*)]",
            "MATCH (n:T) RETURN {`(WITH ((`: count(*), b: '(SELECT (('}",
        ).forEach { cypher ->
            listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
                val sql = compiler.compile(cypher).sql
                assertEquals(1, Regex("""\bFROM \(""").findAll(sql).count(), "${compiler::class.simpleName}: $cypher\n$sql")
            }
        }
        store().use { store -> assertEquals("[[\"(SELECT ((it's\",1]]", store.run("MATCH (n:T) RETURN ['(SELECT ((it\\'s', count(*)]")) }
    }

    @Test
    fun `Postgres and Oracle read no aggregate in the subquery of an IN or of keys()`() {
        val inSubquery = Regex("""\(SELECT\b[^\n]*(count\(\*\)|\bjson_agg\()""")
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            listOf(
                "MATCH (n:T) RETURN count(*) IN [1]",
                "MATCH (n:T) RETURN keys({a: count(*)})",
                "MATCH (n:T) RETURN collect(n.vs)[0] IN [1]",
                "MATCH (n:G) RETURN n.k AS k, count(*) IN [2] AS b ORDER BY k",
                // A node an aggregate gives, read by labels() and keys().
                "MATCH (n:T) RETURN labels(collect(n)[0])",
                "MATCH (n:T) RETURN keys(collect(n)[0])",
            ).forEach { cypher ->
                val sql = compiler.compile(cypher).sql
                assertFalse(inSubquery.containsMatchIn(sql), "${compiler::class.simpleName}: $cypher\n$sql")
            }
        }
    }

    private fun overList(aggregate: String) =
        "$aggregate aggregates, and a list comprehension's WHERE or projection, a quantifier's WHERE or a reduce()'s step holds no aggregate, " +
            "as in Neo4j: aggregate in a WITH first, and read the list it gives, " +
            "as in WITH collect(x) AS l RETURN [y IN l | y * 2]."

    @Test
    fun `an aggregate in a comprehension's projection or WHERE, a quantifier's WHERE or a reduce's step is refused on each store, as Neo4j refuses it`() {
        val refused = mapOf(
            "MATCH (n:T) RETURN [x IN [1] | collect(n.vs)[0]]" to "collect()",
            "MATCH (n:T) RETURN [x IN [1, 2] | count(*)]" to "count(*)",
            "MATCH (n:T) RETURN size([x IN [1, 2] | count(*)])" to "count(*)",
            "MATCH (n:T) RETURN reduce(s = 0, x IN [1, 2] | s + count(*))" to "count(*)",
            "MATCH (n:T) RETURN any(x IN [1] WHERE x = count(*))" to "count(*)",
            "MATCH (n:T) RETURN [x IN [1, 2] WHERE x = count(*) | x]" to "count(*)",
            "MATCH (n:T) RETURN [x IN [1] | count(*)] IN [[1]]" to "count(*)",
            "MATCH (n:T) WITH n, count(*) AS c WHERE all(x IN [1] WHERE count(*) > x) RETURN c" to "count(*)",
            "MATCH (n:T) WHERE any(x IN [1] WHERE x = count(*)) RETURN n" to "count(*)",
            "MATCH (n:T) RETURN [x IN [1] | [y IN [2] | sum(y)]]" to "sum()",
            // Measured on Neo4j 2026.10: an aggregate read in a body is refused however it is read, a list of a nested comprehension, an
            // argument, an IN's list; and over a WITH's rows as over a MATCH's.
            "MATCH (n:T) RETURN [x IN [1] | [y IN collect(n.vn) | y]]" to "collect()",
            "MATCH (n:T) RETURN [x IN [1] | size(collect(n.vn))]" to "collect()",
            "MATCH (n:T) RETURN [x IN [1] WHERE x IN collect(n.vn) | x]" to "collect()",
            "UNWIND [1, 2] AS x WITH x RETURN [y IN [x] | count(*)]" to "count(*)",
        )
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            refused.forEach { (cypher, aggregate) ->
                val message = assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }.message
                assertEquals(overList(aggregate), message, "${compiler::class.simpleName}: $cypher")
            }
        }
    }

    @Test
    fun `an aggregate as the list a comprehension, a quantifier or a reduce reads is taken`() = store().use { store ->
        assertEquals("[[6]]", store.run("MATCH (n:T) RETURN [x IN collect(n.vn) | x * 2]"))
        assertEquals("[3]", store.run("MATCH (n:T) RETURN reduce(s = 0, x IN collect(n.vn) | s + x)"))
        assertEquals("[true]", store.run("MATCH (n:T) RETURN any(x IN collect(n.vn) WHERE x = 3)"))
        // A COUNT { … } in a body aggregates in its own query.
        assertEquals("[[1]]", store.run("MATCH (n:T) RETURN [x IN [1] | COUNT { MATCH (m:T) RETURN count(*) AS c }]"))
        assertEquals("[[1]]", store.run("MATCH (n:T) RETURN [x IN [1] | COUNT { MATCH (m:T) }]"))
        // A comprehension in an aggregate's argument is read row by row, as Neo4j reads it.
        store.rows("CREATE (:L {l: [1, 2]})")
        assertEquals("[[[2,4]]]", store.run("MATCH (n:L) RETURN collect([x IN n.l | x * 2])"))
    }

    @Test
    fun `a write reads such a term's value for each group, as Neo4j gives it`() {
        // Each failed on all three SQL stores before: Postgres's aggregate in a WHERE, Oracle's ORA-06550, SQLite's misuse of count().
        store().use { store ->
            assertEquals("[true]", store.run("MATCH (n:T) WITH count(*) IN [1] AS b CREATE (r:R {b: b}) RETURN r.b"))
            assertEquals("[true]", store.run("MATCH (n:T) WITH n, count(*) AS c SET n.z = c IN [1] RETURN n.z"))
        }
        store().use { store ->
            store.rows("MATCH (n:G) WITH n.k AS k, count(*) IN [2] AS b MATCH (m:G {k: k}) SET m.b = b")
            assertEquals("[[1,true], [1,true], [2,false]]", store.run("MATCH (m:G) RETURN [m.k, m.b] ORDER BY m.k"))
            store.rows("MATCH (n:G) WITH n.k AS k, keys(collect(n {.k})[0]) AS ks MERGE (r:R {k: k}) ON CREATE SET r.ks = ks")
            assertEquals("[[1,[\"k\"]], [2,[\"k\"]]]", store.run("MATCH (r:R) RETURN [r.k, r.ks] ORDER BY r.k"))
        }
        val inSubquery = Regex("""\(SELECT\b[^\n]*count\(\*\)""")
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            val sql = compiler.compile("MATCH (n:T) WITH count(*) IN [1] AS b CREATE (r:R {b: b}) RETURN r.b").sql
            assertFalse(inSubquery.containsMatchIn(sql), "${compiler::class.simpleName}\n$sql")
        }
    }
}
