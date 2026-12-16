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
    fun `a made relationship deleted then compared by WITH DISTINCT or a grouping runs where nothing reads it`() {
        // As Neo4j runs them: the rows compare the relationship, which reads nothing of it (drivine-cypher-spec#692). One a MERGE
        // made on a row and found on the next is one group of both rows, and one row kept distinct (#640).
        for ((cypher, rows) in listOf(
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN count(*)" to "[1]",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH r, count(*) AS c RETURN c" to "[1]",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH r RETURN count(*)" to "[1]",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN [r IS NULL, elementId(r) IS NULL]" to "[[false,false]]",
            // A write after the DELETE carries its type in the row, which reads nothing of it either.
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r SET a.x = 1 WITH DISTINCT r RETURN count(*)" to "[1]",
            // Numbered, ordered or grouped DISTINCTs, a count of distinct ones, and one made in a CALL, compare it too.
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r LIMIT 1 RETURN count(*)" to "[1]",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r, 1 AS o ORDER BY o RETURN count(*)" to "[1]",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r, count(*) AS c RETURN c" to "[1]",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r RETURN count(DISTINCT r)" to "[1]",
            "MATCH (a:A) CALL (a) { CREATE (a)-[r:T]->(a) DELETE r RETURN r } WITH DISTINCT r RETURN count(*)" to "[1]",
            "MATCH (a:A) CALL (a) { CREATE (a)-[r:T]->(a) RETURN r } DELETE r WITH r, count(*) AS c RETURN c" to "[1]",
            "MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) DELETE r WITH r, count(*) AS c RETURN c" to "[2]",
            "MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN count(*)" to "[1]",
        )) assertEquals("$rows to [1]", run(cypher).let { (given, left) -> "$given to $left" }, cypher)
        // Its type and its properties still fail once read, after the rows are compared.
        for (cypher in listOf(
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN type(r)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH r, count(*) AS c RETURN type(r)",
            "MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN type(r)",
            "MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) DELETE r WITH r, count(*) AS c RETURN type(r)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN properties(r)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN type(r) AS t, count(*) AS c",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN keys(r)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN r.p",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH r, count(*) AS c RETURN r['p']",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN 1 AS o ORDER BY type(r)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r WITH r WHERE type(r) = 'T' RETURN count(*)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH r, count(*) AS c RETURN CASE WHEN type(r) = 'T' THEN 1 ELSE 2 END",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r CALL (r) { RETURN type(r) AS t } RETURN t",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r SET a.x = 1 WITH DISTINCT r RETURN type(r)",
        )) {
            val (given, left) = run(cypher)
            assertContains(given, deleted, message = cypher)
            assertEquals("[1]", left, cypher)
        }
        // Given whole, as a library's typed results tag it with its type, it fails too.
        for (cypher in listOf(
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN r",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH r, count(*) AS c RETURN r",
        )) assertContains(SqliteStore().use { store -> store.run("CREATE (a:A)-[:K]->(a)"); store.run(cypher, typed = true) }, deleted, message = cypher)
        // One the statement found keeps its type, compared after the DELETE too (#427).
        assertEquals("[[\"K\",1]] to [0]", run("MATCH (a:A)-[r:K]->() DELETE r WITH r, count(*) AS c RETURN [type(r), c]").let { (given, left) -> "$given to $left" })
    }

    @Test
    fun `each store keeps the failure of a deleted made relationship's type out of the rows it compares`() {
        // The type is read where type() reads it, past the DISTINCT or the GROUP BY, not in their select list (drivine-cypher-spec#692).
        for (compiler in listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))) {
            for (cypher in listOf(
                "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN count(*)",
                "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH r, count(*) AS c RETURN c",
                "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r LIMIT 1 RETURN count(*)",
                "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r, 1 AS o ORDER BY o RETURN count(*)",
                "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r, count(*) AS c RETURN c",
                "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r RETURN count(DISTINCT r)",
                "MATCH (a:A) CALL (a) { CREATE (a)-[r:T]->(a) DELETE r RETURN r } WITH DISTINCT r RETURN count(*)",
                "MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN count(*)",
                "MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) DELETE r WITH r, count(*) AS c RETURN c",
            )) assertFalse(compiler.compile(cypher).sql.contains(deleted), "${compiler::class.simpleName}: $cypher")
            assertContains(compiler.compile("MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN type(r)").sql, deleted, message = compiler::class.simpleName)
        }
    }

    @Test
    fun `each store holds a made relationship's type in the row as JSON written`() {
        // As a typed JSON literal: Postgres can't take to_jsonb() of a literal whose type it doesn't know, and failed every
        // statement that made a relationship and deleted (drivine-cypher-spec#692).
        for (compiler in listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))) {
            for (cypher in listOf(
                "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN count(*)",
                "MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) DELETE r WITH r, count(*) AS c RETURN c",
                "MATCH (a:A) CREATE (a)-[r:T]->(b:B)-[s:U]->(a) DELETE r, s RETURN type(s)",
            )) {
                val sql = compiler.compile(cypher).sql
                if (compiler !is SqliteCypherCompiler) assertContains(sql, "'\"T\"'", message = "${compiler::class.simpleName}: $cypher")
                assertFalse(sql.contains("to_jsonb('"), "${compiler::class.simpleName}: $cypher")
            }
        }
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
