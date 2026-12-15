package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `rand()`, compiled as `randomUUID()` is, a value made anew each time it is called: a float from 0 to 1, made once for each
 * row however often what binds it is read, and again for each item of a comprehension, a quantifier or a reduce. The openCypher
 * TCK's quantifier invariants (Quantifier9 to 12) shuffle their lists with it. Run on SQLite in memory; the stores' own steps
 * are the spec's, in `queries.yaml`.
 */
class RandTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    private fun rows(cypher: String): String = SqliteStore().use { store -> store.rows(cypher, emptyMap()).joinToString(", ") }

    @Test
    fun `rand gives a float from 0 to 1, made anew for each row and each item, and once for what binds it`() {
        mapOf(
            // A float from 0 to 1, never 1, of 2,000 rows a different one each, and a float, as r - r is 0.0 below.
            "UNWIND range(1, 2000) AS i WITH rand() AS r WITH collect(r) AS rs RETURN [all(r IN rs WHERE r >= 0.0 AND r < 1.0), size(rs)]" to "[true,2000]",
            "UNWIND range(1, 2000) AS i WITH rand() AS r RETURN count(DISTINCT r)" to "2000",
            // Bound by a WITH, one value however often it is read; sorted by, by the value given.
            "UNWIND range(1, 3) AS i WITH rand() AS r RETURN collect(r = r)" to "[true,true,true]",
            "UNWIND range(1, 20) AS i WITH rand() AS r ORDER BY r WITH collect(r) AS rs RETURN all(k IN range(1, size(rs) - 1) WHERE rs[k - 1] <= rs[k])" to "true",
            "WITH rand() AS r RETURN [r * 2 = r + r, r - r]" to "[true,0.0]",
            // Two calls are two values, as in Neo4j.
            "UNWIND range(1, 50) AS i WITH rand() = rand() AS same WITH collect(same) AS sames RETURN any(s IN sames WHERE NOT s)" to "true",
            // Made again for each item of a comprehension, in its WHERE and in what it gives, and of a quantifier's.
            "UNWIND [x IN range(1, 200) | rand()] AS r RETURN count(DISTINCT r)" to "200",
            "UNWIND range(1, 5) AS i WITH i, size([x IN range(1, 200) WHERE rand() < 0.5]) AS n RETURN collect(n > 0 AND n < 200)" to "[true,true,true,true,true]",
            "UNWIND range(1, 5) AS i WITH any(x IN range(1, 200) WHERE rand() < 0.5) AND NOT all(x IN range(1, 200) WHERE rand() < 0.5) AS b RETURN collect(b)" to "[true,true,true,true,true]",
            "RETURN reduce(s = 0, x IN range(1, 200) | s + CASE WHEN rand() < 0.5 THEN 1 ELSE 0 END) IN range(1, 199)" to "true",
            // In a CASE, as the TCK shuffles a list, and in a WHERE over the rows. The TCK reverses the list where this cuts its head, as reverse() is a host function the test store lacks.
            "UNWIND range(1, 200) AS i WITH CASE WHEN rand() < 0.5 THEN 'a' ELSE 'b' END AS c RETURN count(DISTINCT c)" to "2",
            "UNWIND range(1, 200) AS i WITH i WHERE rand() < 0.5 WITH count(*) AS n RETURN n > 0 AND n < 200" to "true",
        ).forEach { (cypher, expected) -> assertEquals(expected, rows(cypher), cypher) }
    }

    @Test
    fun `a TCK quantifier invariant over a list shuffled with rand gives what Neo4j gives`() {
        val shuffled = """
            WITH [1, null, true, 4.5, 'abc', false, '', [234, false], {a: null, b: true, c: 15.2}, {}, [], [null], [[{b: [null]}]]] AS inputList
            UNWIND inputList AS x
            WITH inputList, x, [ y IN inputList WHERE rand() > 0.5 | y] AS list
            WITH inputList, CASE WHEN rand() < 0.5 THEN list[1..] ELSE list END + x AS list
            WITH list WHERE size(list) > 0
        """.trimIndent()
        assertEquals("false", rows("$shuffled WITH single(x IN list WHERE false) AS result, count(*) AS cnt RETURN result"))
        assertEquals("true", rows("$shuffled WITH all(x IN list WHERE true) AS result, count(*) AS cnt RETURN result"))
    }

    @Test
    fun `rand is made anew for each node a write makes, sets or merges, and each item FOREACH reads, and once for what binds it`() {
        SqliteStore().use { store ->
            mapOf(
                "UNWIND range(1, 50) AS i CREATE (n:N {x: rand()}) RETURN count(DISTINCT n.x)" to "50",
                "MATCH (n:N) WITH n, rand() AS r SET n.y = r, n.z = r RETURN count(DISTINCT n.y), sum(CASE WHEN n.y = r AND n.z = r THEN 1 ELSE 0 END)" to "[50,50]",
                "MATCH (n:N) SET n.w = rand() RETURN count(DISTINCT n.w)" to "50",
                "UNWIND range(1, 10) AS i MERGE (n:N {m: rand()}) RETURN count(DISTINCT n.m)" to "10",
                "FOREACH (i IN range(1, 20) | CREATE (:N {f: rand()}))" to "",
                "MATCH (n:N) WITH collect(n.x) + collect(n.m) + collect(n.f) AS vs RETURN [size(vs), all(v IN vs WHERE v >= 0.0 AND v < 1.0)]" to "[80,true]",
            ).forEach { (cypher, expected) -> assertEquals(expected, store.rows(cypher, emptyMap()).joinToString(", "), cypher) }
        }
    }

    @Test
    fun `an aggregate whose argument calls rand or randomUUID is refused, as Neo4j refuses it`() {
        listOf(
            "RETURN collect(rand())" to "rand()",
            "RETURN count(DISTINCT randomUUID())" to "randomUUID()",
            "RETURN sum(1 + rand())" to "rand()",
            "RETURN collect([x IN range(1, 3) WHERE rand() < 0.5])" to "rand()",
            "RETURN collect(reduce(s = 0, x IN [1] | s + rand()))" to "rand()",
            "UNWIND [1, 2] AS i WITH i % 2 AS k, count(*) AS c WHERE max(rand()) > 2 RETURN k" to "rand()",
            "UNWIND [1, 2] AS i RETURN i % 2 AS k, count(*) AS c ORDER BY avg(rand())" to "rand()",
            "MATCH (n) CALL (n) { RETURN collect(rand()) AS r } RETURN r" to "rand()",
            "MATCH (n) RETURN COUNT { MATCH (m) RETURN max(randomUUID()) } AS c" to "randomUUID()",
        ).forEach { (cypher, call) ->
            compilers.forEach { compiler ->
                val refused = assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }.message!!
                assertTrue(refused.startsWith("$call makes a value anew each time it is called"), "$cypher: $refused")
            }
        }
        // Made first, what it gives is aggregated; and one a subquery's own query calls is that query's, not the aggregate's.
        listOf(
            "UNWIND [1, 2] AS i WITH rand() AS r RETURN collect(r)",
            "RETURN collect(COUNT { UNWIND [1, 2] AS i WITH rand() AS r WHERE r < 2 RETURN r })",
        ).forEach { cypher -> compilers.forEach { compiler -> assertTrue(compiler.compile(cypher).sql.isNotEmpty(), cypher) } }
        // A pattern comprehension's, a pattern's and EXISTS { … }'s too, which Neo4j plans as subqueries; drawn for each item.
        SqliteStore().use { store ->
            store.rows("CREATE (a:A) WITH a UNWIND range(1, 200) AS i CREATE (a)-[:R]->(:B)", emptyMap())
            mapOf(
                "MATCH (a:A) RETURN collect(size([(a)-->(m) WHERE rand() < 0.5 | m]))[0] IN range(1, 199)" to "true",
                "MATCH (a:A) RETURN count(DISTINCT [(a)-->(m) | rand()][0])" to "1",
                "MATCH (a:A) RETURN collect(EXISTS { (a)-->(m) WHERE rand() < 2 })" to "[true]",
            ).forEach { (cypher, expected) ->
                assertEquals(expected, store.rows(cypher, emptyMap()).joinToString(", "), cypher)
                compilers.forEach { compiler -> assertTrue(compiler.compile(cypher).sql.isNotEmpty(), cypher) }
            }
        }
    }

    @Test
    fun `rand takes no argument`() {
        compilers.forEach { compiler ->
            assertEquals("rand() takes no argument.", assertThrows<CompilerException> { compiler.compile("RETURN rand(1)") }.message)
        }
        compilers.forEach { compiler -> assertTrue(compiler.compile("RETURN rand()").sql.isNotEmpty()) }
    }
}
