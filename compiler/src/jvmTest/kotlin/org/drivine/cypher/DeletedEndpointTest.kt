package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * startNode() and endNode() of a relationship the statement deleted: a node with no identity, as Neo4j gives it
 * (drivine-cypher-spec#765). The answers are Neo4j's, measured.
 */
class DeletedEndpointTest {
    /** What [cypher] gives over `(:A {k: 'a'})-[:K]->(:A {k: 'b'})`, and the nodes it left. */
    private fun run(cypher: String): String = SqliteStore().use { store ->
        store.run("CREATE (:A {k: 'a'})-[:K]->(:A {k: 'b'})")
        "${store.run(cypher)} leaving ${store.run("MATCH (n) RETURN n.k ORDER BY n.k")}"
    }

    @Test
    fun `the endpoints of a relationship the statement made, then deleted, are a node with no identity`() {
        for ((cypher, rows) in listOf(
            "MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r RETURN startNode(r)" to "[{}]",
            "MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r RETURN [startNode(r) IS NULL, endNode(r) IS NULL]" to "[[false,false]]",
            "MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r RETURN [id(startNode(r)), elementId(endNode(r)), labels(startNode(r)), keys(endNode(r)), properties(startNode(r)), startNode(r).k]" to "[[-1,-1,[],[],{},null]]",
            "MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r RETURN [startNode(r) = a, startNode(r) = startNode(r), startNode(r) = endNode(r)]" to "[[false,true,true]]",
            "MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r WITH startNode(r) AS s MATCH (s)-[:K]->(b) RETURN b.k" to "[]",
            "MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r WITH DISTINCT r RETURN id(startNode(r))" to "[-1]",
            "MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r WITH r, count(*) AS c RETURN [id(endNode(r)), c]" to "[[-1,1]]",
            "MATCH (a:A {k: 'a'}) UNWIND [1, 2] AS i MERGE (a)-[r:T]->(a) DELETE r RETURN [i, id(startNode(r))]" to "[[1,-1], [2,-1]]",
            "MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r RETURN count(DISTINCT startNode(r))" to "[1]",
            // After a write the row's nodes are read again by their ids, and it is still a node with no identity, as on Neo4j.
            "MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r WITH a, startNode(r) AS s SET s.k = 'x' RETURN [s IS NULL, id(s), labels(s), keys(s), properties(s), s.k, s = a]" to "[[false,-1,[],[],{},null,false]]",
            "MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r WITH startNode(r) AS s SET s += {k: 'y'} RETURN properties(s)" to "[{}]",
            "MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r WITH startNode(r) AS s REMOVE s.k RETURN s.k" to "[null]",
            // Past a second write, in a CALL { … } that writes, and unwound after the write.
            "MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r WITH startNode(r) AS s SET s.k = 'x' WITH s SET s.j = 1 RETURN [id(s), labels(s), s.k]" to "[[-1,[],null]]",
            "MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r WITH startNode(r) AS s CALL { WITH s SET s.k = 'z' } RETURN [id(s), labels(s), s.k]" to "[[-1,[],null]]",
            "MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r WITH startNode(r) AS s SET s.k = 'x' WITH s UNWIND [1, 2] AS i RETURN [i, id(s)]" to "[[1,-1], [2,-1]]",
            // Carried by a WITH, the node is read from the row by its id, -1, which names no node.
            "MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r WITH startNode(r) AS s, a RETURN [s IS NULL, id(s), labels(s), properties(s), s.k, s = a]" to "[[false,-1,[],{},null,false]]",
            "MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r WITH startNode(r) AS s SET s.k = 'x' RETURN s" to "[{}]",
            "MATCH ()-[r:K]->() CALL { WITH r DELETE r } RETURN [id(startNode(r)), endNode(r).k]" to "[[-1,null]]",
        )) assertEquals("$rows leaving [\"a\", \"b\"]", run(cypher), cypher)
        assertEquals(
            "[[-1,[],{},null]] leaving [\"a\", \"b\", null]",
            run("MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r WITH a, startNode(r) AS s CREATE (:B) RETURN [id(s), labels(s), properties(s), s.k]"),
        )
    }

    @Test
    fun `a label set on a deleted relationship's endpoint sets nothing, where Neo4j fails`() {
        SqliteStore().use { store ->
            store.run("CREATE (:A {k: 'a'})-[:K]->(:A {k: 'b'})")
            assertEquals("[[]]", store.run("MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r WITH startNode(r) AS s SET s:L RETURN labels(s)"))
            assertEquals("[0]", store.run("MATCH (n:L) RETURN count(n)"))
        }
    }

    @Test
    fun `the endpoints of a relationship the statement found, then deleted, are a node with no identity, its node deleted too or not`() {
        assertEquals("[[null,null,-1,-1]] leaving [\"a\", \"b\"]", run("MATCH (:A {k: 'a'})-[r:K]->() DELETE r RETURN [startNode(r).k, endNode(r).k, id(startNode(r)), id(endNode(r))]"))
        assertEquals("[[-1,[]]] leaving [\"b\"]", run("MATCH (a:A {k: 'a'})-[r:K]->() DELETE r, a RETURN [id(startNode(r)), labels(startNode(r))]"))
        // A DETACH DELETE of an endpoint takes the relationship with it.
        assertEquals("[[null,null,-1]] leaving [\"a\"]", run("MATCH (a:A {k: 'a'})-[r:K]->(b) DETACH DELETE b RETURN [startNode(r).k, endNode(r).k, id(endNode(r))]"))
        assertEquals("[null] leaving [\"b\"]", run("MATCH (a:A {k: 'a'})-[r:K]->() DETACH DELETE a RETURN endNode(r).k"))
    }

    @Test
    fun `the endpoints of a relationship not deleted are its nodes, and of a null relationship null`() {
        assertEquals("[[\"a\",\"b\",true]] leaving [\"a\", \"b\"]", run("MATCH (a:A {k: 'a'})-[r:K]->() RETURN [startNode(r).k, endNode(r).k, startNode(r) = a]"))
        assertEquals("[null] leaving [\"a\", \"b\"]", run("OPTIONAL MATCH ()-[r:Nope]->() RETURN startNode(r)"))
        // A statement that deletes, of a null relationship: its endpoint is null, not a node with no identity.
        assertEquals("[null] leaving [\"b\"]", run("MATCH (a:A {k: 'a'}) DETACH DELETE a WITH 1 AS x OPTIONAL MATCH ()-[r:Nope]->() RETURN endNode(r)"))
    }

    @Test
    fun `read through a list, a deleted relationship's endpoint is still null`() {
        // Neo4j gives the node with no identity here too: a list holds a node by its id, and this one has none (see the README).
        assertEquals("[[null]] leaving [\"a\", \"b\"]", run("MATCH (:A {k: 'a'})-[r:K]->() DELETE r RETURN [startNode(r)]"))
    }

    @Test
    fun `each store reads a deleted relationship's endpoint as a node of id -1`() {
        for (compiler in listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))) {
            val sql = compiler.compile("MATCH (a:A {k: 'a'}) CREATE (a)-[r:T]->(a) DELETE r RETURN id(startNode(r))").sql
            assertContains(sql, "THEN -1 ELSE", message = compiler::class.simpleName)
        }
    }

    @Test
    fun `the test store keeps a row of one null, and takes a node's relationships with it, as each library's SQLite does`() {
        SqliteStore().use { store ->
            assertEquals("[null]", store.run("CREATE (a:Z) WITH a OPTIONAL MATCH (x:Nope) RETURN x.k"))
            assertEquals("[1, null, 2]", store.run("UNWIND [1, null, 2] AS i CREATE (:Z {i: i}) RETURN i"))
            store.run("CREATE (:Y)-[:K]->(:Y)")
            store.run("MATCH (a:Y)-[:K]->() DETACH DELETE a")
            assertEquals("[0]", store.run("MATCH ()-[r:K]->() RETURN count(r)"))
        }
    }
}
