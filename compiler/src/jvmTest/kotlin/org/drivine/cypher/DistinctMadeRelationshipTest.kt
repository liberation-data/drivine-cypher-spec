package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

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
            // Kept in the order its rows come in, numbered: by its own LIMIT, or an order before it.
            "WITH DISTINCT r LIMIT 10 DELETE r RETURN count(*)" to "[1]",
            "WITH r, i ORDER BY i WITH DISTINCT r DELETE r RETURN count(*)" to "[1]",
            // Beside an item that may be a number, kept distinct by value, numbered or not.
            "WITH DISTINCT r, i * 0.0 AS z DELETE r RETURN z" to "[0.0]",
            "WITH r, i ORDER BY i WITH DISTINCT r, i - i AS z LIMIT 3 DELETE r RETURN count(*)" to "[1]",
            // In a CALL { … }'s query.
            "CALL (a) { UNWIND [1, 2] AS j MERGE (a)-[q:U]->(a) WITH DISTINCT q RETURN q } DELETE q RETURN count(*)" to "[2]",
            "DELETE r RETURN count(*)" to "[2]",
            // Grouped, the relationship is one group of both rows.
            "WITH r, count(*) AS c DELETE r RETURN c" to "[2]",
            "WITH r, count(*) AS c DELETE r RETURN count(*)" to "[1]",
            "WITH DISTINCT r, count(*) AS c DELETE r RETURN c" to "[2]",
        )) {
            val cypher = "$merged $tail"
            assertEquals(expected, run(cypher), "$cypher\n${SqliteCypherCompiler("g").compile(cypher).sql}")
        }
    }

    @Test
    fun `a relationship a MERGE made then found gives its type once deleted, kept distinct or grouped, and fails its properties`() {
        // As Neo4j 2026.11 gives it, where 2026.10 failed its type (liberation-data/drivine-cypher-spec#899).
        for (tail in listOf("WITH DISTINCT r DELETE r RETURN type(r)", "WITH r, count(*) AS c DELETE r RETURN type(r)")) {
            assertEquals("[\"T\"]", run("MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) $tail"), tail)
        }
        for (tail in listOf("WITH DISTINCT r DELETE r RETURN properties(r)", "WITH r, count(*) AS c DELETE r RETURN keys(r)")) {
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

    @Test
    fun `where rows are grouped or kept distinct they are compared by the relationship's columns alone, on each store`() {
        // No mark that the statement made it, aggregated or worked out over a window (#640's, gone with #899): its rows are one
        // relationship, held alike whichever row made it.
        val merged = "MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a)"
        for (compiler in listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))) {
            for (tail in listOf(
                "WITH r, count(*) AS c DELETE r RETURN c", "WITH DISTINCT r, count(*) AS c DELETE r RETURN c",
                "WITH DISTINCT r DELETE r RETURN count(*)", "WITH DISTINCT r LIMIT 10 DELETE r RETURN count(*)", "WITH DISTINCT r, i * 0.0 AS z DELETE r RETURN z",
            )) {
                val sql = compiler.compile("$merged $tail").sql
                assertFalse(Regex("""_made\b|\bv\d+m\b""").containsMatchIn(sql), "$tail\n$sql")
                assertFalse(sql.contains(") OVER (PARTITION BY"), "$tail\n$sql")
            }
        }
    }
}
