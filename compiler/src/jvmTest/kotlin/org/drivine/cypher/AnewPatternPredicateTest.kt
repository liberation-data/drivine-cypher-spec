package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A pattern used as a condition, `WHERE (a)-[:R {w: rand()}]->()`, whose map makes a value anew (`rand()`, `randomUUID()`) is
 * the `EXISTS { MATCH … }` it means, and is worked out again for each row, as Neo4j works it out. Compiled as a subquery that
 * read nothing of the row, each store worked it out once, and gave every row the same answer (drivine-cypher-spec#820).
 */
class AnewPatternPredicateTest {

    private fun compilers() = listOf("postgres" to PostgresCypherCompiler("g"), "oracle" to OracleCypherCompiler("g"), "sqlite" to SqliteCypherCompiler("g"))

    private val walkRefusal = "rand() or randomUUID() in the map or WHERE of a variable-length relationship or a quantified path pattern does not run on Oracle: " +
        "its walk is worked out once for the statement, so the value would be the same for every row."

    private val plain = "(:C {n: 0})-[:S {w: toInteger(rand() * 2)}]->(:C {n: 1})"
    private val walk = "(:C {n: 0})-[:S*2..2 {w: toInteger(rand() * 2)}]->(:C {n: 2})"

    @Test
    fun `a pattern predicate that makes a value anew is compiled as the EXISTS { MATCH … } it means`() {
        listOf(
            "UNWIND range(1, 3) AS i WITH i WHERE P RETURN i",
            "UNWIND range(1, 3) AS i WITH i WHERE NOT P RETURN i",
            "UNWIND range(1, 3) AS i RETURN CASE WHEN P THEN 1 ELSE 0 END AS b",
            "UNWIND range(1, 3) AS i RETURN NOT P AS b",
            "UNWIND range(1, 3) AS i WITH i, P AND i > 0 AS b RETURN b",
            "UNWIND range(1, 3) AS i WITH i, count(*) AS k WHERE P RETURN i",
            "UNWIND range(1, 3) AS i WITH i ORDER BY CASE WHEN P THEN 0 ELSE 1 END RETURN i",
            "MATCH (a:C) RETURN [(a)-[:S]->(d) WHERE P | d.n] AS l",
            "UNWIND range(1, 3) AS i RETURN reduce(s = 0, j IN range(1, 4) | s + CASE WHEN P THEN 1 ELSE 0 END) AS r",
            "MATCH (c:C {n: 0}) WHERE (c)-[:S {w: toInteger(rand() * 2)}]->(:C {n: 1}) RETURN c",
            "MATCH (c:C {n: 0}) WHERE (c)-[:S*2..2 {w: toInteger(rand() * 2)}]->(:C {n: 2}) RETURN c",
        ).flatMap { form -> listOf(plain, walk).map { form.replace("P", it) to form.replace("P", "EXISTS { MATCH $it }") } }.distinct().forEach { (predicate, query) ->
            compilers().forEach { (store, compiler) ->
                if (store == "oracle" && "*2..2" in predicate) {
                    assertEquals(walkRefusal, assertFailsWith<CompilerException>(predicate) { compiler.compile(predicate, emptyMap()) }.message)
                    return@forEach
                }
                val sql = compiler.compile(predicate, emptyMap()).sql
                assertEquals(compiler.compile(query, emptyMap()).sql, sql, "$store: $predicate")
                assertEquals(compiler.compile(query.replace("EXISTS { MATCH ", "EXISTS { "), emptyMap()).sql, sql, "$store: $predicate")
            }
        }
    }

    @Test
    fun `a pattern predicate that makes a value anew compiles wherever it stands`() {
        listOf(
            "UNWIND range(1, 3) AS i OPTIONAL MATCH (c:C {n: 0}) WHERE (c)-[:S {w: toInteger(rand() * 2)}]->(:C {n: 1}) RETURN c",
            "UNWIND range(1, 3) AS i RETURN i ORDER BY CASE WHEN $plain THEN 0 ELSE 1 END",
            "UNWIND range(1, 3) AS i RETURN sum(CASE WHEN $plain THEN 1 ELSE 0 END) AS n",
            "UNWIND range(1, 3) AS i RETURN [j IN range(1, 4) WHERE $plain] AS l",
            "UNWIND range(1, 3) AS i RETURN [j IN range(1, 4) | CASE WHEN $plain THEN 1 ELSE 0 END] AS l",
            "UNWIND range(1, 3) AS i RETURN any(j IN range(1, 4) WHERE $plain) AS b",
            "UNWIND range(1, 3) AS i RETURN COUNT { UNWIND range(1, 4) AS j WITH j WHERE $plain RETURN j } AS n",
            "UNWIND range(1, 3) AS i RETURN EXISTS { MATCH (c:C) WHERE $plain } AS b",
            "UNWIND range(1, 3) AS i WITH i, $plain AND i > 0 AS b RETURN b",
            "UNWIND range(1, 3) AS i RETURN count(CASE WHEN $walk THEN 1 END) AS n",
        ).forEach { cypher ->
            compilers().forEach { (store, compiler) ->
                if (store == "oracle" && "*2..2" in cypher) {
                    assertEquals(walkRefusal, assertFailsWith<CompilerException>(cypher) { compiler.compile(cypher, emptyMap()) }.message)
                    return@forEach
                }
                runCatching { compiler.compile(cypher, emptyMap()) }.getOrElse { throw AssertionError("$store: $cypher", it) }
            }
        }
    }

    @Test
    fun `a pattern predicate that makes no value anew is compiled as it was, with no UUID`() {
        val uuid = mapOf("postgres" to Regex("""gen_random_uuid\("""), "oracle" to Regex("""\bUUID\(\)"""), "sqlite" to Regex("""drivine_uuid\("""))
        listOf(
            "MATCH (a:A) WHERE (a)-[:R]->() RETURN a",
            "MATCH (a:A) WHERE (a)-[:R {w: 1}]->(:B {k: 2}) RETURN a",
            "MATCH (a:A) WHERE (a)-[:R*1..2 {w: 1}]->() RETURN a",
            "MATCH (a:A) RETURN CASE WHEN (a)-[:R]->() THEN 1 ELSE 0 END AS b",
            "MATCH (a:A) WHERE NOT (a)-[:R]->() AND rand() < 0.5 RETURN a",
        ).forEach { cypher ->
            compilers().forEach { (store, compiler) ->
                val sql = compiler.compile(cypher, emptyMap()).sql
                assertEquals(0, uuid.getValue(store).findAll(sql).count(), "$store: $cypher\n$sql")
            }
        }
    }

    @Test
    fun `a pattern predicate that makes a value anew gives each row a truth of its own`() {
        SqliteStore().use { store ->
            store.rows("CREATE (:C {n: 0})-[:S {w: 0}]->(:C {n: 1})-[:S {w: 0}]->(:C {n: 2})", emptyMap())
            // The plain relationship matches with chance one half, and the walk's two with one quarter, for each row, or each item of a
            // comprehension: of 2,000 trials, 1,000 or 500 on average. By Hoeffding's bound, a count 200 or more from its mean has a
            // chance below 2e^-40, under 1e-17, for each statement. The bug kept every row or none.
            listOf(
                "UNWIND range(1, 2000) AS i WITH i WHERE $plain RETURN count(*)" to 1000,
                "UNWIND range(1, 2000) AS i WITH i WHERE $walk RETURN count(*)" to 500,
                "UNWIND range(1, 2000) AS i WITH i WHERE NOT $plain RETURN count(*)" to 1000,
                "UNWIND range(1, 2000) AS i WITH i WHERE NOT $walk RETURN count(*)" to 1500,
                "UNWIND range(1, 2000) AS i RETURN sum(CASE WHEN $plain THEN 1 ELSE 0 END)" to 1000,
                "UNWIND range(1, 2000) AS i RETURN sum(CASE WHEN $walk THEN 1 ELSE 0 END)" to 500,
                "UNWIND range(1, 2000) AS i WITH i, $plain AND i > 0 AS b RETURN sum(CASE WHEN b THEN 1 ELSE 0 END)" to 1000,
                "UNWIND range(1, 2000) AS i MATCH (c:C {n: 0}) WHERE (c)-[:S {w: toInteger(rand() * 2)}]->(:C {n: 1}) RETURN count(*)" to 1000,
                "UNWIND range(1, 2000) AS i MATCH (c:C {n: 0}) WHERE (c)-[:S*2..2 {w: toInteger(rand() * 2)}]->(:C {n: 2}) RETURN count(*)" to 500,
                "UNWIND range(1, 2000) AS i OPTIONAL MATCH (c:C {n: 0}) WHERE (c)-[:S {w: toInteger(rand() * 2)}]->(:C {n: 1}) RETURN count(c)" to 1000,
                "UNWIND range(1, 2000) AS i RETURN sum(COUNT { MATCH (c:C {n: 0}) WHERE (c)-[:S {w: toInteger(rand() * 2)}]->(:C {n: 1}) })" to 1000,
                "UNWIND range(1, 200) AS i RETURN sum(size([j IN range(1, 10) WHERE $plain]))" to 1000,
                "UNWIND range(1, 200) AS i RETURN sum(size([j IN range(1, 10) WHERE $walk]))" to 500,
                "UNWIND range(1, 200) AS i UNWIND [j IN range(1, 10) | CASE WHEN $plain THEN 1 ELSE 0 END] AS x RETURN sum(x)" to 1000,
            ).forEach { (cypher, mean) ->
                val kept = store.rows(cypher, emptyMap()).single().toInt()
                assertTrue(kept in mean - 200..mean + 200, "$cypher: $kept")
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
                    "UNWIND range(1, 2000) AS i WITH i WHERE (:Person {name: 'Keanu'})-[:ACTED_IN {role: CASE WHEN rand() < 0.5 THEN 'Neo' ELSE 'Trinity' END}]->(:Movie {title: 'The Matrix'}) " +
                        "WITH count(*) AS n RETURN n >= 800 AND n <= 1200",
                    emptyMap(),
                ),
            )
        }
    }
}
