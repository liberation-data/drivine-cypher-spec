package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * A relationship the statement made gives its type to `type()` once the statement deleted it, as one it found does, however
 * it was carried to the `DELETE`, as Neo4j 2026.11 gives it (liberation-data/drivine-cypher-spec#899, where 2026.10 failed
 * it: drivine4j#970; writes.yaml's "A relationship the statement made, then deleted, read after"). Its properties and keys
 * still fail. Run on SQLite in memory, through the procedure a write compiles to.
 */
class DeletedMadeRelationshipTest {
    private val deleted = "A relationship the statement deleted"

    /** What [cypher] gives over a node `(:A)` and its relationship `[:K]` to itself, and how many relationships it left. */
    private fun run(cypher: String): Pair<String, String> = SqliteStore().use { store ->
        store.run("CREATE (a:A)-[:K]->(a)")
        store.run(cypher) to store.run("MATCH ()-[r]->() RETURN count(r)")
    }

    @Test
    fun `a made relationship carried or renamed by WITHs, grouped, kept distinct or returned by a CALL gives its type once deleted`() {
        for (cypher in listOf(
            "MATCH (a:A) CREATE (a)-[r:T]->(a) WITH r WITH r DELETE r RETURN type(r)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) WITH r AS x WITH x AS y DELETE y RETURN type(y)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) WITH r, count(*) AS c DELETE r RETURN type(r)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) WITH DISTINCT r DELETE r RETURN type(r)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) CALL (r) { WITH r RETURN r AS s } DELETE s RETURN type(s)",
            "MATCH (a:A) CALL (a) { CREATE (a)-[r:T]->(a) RETURN r } DELETE r RETURN type(r)",
            "MATCH (a:A) CALL (a) { CREATE (a)-[r:T]->(a) RETURN r } WITH r DELETE r RETURN type(r)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) WITH a, r CALL (a) { CREATE (:X) RETURN 1 AS one } DELETE r RETURN type(r)",
        )) assertEquals("[\"T\"] to [1]", run(cypher).let { (given, left) -> "$given to $left" }, cypher)
        // The first row's MERGE made it, the second's found it: both give its type.
        assertEquals(
            "[[1,\"M\"], [2,\"M\"]] to [1]",
            run("UNWIND [1, 2] AS i MATCH (a:A) MERGE (a)-[r:M]->(a) SET a.x = i WITH i, r DELETE r RETURN [i, type(r)]").let { (given, left) -> "$given to $left" },
        )
    }

    @Test
    fun `a found relationship carried through writes and a CALL keeps its type once deleted`() {
        for (cypher in listOf(
            "MATCH (a:A)-[r:K]->() SET a.x = 1 WITH a, r SET a.y = 2 WITH r DELETE r RETURN type(r)",
            "MATCH (a:A)-[r:K]->() SET a.x = 1 WITH a, r CREATE (a)-[q:T]->(a) WITH r, q DELETE q WITH r DELETE r RETURN type(r)",
            "MATCH (a:A)-[r:K]->() CALL (a) { CREATE (:X) RETURN 1 AS one } DELETE r RETURN type(r)",
            "MATCH (a:A)-[r:K]->() DELETE r WITH a, r CALL (a) { CREATE (:X) RETURN 1 AS one } RETURN type(r)",
            "MATCH (a:A) CALL (a) { MATCH (a)-[r]->() RETURN r } DELETE r RETURN type(r)",
        )) assertEquals("[\"K\"] to [0]", run(cypher).let { (given, left) -> "$given to $left" }, cypher)
        // Of an UNWIND's rows, one whose MERGE found it gives its type, and so does one whose MERGE made it.
        val merged = { kept: Int -> "MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:K {i: i}]->(a) WITH i, r WHERE i = $kept DELETE r RETURN [i, type(r)]" }
        val over = { cypher: String -> SqliteStore().use { store -> store.run("CREATE (a:A)-[:K {i: 1}]->(a)"); store.run(cypher) } }
        assertEquals("[[1,\"K\"]]", over(merged(1)))
        assertEquals("[[2,\"K\"]]", over(merged(2)))
    }

    @Test
    fun `a made relationship deleted then compared by WITH DISTINCT or a grouping runs where nothing reads it`() {
        // As Neo4j runs them: the rows compare the relationship, which fails nothing (drivine-cypher-spec#692). One a MERGE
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
        // Its type, read after the rows are compared, is its type, as Neo4j 2026.11 gives it (#899).
        for ((cypher, rows) in listOf(
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN type(r)" to "[\"T\"]",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH r, count(*) AS c RETURN type(r)" to "[\"T\"]",
            "MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN type(r)" to "[\"T\"]",
            "MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) DELETE r WITH r, count(*) AS c RETURN type(r)" to "[\"T\"]",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN type(r) AS t, count(*) AS c" to "[[\"T\",1]]",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN 1 AS o ORDER BY type(r)" to "[1]",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r WITH r WHERE type(r) = 'T' RETURN count(*)" to "[1]",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH r, count(*) AS c RETURN CASE WHEN type(r) = 'T' THEN 1 ELSE 2 END" to "[1]",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r CALL (r) { RETURN type(r) AS t } RETURN t" to "[\"T\"]",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r SET a.x = 1 WITH DISTINCT r RETURN type(r)" to "[\"T\"]",
        )) assertEquals("$rows to [1]", run(cypher).let { (given, left) -> "$given to $left" }, cypher)
        // Its properties still fail once read, after the rows are compared.
        for (cypher in listOf(
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN properties(r)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN keys(r)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN r.p",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH r, count(*) AS c RETURN r['p']",
            "MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN properties(r)",
        )) {
            val (given, left) = run(cypher)
            assertContains(given, deleted, message = cypher)
            assertEquals("[1]", left, cypher)
        }
        // Given whole, as a library's typed results tag it with its type, it is given with its type.
        for (cypher in listOf(
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN r",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH r, count(*) AS c RETURN r",
        )) {
            val given = SqliteStore().use { store -> store.run("CREATE (a:A)-[:K]->(a)"); store.run(cypher, typed = true) }
            assertFalse(given.startsWith("fails"), "$cypher: $given")
            assertContains(given, "\"T\"", message = cypher)
        }
        // One the statement found keeps its type, compared after the DELETE too (#427).
        assertEquals("[[\"K\",1]] to [0]", run("MATCH (a:A)-[r:K]->() DELETE r WITH r, count(*) AS c RETURN [type(r), c]").let { (given, left) -> "$given to $left" })
    }

    @Test
    fun `each store compiles a deleted made relationship compared by its rows, and its type read after, to no failure`() {
        // Nothing the rows compare fails (drivine-cypher-spec#692), nor does its type read after them (#899); its properties fail.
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
            assertFalse(compiler.compile("MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN type(r)").sql.contains(deleted), compiler::class.simpleName)
            assertContains(compiler.compile("MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN properties(r)").sql, deleted, message = compiler::class.simpleName)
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
    fun `no statement marks a relationship the statement made`() {
        // The mark Neo4j 2026.10's failure of its type took (drivine4j#970) is gone: a row holds a made relationship's type, as a
        // found one's, and nothing more, carried by a WITH, grouped, kept distinct or returned by a CALL (#899).
        for (cypher in listOf(
            "MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r",
            "MATCH (a:A) MERGE (a)-[r:T]->(a) WITH a, r DELETE r SET a.x = 1",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) WITH r, count(*) AS c DELETE r RETURN type(r)",
            "MATCH (a:A) CREATE (a)-[r:T]->(a) WITH DISTINCT r DELETE r RETURN type(r)",
            "MATCH (a:A) CALL (a) { CREATE (a)-[r:T]->(a) RETURN r } DELETE r RETURN type(r)",
            "MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN type(r)",
        )) {
            for (compiler in listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))) {
                val sql = compiler.compile(cypher).sql
                assertFalse(Regex("v\\d+m\\b|_made\\b").containsMatchIn(sql), "${compiler::class.simpleName}: $cypher")
            }
        }
    }
}
