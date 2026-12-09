package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * A relationship the statement made fails `type()` once the statement deleted it, as Neo4j fails it, however it was carried
 * to the `DELETE`; one it found still gives its type (drivine4j#970, writes.yaml's "A relationship the statement made, then
 * deleted, read after"). Run on SQLite in memory, through the procedure a write compiles to.
 */
class DeletedMadeRelationshipTest {
    private val deleted = "A relationship the statement deleted"

    /** What [cypher] gives over a node `(:A)` and its relationship `[:K]` to itself, and how many relationships it left. */
    private fun run(cypher: String): Pair<String, String> = SqliteStore().use { store ->
        store.run("CREATE (a:A)-[:K]->(a)")
        store.run(cypher) to store.run("MATCH ()-[r]->() RETURN count(r)")
    }

    @Test
    fun `a made relationship carried or renamed by WITHs, grouped, kept distinct or returned by a CALL fails type() once deleted`() {
        for (cypher in listOf(
            "MATCH (a:A) CREATE (a)-[r:T]->(a) WITH r WITH r DELETE r RETURN type(r)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) WITH r AS x WITH x AS y DELETE y RETURN type(y)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) WITH r, count(*) AS c DELETE r RETURN type(r)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) WITH DISTINCT r DELETE r RETURN type(r)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) CALL (r) { WITH r RETURN r AS s } DELETE s RETURN type(s)",
            "MATCH (a:A) CALL (a) { CREATE (a)-[r:T]->(a) RETURN r } DELETE r RETURN type(r)",
            "MATCH (a:A) CALL (a) { CREATE (a)-[r:T]->(a) RETURN r } WITH r DELETE r RETURN type(r)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) WITH a, r CALL (a) { CREATE (:X) RETURN 1 AS one } DELETE r RETURN type(r)",
            // The first row's MERGE made it, the second's found it: the first fails.
            "UNWIND [1, 2] AS i MATCH (a:A) MERGE (a)-[r:M]->(a) SET a.x = i WITH i, r DELETE r RETURN [i, type(r)]",
        )) {
            val (given, left) = run(cypher)
            assertContains(given, deleted, message = cypher)
            assertEquals("[1]", left, cypher)
        }
    }

    @Test
    fun `a found relationship carried through writes and a CALL keeps its type once deleted`() {
        // A row a write carries on holds JSON's null for one the statement didn't make, which is no mark.
        for (cypher in listOf(
            "MATCH (a:A)-[r:K]->() SET a.x = 1 WITH a, r SET a.y = 2 WITH r DELETE r RETURN type(r)",
            "MATCH (a:A)-[r:K]->() SET a.x = 1 WITH a, r CREATE (a)-[q:T]->(a) WITH r, q DELETE q WITH r DELETE r RETURN type(r)",
            "MATCH (a:A)-[r:K]->() CALL (a) { CREATE (:X) RETURN 1 AS one } DELETE r RETURN type(r)",
            "MATCH (a:A)-[r:K]->() DELETE r WITH a, r CALL (a) { CREATE (:X) RETURN 1 AS one } RETURN type(r)",
            "MATCH (a:A) CALL (a) { MATCH (a)-[r]->() RETURN r } DELETE r RETURN type(r)",
        )) assertEquals("[\"K\"] to [0]", run(cypher).let { (given, left) -> "$given to $left" }, cypher)
        // Of an UNWIND's rows, one whose MERGE found it gives its type, one whose MERGE made it fails.
        val merged = { kept: Int -> "MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:K {i: i}]->(a) WITH i, r WHERE i = $kept DELETE r RETURN [i, type(r)]" }
        val over = { cypher: String -> SqliteStore().use { store -> store.run("CREATE (a:A)-[:K {i: 1}]->(a)"); store.run(cypher) } }
        assertEquals("[[1,\"K\"]]", over(merged(1)))
        assertContains(over(merged(2)), deleted)
    }

    @Test
    fun `a statement that deletes and holds no types marks nothing`() {
        for (cypher in listOf("MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r", "MATCH (a:A) MERGE (a)-[r:T]->(a) WITH a, r DELETE r SET a.x = 1")) {
            for (compiler in listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))) {
                val sql = compiler.compile(cypher).sql
                assertFalse(Regex("v\\d+m\\b|_made\\b").containsMatchIn(sql), "${compiler::class.simpleName}: $cypher")
            }
        }
    }

    @Test
    fun `each store compiles a made relationship carried by a grouping WITH to a DELETE`() {
        for (compiler in listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))) {
            for (cypher in listOf(
                "MATCH (a:A) CREATE (a)-[r:T]->(a) WITH r, count(*) AS c DELETE r RETURN type(r)",
                "MATCH (a:A) CREATE (a)-[r:T]->(a) WITH DISTINCT r DELETE r RETURN type(r)",
                "MATCH (a:A) CALL (a) { CREATE (a)-[r:T]->(a) RETURN r } DELETE r RETURN type(r)",
            )) assertContains(compiler.compile(cypher).sql, "_made", message = "${compiler::class.simpleName}: $cypher")
        }
    }
}
