package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A value made anew (`rand()`, `randomUUID()`) in a quantified path pattern's own WHERE is made once for each step of the walk,
 * and again for each row, as Neo4j makes it, and as [AnewWalkMapTest] has it for the group's maps. Written into the walk's step,
 * it was made once for the statement, so every row matched the same paths, and a WHERE that tests the value with `=` made it
 * again in each place the test read it (drivine-cypher-spec#823).
 */
class AnewGroupWhereTest {

    private val random = mapOf("postgres" to Regex("""\brandom\(\)"""), "sqlite" to Regex("""\brandom\(\)"""))

    private val refusal = "rand() or randomUUID() in the map or WHERE of a variable-length relationship or a quantified path pattern does not run on Oracle: " +
        "its walk is worked out once for the statement, so the value would be the same for every row."

    /** Statements whose quantified path pattern's WHERE makes a value anew. */
    private val anew = listOf(
        "MATCH p = (:C {n: 0})((x)-[:S]->(y) WHERE rand() < 0.5){2}(:C {n: 2}) RETURN count(p)",
        "MATCH p = (:C {n: 0})((x)-[r:S]->(y) WHERE r.w = toInteger(rand() * 2)){2}(:C {n: 2}) RETURN count(p)",
        "MATCH p = (:C {n: 0})((x)-[:S]->(y) WHERE y.m = toInteger(rand() * 2)){2}(:C {n: 2}) RETURN count(p)",
        "MATCH p = (:C {n: 0})((x)-[:S]->(y) WHERE rand() < 0.5){1,2}(b) RETURN count(p)",
        // A group of two relationships: one value for each step, not each relationship.
        "MATCH p = (:C {n: 0})((x)-[:S]->()-[:S]->(y) WHERE rand() < 0.5){1}(b) RETURN count(p)",
        // A WHERE that reads a variable from outside the group.
        "MATCH (a:C {n: 0}) MATCH p = (a)((x)-[:S]->(y) WHERE y.n > a.n AND rand() < 0.5){2}(b) RETURN count(p)",
        "UNWIND range(1, 3) AS i OPTIONAL MATCH p = (:C {n: 0})((x)-[:S]->(y) WHERE rand() < 0.5){2}(:C {n: 2}) RETURN count(p)",
        "MATCH (a:A) RETURN COUNT { MATCH (:C {n: 0})((x)-[:S]->(y) WHERE rand() < 0.5){2}(:C {n: 2}) } AS c",
        "MATCH (:C {n: 0})((x)-[:S]->(y) WHERE x.id = randomUUID()){1,2}(b) RETURN b",
    )

    @Test
    fun `a quantified path pattern's WHERE that makes a value anew makes it once, in a subquery that reads the step's relationship`() {
        anew.forEach { cypher ->
            listOf("postgres" to PostgresCypherCompiler("g"), "sqlite" to SqliteCypherCompiler("g")).forEach { (store, compiler) ->
                val sql = compiler.compile(cypher, emptyMap()).sql
                if ("rand()" in cypher) assertEquals(1, random.getValue(store).findAll(sql).count(), "$store: $cypher\n$sql")
                assertTrue(Regex("""\(SELECT (/\*\+ NO_MERGE \*/ )?e\d+\.eid AS k, """).containsMatchIn(sql), "$store: $cypher\n$sql")
            }
        }
    }

    @Test
    fun `a quantified path pattern's WHERE that makes a value anew gives the step's key, so Postgres makes it for each step`() {
        // `rand() < 0.5` reads nothing of the step: where the subquery gave 1, Postgres dropped its unread `k`, and the subquery,
        // then reading nothing of the step, was made once for each row, its walk's every step kept or none (about 2,000 of the
        // spec's 4,000 paths, not 1,000). A map's test reads the step's props, so its subquery is left as it was.
        val keyed = Regex("""\(SELECT CASE WHEN .*? THEN (m\d+)\.k END FROM \(SELECT (/\*\+ NO_MERGE \*/ )?e\d+\.eid AS k, .*?\) \1\) IS NOT NULL""")
        anew.forEach { cypher ->
            listOf(PostgresCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
                val sql = compiler.compile(cypher, emptyMap()).sql
                assertTrue(keyed.containsMatchIn(sql), "$cypher\n$sql")
            }
        }
        listOf(
            "UNWIND range(1, 3) AS i MATCH p = (:C {n: 0})-[:S*2..2 {w: toInteger(rand() * 2)}]->(:C {n: 2}) RETURN count(p)",
            "UNWIND range(1, 3) AS i MATCH p = (:C {n: 0})((x)-[:S {w: toInteger(rand() * 2)}]->(y)){2}(:C {n: 2}) RETURN count(p)",
        ).forEach { cypher ->
            val sql = PostgresCypherCompiler("g").compile(cypher, emptyMap()).sql
            assertTrue(!keyed.containsMatchIn(sql) && Regex("""THEN 1 END FROM \(SELECT e\d+\.eid AS k, """).containsMatchIn(sql), "$cypher\n$sql")
        }
    }

    @Test
    fun `Oracle refuses a quantified path pattern's WHERE that makes a value anew, its walk worked out once for the statement`() {
        (
            // A WHERE that reads a variable from outside the group is refused on Oracle before, as such a group is.
            anew.filterNot { "a.n" in it } + listOf(
                "MATCH (a:A) WHERE EXISTS { MATCH (a)((x)-[:R]->(y) WHERE rand() < 0.5){1,2} } RETURN a",
                "MATCH (a:A)((x)-[:R]->(y) WHERE rand() < 0.5){1,2}(b) SET b.seen = true",
            )
        ).forEach { cypher ->
            assertEquals(refusal, assertFailsWith<CompilerException>(cypher) { OracleCypherCompiler("g").compile(cypher, emptyMap()) }.message)
            listOf(PostgresCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { it.compile(cypher, emptyMap()) }
        }
    }

    @Test
    fun `a quantified path pattern's WHERE that makes no value anew is tested in the step as it was`() {
        listOf(
            "MATCH p = (:C {n: 0})((x)-[r:S]->(y) WHERE r.w = 0 AND y.m = 0){2}(:C {n: 2}) RETURN count(p)",
            "MATCH p = (:C {n: 0})((x)-[:S]->(y) WHERE y.n > x.n){1,2}(b) RETURN count(p), rand()",
            "MATCH (a:C {n: 0}) MATCH p = (a)((x)-[:S]->(y) WHERE y.n > a.n){2}(b) RETURN count(p)",
        ).forEach { cypher ->
            // On Oracle, a group that reads a variable from outside it is refused as before.
            listOfNotNull(PostgresCypherCompiler("g"), OracleCypherCompiler("g").takeIf { "a.n" !in cypher }, SqliteCypherCompiler("g")).forEach { compiler ->
                val sql = compiler.compile(cypher, emptyMap()).sql
                assertTrue(!Regex("""\.(eid|nid) AS k, """).containsMatchIn(sql), "$cypher\n$sql")
            }
        }
    }

    @Test
    fun `a quantified path pattern's WHERE that makes a value anew matches each step by a value of its own, for each row`() {
        SqliteStore().use { store ->
            store.rows("CREATE (:C {n: 0, m: 0})-[:S {w: 0}]->(:C {n: 1, m: 0})-[:S {w: 0}]->(:C {n: 2, m: 0})", emptyMap())
            // Each step matches with chance one half, drawn again for each row; the bug matched all 2,000 rows or none. Exactly, as
            // binomial (or, for {1,2}, its sum of 2,000 rows of 0, 1 or 2 paths with chance ½, ¼, ¼) counts: a count of mean 500 is
            // outside 350 to 650 with chance 2.2e-14, of mean 1,000 outside 850 to 1,150 with chance 1.6e-11, and of mean 1,500
            // outside 1,200 to 1,800 with chance 6.8e-16.
            listOf(
                "UNWIND range(1, 2000) AS i MATCH p = (:C {n: 0})((x)-[:S]->(y) WHERE rand() < 0.5){2}(:C {n: 2}) RETURN count(p)" to 350..650,
                "UNWIND range(1, 2000) AS i MATCH p = (:C {n: 0})((x)-[:S]->(y) WHERE rand() < 0.5){1}(:C {n: 1}) RETURN count(p)" to 850..1150,
                "UNWIND range(1, 2000) AS i MATCH p = (:C {n: 0})((x)-[:S]->(y) WHERE rand() < 0.5){1,2}(b) RETURN count(p)" to 1200..1800,
                // Tested with =, the value was made again in each place the test read it, so even one row's steps rarely matched.
                "UNWIND range(1, 2000) AS i MATCH p = (:C {n: 0})((x)-[r:S]->(y) WHERE r.w = toInteger(rand() * 2)){2}(:C {n: 2}) RETURN count(p)" to 350..650,
                // Neo4j matched about ⅛ here, testing the end node's condition once more: made once for each step, it is ¼.
                "UNWIND range(1, 2000) AS i MATCH p = (:C {n: 0})((x)-[:S]->(y) WHERE y.m = toInteger(rand() * 2)){2}(:C {n: 2}) RETURN count(p)" to 350..650,
                // A group of two relationships: one value for its one step.
                "UNWIND range(1, 2000) AS i MATCH p = (:C {n: 0})((x)-[:S]->()-[:S]->(y) WHERE rand() < 0.5){1}(:C {n: 2}) RETURN count(p)" to 850..1150,
                // A relationship's map and the group's WHERE that both make a value: each made on its own, so one step matches with chance ¼.
                "UNWIND range(1, 2000) AS i MATCH p = (:C {n: 0})((x)-[r:S {w: toInteger(rand() * 2)}]->(y) WHERE rand() < 0.5){1}(:C {n: 1}) RETURN count(p)" to 350..650,
                "UNWIND range(1, 2000) AS i OPTIONAL MATCH p = (:C {n: 0})((x)-[:S]->(y) WHERE rand() < 0.5){2}(:C {n: 2}) RETURN count(p)" to 350..650,
                "UNWIND range(1, 2000) AS i RETURN sum(COUNT { MATCH (:C {n: 0})((x)-[:S]->(y) WHERE rand() < 0.5){2}(:C {n: 2}) })" to 350..650,
                // A WHERE that reads the row's own variable.
                "UNWIND range(1, 2000) AS i MATCH (a:C {n: 0}) MATCH p = (a)((x)-[:S]->(y) WHERE y.n > a.n AND rand() < 0.5){2}(b) RETURN count(p)" to 350..650,
            ).map { (cypher, band) -> Triple(cypher, band, store.rows(cypher, emptyMap()).single().toInt()) }
                .let { counts -> assertTrue(counts.all { (_, band, matched) -> matched in band }, counts.joinToString("\n") { (cypher, band, matched) -> "$cypher: $matched, band $band" }) }
        }
    }

    @Test
    fun `a pattern predicate in a quantified path pattern's WHERE that makes a value anew is made for each step and each row`() {
        val made = listOf(
            "UNWIND range(1, 2000) AS i MATCH p = (:C {n: 0})((x)-[r:S]->(y) WHERE (y)-[:S {w: toInteger(rand() * 2)}]->()){1}(b) RETURN count(p)" to 850..1150,
            "UNWIND range(1, 2000) AS i MATCH p = (:C {n: 0})((x)-[r:S]->(y) WHERE (y)-[:S {w: toInteger(rand() * 2)}]->()){2}(b) RETURN count(p)" to 350..650,
            "UNWIND range(1, 2000) AS i MATCH p = (:C {n: 0})((x)-[r:S]->(y) WHERE (y)-[:S*1..2 {w: toInteger(rand() * 2)}]->()){1}(b) RETURN count(p)" to 850..1150,
            "UNWIND range(1, 2000) AS i MATCH p = (:C {n: 0})((x)-[r:S]->(y) WHERE NOT (y)-[:S {w: toInteger(rand() * 2)}]->()){1}(b) RETURN count(p)" to 850..1150,
        )
        made.forEach { (cypher, _) ->
            assertEquals(refusal, assertFailsWith<CompilerException>(cypher) { OracleCypherCompiler("g").compile(cypher, emptyMap()) }.message)
            PostgresCypherCompiler("g").compile(cypher, emptyMap())
        }
        SqliteStore().use { store ->
            store.rows("CREATE (:C {n: 0})-[:S {w: 0}]->(:C {n: 1})-[:S {w: 0}]->(:C {n: 2})-[:S {w: 0}]->(:C {n: 3})", emptyMap())
            // Each step's end node has one relationship on, kept with chance one half for each step and each row: about 1,000 rows
            // for one step, 500 for two. Unseen inside the pattern, the value was made once for the statement: 0 or 2,000.
            made.map { (cypher, band) -> Triple(cypher, band, store.rows(cypher, emptyMap()).single().toInt()) }
                .let { counts -> assertTrue(counts.all { (_, band, matched) -> matched in band }, counts.joinToString("\n") { (cypher, band, matched) -> "$cypher: $matched, band $band" }) }
        }
    }

    @Test
    fun `queries yaml's step over the spec's graph`() {
        SqliteStore().use { store ->
            store.rows(
                "CREATE (k:Person {name: 'Keanu'}), (c:Person {name: 'Carrie'}), (l:Person {name: 'Laurence'}), (m:Movie {title: 'The Matrix'}), " +
                    "(r:Movie {title: 'The Matrix Reloaded'}), (j:Movie {title: 'Johnny Mnemonic'}), (k)-[:ACTED_IN {role: 'Neo'}]->(m), " +
                    "(k)-[:ACTED_IN {role: 'Neo'}]->(r), (k)-[:ACTED_IN {role: 'Johnny'}]->(j), (c)-[:ACTED_IN {role: 'Trinity'}]->(m), " +
                    "(c)-[:ACTED_IN {role: 'Trinity'}]->(r), (l)-[:ACTED_IN {role: 'Morpheus'}]->(m), (k)-[:KNOWS]->(c), (l)-[:KNOWS]->(k)",
                emptyMap(),
            )
            assertEquals(
                listOf("true"),
                store.rows(
                    "UNWIND range(1, 2000) AS i MATCH p = (:Person {name: 'Keanu'})((a)-[:ACTED_IN]-(b) WHERE rand() < 0.5){2}(:Person {name: 'Carrie'}) " +
                        "WITH count(p) AS n RETURN n >= 600 AND n <= 1400",
                    emptyMap(),
                ),
            )
        }
    }
}
