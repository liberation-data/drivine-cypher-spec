package org.drivine.cypher

import org.drivine.cypher.CompilerException
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqlCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A `DELETE` compiles to one statement for each table it deletes from, over all its rows at once, and not to a loop of a
 * statement for each row (#587): `MATCH (n) DETACH DELETE n` over 1.1M nodes ran 1.1M single-row deletes, 17 minutes on
 * Postgres. One that ends the statement and deletes from one table reads its ids from the match itself, so the match's
 * rows are not gathered into a list first.
 */
class SetBasedDeleteTest {

    private val compilers: List<SqlCypherCompiler> = listOf(OracleCypherCompiler("g"), PostgresCypherCompiler("g"), SqliteCypherCompiler("g"))

    /** The rows gathered into the procedure's list of them: the step that sets it, in PL/pgSQL and PL/SQL, or in SQLite's steps. */
    private val gathered = Regex("INTO cy_rows\\b|\"variable\":\"cy_rows\"")

    /** A loop over the rows, in PL/pgSQL and PL/SQL, or in SQLite's steps. */
    private val loop = Regex("FOR cy_record IN|\"op\":\"loop\"")

    /** How often [table]'s rows are deleted in [cypher] as compiled by [compiler], whether it loops over rows, and whether it gathers them. */
    private fun shape(compiler: SqlCypherCompiler, cypher: String, table: String): Triple<Int, Boolean, Boolean> {
        val sql = compiler.compile(cypher).sql
        return Triple(Regex("DELETE FROM $table\\b").findAll(sql).count(), loop.containsMatchIn(sql), gathered.containsMatchIn(sql))
    }

    @Test
    fun `a DETACH DELETE that ends the statement deletes the nodes its match reads in one statement, with no rows gathered`() {
        for (cypher in listOf("MATCH (n) DETACH DELETE n", "MATCH (n:X)-[:R]->() WHERE n.k > 1 DETACH DELETE n", "MATCH (n:X) WITH n ORDER BY n.k LIMIT 2 DETACH DELETE n")) {
            compilers.forEach { compiler ->
                val (deletes, loops, gathers) = shape(compiler, cypher, "g_node")
                val name = "${compiler::class.simpleName}: $cypher"
                assertEquals(1, deletes, name)
                assertFalse(loops, name)
                assertFalse(gathers, name)
            }
        }
    }

    @Test
    fun `a DELETE of relationships that ends the statement deletes them in one statement, with no rows gathered`() {
        for (cypher in listOf("MATCH ()-[r:R]->() DELETE r", "MATCH ()-[r:R]->() DETACH DELETE r")) {
            compilers.forEach { compiler ->
                val (deletes, loops, gathers) = shape(compiler, cypher, "g_edge")
                assertEquals(Triple(1, false, false), Triple(deletes, loops, gathers), "${compiler::class.simpleName}: $cypher")
            }
        }
    }

    @Test
    fun `a DELETE that ends the statement after a WITH that binds a value gathers the rows, and deletes them in one statement`() {
        compilers.forEach { compiler ->
            val (deletes, loops, gathers) = shape(compiler, "MATCH (n) WITH n, n.k AS k DETACH DELETE n", "g_node")
            assertEquals(Triple(1, false, true), Triple(deletes, loops, gathers), "${compiler::class.simpleName}")
        }
    }

    @Test
    fun `a DELETE of nodes without DETACH that ends the statement gathers its rows once, so its test for relationships reads the nodes it deletes`() {
        // Read from the match twice, a match that makes a value anew for each row would test some nodes and delete others.
        compilers.forEach { compiler ->
            val sql = compiler.compile("MATCH (n) WHERE randomUUID() < '8' DELETE n").sql
            val name = "${compiler::class.simpleName}"
            assertEquals(1, gathered.findAll(sql).count(), name)
            assertEquals(1, Regex("DELETE FROM g_node\\b").findAll(sql).count(), name)
            assertFalse(loop.containsMatchIn(sql), name)
        }
    }

    @Test
    fun `on Oracle a DELETE that reads its match reads the key with + 0, which Oracle does not unnest into a wrong answer`() {
        assertTrue(Regex("DELETE FROM g_node WHERE nid IN \\(SELECT (/\\*\\+ [^*]*\\*/ )?n\\d+\\.nid \\+ 0 AS id").containsMatchIn(OracleCypherCompiler("g").compile("MATCH (g:Gone) DETACH DELETE g").sql))
        assertTrue(Regex("DELETE FROM g_edge WHERE eid IN \\(SELECT (/\\*\\+ [^*]*\\*/ )?e\\d+\\.eid \\+ 0 AS id").containsMatchIn(OracleCypherCompiler("g").compile("MATCH ()-[r:R]->() DELETE r").sql))
        for (compiler in listOf(PostgresCypherCompiler("g"), SqliteCypherCompiler("g"))) {
            val sql = compiler.compile("MATCH (g:Gone) DETACH DELETE g").sql
            assertTrue(Regex("DELETE FROM g_node WHERE nid IN \\(SELECT n\\d+\\.nid AS id").containsMatchIn(sql), "${compiler::class.simpleName}: $sql")
        }
    }

    @Test
    fun `on Oracle a DELETE that reads its match tests labels by their text, in a LATERAL's query too, which the index over labels does not answer`() {
        // Planned with the index over labels, Oracle crashed the session (ORA-07445 in qjsnmvFindOpt) after rolled-back deletes of the label (#595).
        fun subquery(cypher: String) = OracleCypherCompiler("g").compile(cypher).sql.substringAfter(" WHERE ").substringAfter("IN (SELECT ")
        for (cypher in listOf(
            "MATCH (a:X) OPTIONAL MATCH (a)-[r:R]->(:X {k: 2}) DELETE r",
            "MATCH (a:X) OPTIONAL MATCH (a)-[:R]->(m:X {k: 3}) DETACH DELETE m",
            "MATCH (g:Gone:Also) DETACH DELETE g",
        )) {
            val read = subquery(cypher)
            assertFalse(Regex("JSON_EXISTS\\([\\w.]+\\.labels").containsMatchIn(read), "$cypher: $read")
            assertTrue(Regex("INSTR\\(',' \\|\\| LTRIM\\(RTRIM\\(JSON_SERIALIZE\\(n\\d+\\.labels\\)").containsMatchIn(read), "$cypher: $read")
        }
        assertEquals(2, Regex("JSON_SERIALIZE\\(n\\d+\\.labels\\)").findAll(subquery("MATCH (a:X) OPTIONAL MATCH (a)-[r:R]->(:X {k: 2}) DELETE r")).count())
        // A label that SQL and JSON quote, or with a space, a backslash before a line break, or past ASCII, is looked for as itself.
        for (label in listOf("it's \"x\\", "a \\\nb é")) {
            val read = subquery("MATCH (g:`$label`) DETACH DELETE g")
            val alias = Regex("JSON_SERIALIZE\\((n\\d+\\.labels)\\)").find(read)!!.groupValues[1]
            assertTrue(org.drivine.cypher.store.OracleSql.holdsLabel(alias, label) in read, read)
        }
        // A string of the statement's that reads as the test is a string still.
        val read = subquery("MATCH (g:Gone) WHERE g.s = \"JSON_EXISTS(n1.labels, '\$[*]?(@ == \\\"Y\\\")')\" DETACH DELETE g")
        assertEquals(1, Regex("JSON_EXISTS\\(n1\\.labels").findAll(read).count(), read)
        assertFalse(org.drivine.cypher.store.OracleSql.holdsLabel("n1.labels", "Y") in read, read)
        // A read that deletes nothing keeps the test the index answers.
        assertTrue("JSON_EXISTS(" in OracleCypherCompiler("g").compile("MATCH (g:Gone) RETURN g.k").sql)
    }

    @Test
    fun `a DELETE that ends the statement refuses what a DELETE over the rows refuses`() {
        compilers.forEach { compiler ->
            val name = "${compiler::class.simpleName}"
            assertEquals(
                "m is not defined: a variable is bound by a pattern, a WITH or an UNWIND before it is used.",
                assertFailsWith<CompilerException>(name) { compiler.compile("MATCH (n) DETACH DELETE m") }.message,
                name,
            )
            assertEquals(
                "A DELETE of anything but a variable is Cypher, and is not compiled to SQL yet.",
                assertFailsWith<CompilerException>(name) { compiler.compile("MATCH (n) DETACH DELETE n.x") }.message,
                name,
            )
        }
    }

    @Test
    fun `a DELETE with rows after it, or of nodes and relationships, deletes each table's in one statement over the rows, with no loop`() {
        for ((cypher, tables) in listOf(
            "MATCH (n) DETACH DELETE n RETURN count(*)" to listOf(0, 1),
            "MATCH (n) DELETE n" to listOf(0, 1),
            "MATCH (a)-[r]->(b) DELETE r, a" to listOf(1, 1),
            "MATCH (a)-[r]->(b) DETACH DELETE r, a, b" to listOf(1, 1),
            "MATCH (a)-[r]->(b) DETACH DELETE a DELETE r" to listOf(1, 1),
            "MATCH (n) WITH n, n.k AS k DETACH DELETE n RETURN sum(k)" to listOf(0, 1),
        )) {
            compilers.forEach { compiler ->
                val name = "${compiler::class.simpleName}: $cypher"
                assertEquals(tables, listOf("g_edge", "g_node").map { shape(compiler, cypher, it).first }, name)
                assertFalse(shape(compiler, cypher, "g_node").second, name)
            }
        }
    }

    @Test
    fun `a statement that deletes and reads on holds each relationship's type in its rows, by whatever name a WITH gives it`() {
        // drivine4j#427: type() of a relationship the statement deleted is read from its rows, as its row is gone. It is held by
        // the relationship, so one a WITH renames, or one returned typed, keeps it. A statement that reads nothing after its
        // DELETE holds none, which would only lengthen each row.
        val typeKey = Regex("""\bv\d+t\b""")
        compilers.forEach { compiler ->
            listOf(
                "MATCH ()-[r]->() DELETE r WITH r AS x RETURN type(x)",
                "MATCH ()-[r]->() DELETE r RETURN r",
                "MATCH ()-[r]->() DELETE r CREATE (:Log {t: type(r)})",
            ).forEach { cypher -> assertTrue(typeKey.containsMatchIn(compiler.compile(cypher).sql), "${compiler::class.simpleName}: $cypher") }
            listOf("MATCH (a)-[r]->() DELETE r SET a.x = 1", "MATCH (a)-[r]->() SET a.x = 1 RETURN type(r)").forEach { cypher ->
                assertFalse(typeKey.containsMatchIn(compiler.compile(cypher).sql), "${compiler::class.simpleName}: $cypher")
            }
        }
    }

    @Test
    fun `a read of a property or the labels of a node or a relationship the statement deleted fails, by each way it is read`() {
        // drivine4j#420: its row is gone, so each read gave null, where Neo4j fails it. One the statement didn't delete, or read
        // in a statement that deletes nothing before it, is read as before.
        val node = "A node the statement deleted has no properties or labels to read"
        val relationship = "A relationship the statement deleted has no properties to read"
        compilers.forEach { compiler ->
            listOf(
                "MATCH (n) DELETE n RETURN n.num" to node, "MATCH (n) DELETE n RETURN labels(n)" to node,
                "MATCH (n) DELETE n RETURN coalesce(n.num, 0)" to node, "MATCH (n) DELETE n WITH n AS m RETURN m.num" to node,
                "MATCH (n) DELETE n CREATE (:Log {num: n.num})" to node, "MATCH (n) DELETE n WITH n, 'num' AS k RETURN n[k]" to node,
                "MATCH ()-[r]->() DELETE r WITH r, 'num' AS k RETURN r[k]" to relationship,
                "MATCH ()-[r]->() DELETE r RETURN r.num" to relationship, "MATCH (a)-[r]->() DETACH DELETE a RETURN coalesce(r.num, 0)" to relationship,
            ).forEach { (cypher, failure) -> assertTrue(failure in compiler.compile(cypher).sql, "${compiler::class.simpleName}: $cypher") }
            listOf("MATCH (n) SET n.x = 1 RETURN n.num, labels(n)", "MATCH ()-[r]->() SET r.x = 1 RETURN r.num").forEach { cypher ->
                val sql = compiler.compile(cypher).sql
                assertFalse(node in sql || relationship in sql, "${compiler::class.simpleName}: $cypher")
            }
        }
    }

    @Test
    fun `type() of a relationship the statement made and deleted fails, where one it found keeps its type`() {
        // drivine4j#968: Neo4j fails type() of a relationship made in its transaction once it is deleted, where it gives the type of
        // one it found. The SQL stores gave null, or the type a WITH had held. The statement keeps the id of each relationship it
        // makes (cy_made), so one is known as made by its id however a row binds it. properties() and keys() of one deleted fail,
        // found or made, as Neo4j fails them, where they gave {} and [].
        val made = "A relationship the statement made and deleted has no type to read"
        val deleted = "A relationship the statement deleted has no properties to read"
        val madeKey = Regex("""\bcy_made\b""")
        compilers.forEach { compiler ->
            listOf(
                "MATCH (a) CREATE (a)-[r:N]->(a) DELETE r RETURN type(r)", "MATCH (a) CREATE (a)-[r:N]->(a) WITH r DELETE r RETURN type(r)",
                "MATCH (a) CREATE (a)-[r:N]->(a) WITH r AS x DELETE x WITH x AS y RETURN type(y)",
                "MATCH (a) CREATE (a)-[r:N]->(a) DELETE r SET a.t = type(r)", "MATCH (a) CREATE (a)-[r:N]->(a) DELETE r SET a.t = [type(r)]",
                "MATCH (a) MERGE (a)-[r:N]->(a) DELETE r RETURN type(r)", "MATCH (a) CREATE (a)-[r:N]->(a) DETACH DELETE a RETURN type(r)",
            ).forEach { cypher ->
                val sql = compiler.compile(cypher).sql
                assertTrue(made in sql && madeKey.containsMatchIn(sql), "${compiler::class.simpleName}: $cypher")
            }
            listOf(
                "MATCH ()-[r]->() DELETE r RETURN type(r)", "MATCH ()-[r]->() DELETE r RETURN properties(r)",
                "MATCH (a) CREATE (a)-[r:N]->(a) RETURN type(r)", "MATCH (a) CREATE (a)-[r:N]->(a) DELETE r RETURN count(r)",
            ).forEach { cypher ->
                assertFalse(made in compiler.compile(cypher).sql, "${compiler::class.simpleName}: $cypher")
            }
            // A statement that reads no type() keeps no ids: only type() reads them.
            listOf("MATCH (a) CREATE (a)-[r:N]->(a) DELETE r RETURN count(r)", "MATCH (a) MERGE (a)-[r:N]->(a) WITH DISTINCT r DELETE r RETURN count(*)").forEach { cypher ->
                assertFalse(madeKey.containsMatchIn(compiler.compile(cypher).sql), "${compiler::class.simpleName}: $cypher")
            }
            listOf(
                "MATCH ()-[r]->() DELETE r RETURN properties(r)", "MATCH ()-[r]->() DELETE r RETURN keys(r)",
                "MATCH (a) CREATE (a)-[r:N]->(a) DELETE r SET a.p = properties(r)", "MATCH (a) MERGE (a)-[r:N]->(a) DELETE r WITH r AS x RETURN keys(x)",
            ).forEach { cypher -> assertTrue(deleted in compiler.compile(cypher).sql, "${compiler::class.simpleName}: $cypher") }
            // A node's are {} and [], as in Neo4j, and a relationship's before it is deleted are read as before.
            listOf("MATCH (n) DETACH DELETE n RETURN properties(n), keys(n)", "MATCH ()-[r]->() RETURN properties(r), keys(r)").forEach { cypher ->
                assertFalse(deleted in compiler.compile(cypher).sql, "${compiler::class.simpleName}: $cypher")
            }
            // One a MATCH, a MERGE or an UNWIND binds after the statement makes one is told by its id: compiled, in a CALL or a
            // FOREACH too, and where a DETACH DELETE of a node deletes it.
            listOf(
                "MATCH (a) CREATE (a)-[r:N]->(a) WITH a MATCH (a)-[s:N]->(a) DELETE s RETURN type(s)",
                "MATCH (a) CREATE (a)-[r:N]->(a) WITH a MATCH (a)-[s]->() WITH a, s AS t DELETE t SET a.t = type(t)",
                "MATCH (a) CREATE (a)-[:N]->(a) MERGE (a)-[s:N]->(a) DELETE s RETURN type(s)",
                "MATCH (a) CREATE (a)-[:N]->(a) WITH a MATCH (a)-[s:N]->(a) DETACH DELETE a RETURN type(s)",
                "MATCH (a) CREATE (a)-[:N]->(a) WITH a CALL (a) { MATCH (a)-[s:N]->(a) DELETE s RETURN s } RETURN type(s)",
                "MATCH (a) CALL (a) { CREATE (a)-[:N]->(a) WITH a MATCH (a)-[s:N]->(a) RETURN s } DELETE s RETURN type(s)",
                "MATCH (a) CREATE (a)-[:N]->(a) WITH a MATCH (a)-[s:N]->(a) FOREACH (i IN [1] | DELETE s) RETURN type(s)",
            ).forEach { cypher -> compiler.compile(cypher) }
            // One an UNWIND binds after the statement makes one, read from a list, is null in Neo4j, where its id would fail it: refused.
            listOf(
                "MATCH (a) CREATE (a)-[r:N]->(a) WITH a, collect(r) AS rs UNWIND rs AS x DELETE x RETURN type(x)",
                "MATCH (a) CREATE (a)-[r:N]->(a) WITH a, collect(r) AS rs UNWIND rs AS x WITH x AS y DELETE y RETURN type(y)",
                "MATCH (a) CALL (a) { CREATE (a)-[r:N]->(a) RETURN r } WITH a, collect(r) AS rs UNWIND rs AS x DELETE x RETURN type(x)",
                // Deleted by a DETACH DELETE of its node, or by the name it was made by: read after, it may be one deleted.
                "MATCH (a) CREATE (a)-[r:N]->(a) WITH a, collect(r) AS rs UNWIND rs AS x DETACH DELETE a RETURN type(x)",
                "MATCH (a) CREATE (a)-[r:N]->(a) WITH a, r, collect(r) AS rs UNWIND rs AS x DELETE r RETURN type(x)",
                // An item of a list a WITH or a CALL's RETURN binds, renamed.
                "MATCH (a) CREATE (a)-[r:N]->(a) WITH a, collect(r) AS rs WITH a, rs[0] AS x DELETE x RETURN type(x)",
                "MATCH (a) CREATE (a)-[r:N]->(a) WITH a, collect(r) AS rs CALL (rs) { UNWIND rs AS x RETURN x AS y } DELETE y RETURN type(y)",
            ).forEach { cypher ->
                assertEquals(
                    "type() of a relationship read from a list after the statement makes one, and read after a DELETE, is Cypher, and is not compiled to SQL yet.",
                    assertFailsWith<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }.message, cypher,
                )
            }
            // A MERGE's row for a relationship it finds holds its type beside its id, so type() of one it finds and deletes is its
            // type, where it gave null: the rows its match reads were of ids alone.
            val found = compiler.compile("MATCH (a) MERGE (a)-[r:T]->(a) DELETE r RETURN type(r)").sql.lines().filter { "AS item" in it }
            assertTrue(found.any { Regex("""\bv\d+t\b""").containsMatchIn(it) }, "${compiler::class.simpleName}: $found")
            // One found before the statement makes any, or one that reads neither, is compiled; and a DETACH DELETE where no
            // pattern binds a relationship after the make.
            listOf(
                "MATCH ()-[r]->() MATCH (a) CREATE (a)-[s:N]->(a) DELETE r, s RETURN type(r)",
                "MATCH (a) CREATE (a)-[r:N]->(a) WITH a, r MATCH (b) DETACH DELETE a RETURN type(r)",
                "MATCH (a)-[r]->() MERGE (a)-[s:N]->(a) DELETE r RETURN type(r)",
                "MATCH (a) CREATE (a)-[r:N]->(a) WITH a MATCH (a)-[s:N]->(a) DELETE s RETURN count(s)",
                "MATCH (a) CREATE (a)-[r:N]->(a) WITH a MATCH (a)-[s:N]->(a) DELETE s RETURN properties(s)",
                // An UNWIND or an item after the make that binds no relationship.
                "MATCH (a) CREATE (a)-[r:N]->(a) WITH a, r UNWIND [1, 2] AS i DELETE r RETURN type(r), i",
                "MATCH (a) CREATE (a)-[r:N]->(a) WITH r, collect(a) AS ns WITH r, ns[0] AS n DETACH DELETE n RETURN type(r)",
            ).forEach { compiler.compile(it) }
        }
        // Whether a relationship was made is read only of one read after the DELETE, which alone type() may fail: a WITH before
        // it carries no test of the list.
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            val sql = compiler.compile("MATCH (a) CREATE (a)-[r:N]->(a) WITH a, r WHERE a.k = 1 SET a.x = 1 WITH a, r DELETE r RETURN type(r)").sql
            val tests = Regex("""EXISTS \(SELECT (/\*\+ NO_COALESCE_SQ \*/ )?1 FROM \w+\(cy_made""").findAll(sql).map { it.range.first }.toList()
            assertTrue(tests.isNotEmpty() && tests.all { it > sql.indexOf("DELETE FROM g_edge") }, "${compiler::class.simpleName}: $sql")
        }
    }

    @Test
    fun `a relationship the statement made is told by its id, through a CALL and on any row, as run on SQLite`() {
        // drivine4j#968: the rows a CALL that writes and returns gives held each variable's id alone, so type() of a relationship
        // deleted after it was no row at all, made or found. A relationship the statement made is told by its id, as Neo4j tells it.
        SqliteStore().use { store ->
            store.run("CREATE (:A)-[:F]->(:B)")
            assertEquals("[\"F\"]", store.run("MATCH (a:A)-[r:F]->() CALL (a) { SET a.z = 1 RETURN 1 AS one } DELETE r RETURN type(r)"))
            for (cypher in listOf(
                "MATCH (a:A) CREATE (a)-[r:N]->(a) WITH a, r CALL (a) { SET a.x = 1 RETURN 1 AS one } DELETE r RETURN type(r)",
                "MATCH (a:A) CALL (a) { CREATE (a)-[r:N]->(a) RETURN r } DELETE r RETURN type(r)",
            )) {
                assertTrue(store.run(cypher).startsWith("fails: ") && "has no type to read" in store.run(cypher), cypher)
            }
            assertEquals("[0]", store.run("MATCH ()-[r:N]->() RETURN count(r)"))
            store.run("MATCH (a:A) CREATE (a)-[:F]->(a)")
            // A MERGE finds on its second row what it made on its first: one relationship, kept once by DISTINCT and grouped once,
            // and made on either row, as in Neo4j. Neither statement reads type(); the last two do.
            assertEquals("[1]", store.run("MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) WITH DISTINCT r DELETE r RETURN count(*)"))
            assertEquals("[2]", store.run("MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) WITH r, count(*) AS c DELETE r RETURN c"))
            assertEquals("[\"F\"]", store.run("MATCH (a:A)-[f:F]->() UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) WITH DISTINCT r, f DELETE r RETURN type(f)"))
            assertTrue("has no type to read" in store.run("MATCH (a:A) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) WITH r, i WHERE i = 2 DELETE r RETURN type(r)"))
            // One read from a list by a FOREACH fails, as in Neo4j. One read by the name it was made under, after its item an UNWIND
            // binds is deleted, Neo4j fails too: refused, as the item is bound after the DELETE.
            assertTrue("has no type to read" in store.run("MATCH (a:A) CREATE (a)-[r:N]->(a) WITH a, r, [r] AS rs FOREACH (x IN rs | DELETE x SET a.t = type(x)) RETURN a.t"))
            assertTrue("is not compiled to SQL yet" in store.run("MATCH (a:A) CREATE (a)-[r:N]->(a) WITH a, r, collect(r) AS rs UNWIND rs AS x DELETE x RETURN type(r)"))
            // One a MATCH binds after the statement makes it is made, and one found before is not; in a CALL too.
            assertTrue("has no type to read" in store.run("MATCH (a:A) CREATE (a)-[:N]->(a) WITH a MATCH (a)-[s:N]->(a) DELETE s RETURN type(s)"))
            assertTrue("has no type to read" in store.run("MATCH (a:A) CREATE (a)-[:N]->(a) MERGE (a)-[s:N]->(a) DELETE s RETURN type(s)"))
            assertTrue("has no type to read" in store.run("MATCH (a:A) CALL (a) { CREATE (a)-[:N]->(a) WITH a MATCH (a)-[s:N]->(a) RETURN s } DELETE s RETURN type(s)"))
            assertEquals("[\"F\"]", store.run("MATCH (a:A)-[f:F]->() CREATE (a)-[s:N]->(a) WITH a, f, s MATCH (a)-[g:F]->() DELETE g, s RETURN type(g)"))
            assertEquals("[0]", store.run("MATCH ()-[r:N|T]->() RETURN count(r)"))
            // A statement that reads no type() keeps no ids, and declares no list of them.
            assertFalse("cy_made" in PostgresCypherCompiler("g").compile("MATCH (a:A) CREATE (a)-[r:N]->(a) DELETE r RETURN count(r)").sql)
        }
    }
}
