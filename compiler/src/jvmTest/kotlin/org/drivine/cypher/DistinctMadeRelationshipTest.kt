package org.drivine.cypher

import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * `WITH DISTINCT` keeps one row of a relationship a MERGE made on one row and found on another, once the statement deletes
 * it, as Neo4j does (drivine-cypher-spec#640). Run on SQLite in memory, through the procedure a write compiles to.
 */
class DistinctMadeRelationshipTest {
    private fun run(cypher: String): String = SqliteStore().use { store ->
        store.run("CREATE (:A)")
        store.run(cypher)
    }

    @Test
    fun `a relationship a MERGE made then found is one row after WITH DISTINCT and a DELETE`() {
        val merged = "MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a)"
        for ((tail, expected) in listOf(
            "WITH DISTINCT r DELETE r RETURN count(*)" to "[1]",
            "WITH DISTINCT r DELETE r RETURN sum(1)" to "[1]",
            "WITH DISTINCT r DELETE r RETURN collect(1)" to "[[1]]",
            "WITH DISTINCT r DELETE r RETURN 1 AS x SKIP 1" to "[]",
            "WITH DISTINCT r, 0 AS o DELETE r RETURN o ORDER BY o" to "[0]",
            "WITH DISTINCT a, r DELETE r RETURN count(*)" to "[1]",
            "DELETE r RETURN count(*)" to "[2]",
            // Grouped, the relationship is one group of both rows, whose mark is aggregated and no key.
            "WITH r, count(*) AS c DELETE r RETURN c" to "[2]",
            "WITH r, count(*) AS c DELETE r RETURN count(*)" to "[1]",
        )) {
            val cypher = "$merged $tail"
            assertEquals(expected, run(cypher), "$cypher\n${SqliteCypherCompiler("g").compile(cypher).sql}")
        }
    }

    @Test
    fun `a relationship a MERGE made then found still fails type() once deleted, kept distinct or grouped`() {
        for (tail in listOf("WITH DISTINCT r DELETE r RETURN type(r)", "WITH r, count(*) AS c DELETE r RETURN type(r)")) {
            assertContains(run("MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) $tail"), "A relationship the statement deleted", message = tail)
        }
    }

    @Test
    fun `a relationship found before the statement, kept distinct, still gives its type once deleted`() {
        val found = SqliteStore().use { store ->
            store.run("CREATE (a:A)-[:T]->(a)")
            store.run("MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) WITH DISTINCT r DELETE r RETURN type(r)")
        }
        assertEquals("[\"T\"]", found)
    }
}
