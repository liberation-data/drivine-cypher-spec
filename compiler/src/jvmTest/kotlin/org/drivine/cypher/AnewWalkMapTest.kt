package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A value made anew (`rand()`, `randomUUID()`) in the map of a variable-length relationship, a quantified path pattern's
 * relationship or node, or a shortest path's relationship, is made once for each relationship or node the walk steps over, and
 * again at each step of a path, as Neo4j makes it. Written into the walk's step, it was made again wherever the test read
 * it, and each store made those once for the statement, so the map almost never matched (drivine-cypher-spec#817).
 */
class AnewWalkMapTest {

    private val random = mapOf("postgres" to Regex("""\brandom\(\)"""), "oracle" to Regex("""DBMS_RANDOM\.VALUE"""), "sqlite" to Regex("""\brandom\(\)"""))

    private fun compilers() = listOf("postgres" to PostgresCypherCompiler("g"), "oracle" to OracleCypherCompiler("g"), "sqlite" to SqliteCypherCompiler("g"))

    private val refusal = "rand() or randomUUID() in the map or WHERE of a variable-length relationship or a quantified path pattern does not run on Oracle: " +
        "its walk is worked out once for the statement, so the value would be the same for every row."

    @Test
    fun `a walk's map that makes a value anew makes it once, in a subquery that reads the row the step takes`() {
        // Each statement, and the row whose key the subquery reads: a relationship's, or a node's.
        listOf(
            "MATCH (:H)-[:R*1..2 {w: toInteger(rand() * 31) + 1}]->(x) RETURN count(*)" to "e",
            "MATCH (:H)-[r:R*1..2 {w: toInteger(rand() * 31) + 1}]->(x) RETURN r" to "e",
            "MATCH p = (:C {n: 0})(()-[:S {w: toInteger(rand() * 2)}]->()){2}(:C {n: 2}) RETURN count(p)" to "e",
            "MATCH p = (:C {n: 0})((x)-[:S]->(y {m: toInteger(rand() * 2)})){2}(:C {n: 2}) RETURN count(p)" to "n",
            "MATCH p = shortestPath((:C {n: 0})-[:S* {w: toInteger(rand() * 2)}]->(:C {n: 2})) RETURN count(p)" to "e",
            "UNWIND range(1, 3) AS i OPTIONAL MATCH (:H)-[:R*1..2 {w: toInteger(rand() * 31) + 1}]->(x) RETURN count(x)" to "e",
            "MATCH (a:A) RETURN COUNT { MATCH (:H)-[:R*1..2 {w: toInteger(rand() * 31) + 1}]->(x) } AS c" to "e",
        ).forEach { (cypher, row) ->
            compilers().forEach { (store, compiler) ->
                if (store == "oracle") {
                    assertEquals(refusal, assertFailsWith<CompilerException>(cypher) { compiler.compile(cypher, emptyMap()) }.message)
                    return@forEach
                }
                val sql = compiler.compile(cypher, emptyMap()).sql
                assertEquals(1, random.getValue(store).findAll(sql).count(), "$store: $cypher\n$sql")
                val key = if (row == "e") "eid" else "nid"
                assertTrue(Regex("""\(SELECT (/\*\+ NO_MERGE \*/ )?$row\d+\.$key AS k, """).containsMatchIn(sql), "$store: $cypher\n$sql")
            }
        }
    }

    @Test
    fun `a walk's map that makes no value anew is tested in the step as it was`() {
        listOf(
            "MATCH (:H)-[:R*1..2 {w: 5}]->(x) RETURN count(*)",
            "MATCH p = (:C {n: 0})(()-[:S {w: 0}]->()){2}(:C {n: 2}) RETURN count(p)",
        ).forEach { cypher ->
            compilers().forEach { (store, compiler) ->
                val sql = compiler.compile(cypher, emptyMap()).sql
                assertTrue(!Regex("""\.(eid|nid) AS k, """).containsMatchIn(sql), "$store: $cypher\n$sql")
            }
        }
    }

    @Test
    fun `Oracle refuses every walk's map that makes a value anew, its walk worked out once for the statement`() {
        listOf(
            "MATCH (:H)-[:R*1..2 {w: toInteger(rand() * 31) + 1}]->(x) RETURN count(*)",
            "MATCH (:H)<-[:R* {id: randomUUID()}]-(x) RETURN x",
            "MATCH (:H)-[:R*0.. {w: 1, v: rand() < 0.5}]-(x) RETURN x",
            "MATCH p = (:C {n: 0})(()-[:S {w: toInteger(rand() * 2)}]->()){2}(:C {n: 2}) RETURN count(p)",
            "MATCH p = (:C {n: 0})((x)-[:S]->(y {m: toInteger(rand() * 2)})){2}(:C {n: 2}) RETURN count(p)",
            "MATCH p = (:C {n: 0})((x {m: rand()})-[:S]->(y)){1,3}(:C {n: 2}) RETURN count(p)",
            "MATCH (:C {n: 0})-[:S {w: toInteger(rand() * 2)}]->{1,2}(x) RETURN x",
            "MATCH p = shortestPath((:C {n: 0})-[:S* {w: toInteger(rand() * 2)}]->(:C {n: 2})) RETURN count(p)",
            "MATCH p = allShortestPaths((:C {n: 0})-[:S* {w: toInteger(rand() * 2)}]->(:C {n: 2})) RETURN count(p)",
            "MATCH (a:C), (b:C) MATCH p = shortestPath((a)-[:S*..3 {w: rand()}]-(b)) RETURN length(p)",
            "UNWIND range(1, 3) AS i OPTIONAL MATCH (:H)-[:R*1..2 {w: toInteger(rand() * 31) + 1}]->(x) RETURN count(x)",
            "MATCH (a:A) RETURN COUNT { MATCH (:H)-[:R*1..2 {w: toInteger(rand() * 31) + 1}]->(x) } AS c",
            "MATCH (a:A) WHERE EXISTS { MATCH (a)-[:R*1..2 {w: rand()}]->() } RETURN a",
            "MATCH (a:A) RETURN [(a)-[:R*1..2 {w: rand()}]->(x) | x] AS l",
            "MATCH (a:A) WHERE (a)-[:R*1..2 {w: rand()}]->() RETURN a",
            "MATCH (a:A) CALL (a) { MATCH (a)((x)-[:R {w: rand()}]->(y)){1,2} RETURN count(y) AS c } RETURN c",
            "MATCH (a:A)-[:R*1..2 {w: rand()}]->(b) SET b.seen = true",
        ).forEach { cypher ->
            assertEquals(refusal, assertFailsWith<CompilerException>(cypher) { OracleCypherCompiler("g").compile(cypher, emptyMap()) }.message)
            listOf(PostgresCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { it.compile(cypher, emptyMap()) }
        }
    }

    @Test
    fun `Oracle compiles a walk's map that makes no value anew, beside a value made anew elsewhere`() {
        listOf(
            "MATCH (:H)-[:R*1..2 {w: 5}]->(x) RETURN count(*)",
            "MATCH (:H)-[:R*1..2 {w: 5}]->(x {k: rand()}) RETURN count(*)",
            "MATCH (:C {n: 0})-[:S {w: 0}]->()-[:S]->+({m: rand()}) RETURN 1",
            "MATCH (:H)-[:R*1..2]->(x) WHERE rand() < 0.5 RETURN x, randomUUID() AS u",
            "MATCH (h:H)-[:R {w: rand()}]->(x)-[:R*1..2 {w: 1}]->(y) RETURN y",
            "MATCH p = (:C {n: 0})(()-[:S {w: 0}]->({m: 0})){2}(:C {n: 2}) RETURN count(p), rand()",
            "MATCH p = shortestPath((:C {n: toInteger(rand() * 2)})-[:S* {w: 0}]->(:C {n: 2})) RETURN count(p)",
            "WITH rand() AS r MATCH (:H)-[:R*1..2 {w: 1}]->(x) RETURN r, x",
            "MATCH (a:A) RETURN COUNT { MATCH (a)-[:R*1..2 {w: 1}]->(x) WHERE rand() < 0.5 } AS c",
        ).forEach { cypher -> OracleCypherCompiler("g").compile(cypher, emptyMap()) }
    }

    @Test
    fun `a walk's map that makes a value anew matches each relationship by a value of its own, for each row`() {
        SqliteStore().use { store ->
            store.rows("UNWIND range(1, 31) AS i CREATE (:A {k: i})", emptyMap())
            store.rows("CREATE (h:H) WITH h MATCH (a:A) CREATE (h)-[:R]->(a)", emptyMap())
            store.rows("MATCH (:H)-[r:R]->(a) SET r.w = a.k", emptyMap())
            store.rows("CREATE (:C {n: 0, m: 0})-[:S {w: 0}]->(:C {n: 1, m: 0})-[:S {w: 0}]->(:C {n: 2, m: 0})", emptyMap())
            // Each of the two relationships of the one path matches with chance one half: the path, with chance one quarter, where a
            // value made once for the path would match it with chance one half. Of 2,000 rows, 500 are matched on average, with a
            // standard deviation under 20: outside the band 300 to 700, a chance below 1e-20; the bug matched all of them or none.
            listOf(
                "UNWIND range(1, 2000) AS i MATCH p = (:C {n: 0})-[:S*2..2 {w: toInteger(rand() * 2)}]->(:C {n: 2}) RETURN count(p)",
                // Walked backwards from its later node, and with no direction: each relationship is still tested once a step.
                "UNWIND range(1, 2000) AS i MATCH p = (:C {n: 2})<-[:S*2..2 {w: toInteger(rand() * 2)}]-(:C {n: 0}) RETURN count(p)",
                "UNWIND range(1, 2000) AS i MATCH p = (:C {n: 0})-[:S*2..2 {w: toInteger(rand() * 2)}]-(:C {n: 2}) RETURN count(p)",
                "UNWIND range(1, 2000) AS i MATCH p = (:C {n: 0})(()-[:S {w: toInteger(rand() * 2)}]->()){2}(:C {n: 2}) RETURN count(p)",
                "UNWIND range(1, 2000) AS i MATCH p = (:C {n: 0})((x)-[:S]->(y {m: toInteger(rand() * 2)})){2}(:C {n: 2}) RETURN count(p)",
                "UNWIND range(1, 2000) AS i OPTIONAL MATCH p = (:C {n: 0})-[:S*2..2 {w: toInteger(rand() * 2)}]->(:C {n: 2}) RETURN count(p)",
                "UNWIND range(1, 2000) AS i MATCH p = shortestPath((:C {n: 0})-[:S* {w: toInteger(rand() * 2)}]->(:C {n: 2})) RETURN count(p)",
                "UNWIND range(1, 2000) AS i RETURN sum(COUNT { MATCH (:C {n: 0})-[:S*2..2 {w: toInteger(rand() * 2)}]->(:C {n: 2}) })",
                // A null made for a relationship matches it not: matched, it would keep every path.
                "UNWIND range(1, 2000) AS i MATCH p = (:C {n: 0})-[:S*2..2 {w: CASE WHEN rand() < 0.5 THEN null ELSE 0 END}]->(:C {n: 2}) RETURN count(p)",
            ).forEach { cypher ->
                val matched = store.rows(cypher, emptyMap()).single().toInt()
                assertTrue(matched in 300..700, "$cypher: $matched")
            }
            // Each of 31 relationships matches with chance 1/31: a row counts about 1, and 0 with chance about e⁻¹. That all 40 rows
            // count the same has a chance below 1e-16; the bug counted 0 in every row, or 1 for a value made once for the row.
            listOf(
                "UNWIND range(1, 40) AS i OPTIONAL MATCH (:H)-[:R*1..2 {w: toInteger(rand() * 31) + 1}]->(x) WITH i, count(x) AS c RETURN c",
                "UNWIND range(1, 40) AS i MATCH (h:H) RETURN COUNT { MATCH (h)-[:R*1..2 {w: toInteger(rand() * 31) + 1}]->(x) } AS c",
                "UNWIND range(1, 40) AS i OPTIONAL MATCH (:H)((x)-[:R {w: toInteger(rand() * 31) + 1}]->(y)){1,2} WITH i, count(y) AS c RETURN c",
            ).forEach { cypher ->
                val counts = store.rows(cypher, emptyMap()).map(String::toInt)
                assertTrue(counts.size == 40 && counts.toSet().size > 1, "$cypher: $counts")
            }
        }
    }

    @Test
    fun `queries yaml's step over the spec's graph`() {
        SqliteStore().use { store ->
            store.rows(
                "CREATE (k:Person {name: 'Keanu'}), (c:Person {name: 'Carrie'}), (m:Movie {title: 'The Matrix'}), (r:Movie {title: 'The Matrix Reloaded'}), " +
                    "(k)-[:ACTED_IN {role: 'Neo'}]->(m), (k)-[:ACTED_IN {role: 'Neo'}]->(r), (c)-[:ACTED_IN {role: 'Trinity'}]->(m), (c)-[:ACTED_IN {role: 'Trinity'}]->(r)",
                emptyMap(),
            )
            assertEquals(
                listOf("true"),
                store.rows(
                    "UNWIND range(1, 2000) AS i MATCH p = (:Person {name: 'Keanu'})-[:ACTED_IN*2..2 {role: CASE WHEN rand() < 0.5 THEN 'Neo' ELSE 'Trinity' END}]-(:Person {name: 'Carrie'}) " +
                        "WITH count(p) AS n RETURN n >= 600 AND n <= 1400",
                    emptyMap(),
                ),
            )
        }
    }
}
