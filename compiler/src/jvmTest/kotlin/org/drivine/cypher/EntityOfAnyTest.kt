package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * labels() and type() of null and of a value of any kind, and a property of a variable in parentheses written, as Neo4j
 * gives them (drivine-cypher-spec#772). The answers are Neo4j's, measured.
 */
class EntityOfAnyTest {
    /** What [cypher] gives over `(:P {k: 'a'})-[:K]->(:P {k: 'b'})`. */
    private fun run(cypher: String): String = SqliteStore().use { store ->
        store.run("CREATE (:P {k: 'a'})-[:K]->(:P {k: 'b'})")
        store.run(cypher)
    }

    @Test
    fun `labels() and type() of null are null`() {
        assertEquals("[[null,null]]", run("OPTIONAL MATCH (n:Nope) RETURN [labels(n), labels(null)]"))
        assertEquals("[[null,null]]", run("MATCH (a:P {k: 'a'}) OPTIONAL MATCH (a)-[r:NOT_THERE]->() RETURN [type(r), type(null)]"))
    }

    @Test
    fun `labels() and type() of an item of a list of any kind read the row's node or relationship`() {
        assertEquals("[[\"P\"]]", run("MATCH (a:P {k: 'a'}) WITH [a, 1] AS list RETURN labels(list[0])"))
        assertEquals("[\"K\"]", run("MATCH (a:P {k: 'a'})-[r]->() WITH [r, 1] AS list RETURN type(list[0])"))
        assertEquals("[null]", run("MATCH (a:P {k: 'a'}) WITH [a, null] AS list RETURN labels(list[1])"))
        assertEquals("[1]", run("MATCH (a:P {k: 'a'}) WITH [a, 1] AS list WHERE size(labels(list[0])) > 0 RETURN 1"))
    }

    @Test
    fun `labels() and type() of an item of any other kind fail the statement, which only reads, as Neo4j fails it`() {
        for ((cypher, message) in listOf(
            "MATCH (a:P {k: 'a'}) WITH [a, 1] AS list RETURN labels(list[1])" to "labels() takes a node, as in Neo4j, not a number",
            "MATCH (a:P {k: 'a'})-[r]->() WITH [r, 1] AS list RETURN type(list[1])" to "type() takes a relationship, as in Neo4j, not a number",
            "MATCH (a:P {k: 'a'})-[r]->() WITH [r, a] AS list RETURN labels(list[0])" to "labels() takes a node, as in Neo4j, not a relationship",
            "MATCH (a:P {k: 'a'})-[r]->() WITH [r, a] AS list RETURN type(list[1])" to "type() takes a relationship, as in Neo4j, not a node",
            "MATCH (a:P {k: 'a'}) WITH [a, 'x'] AS list RETURN labels(list[1])" to "labels() takes a node, as in Neo4j, not a text",
        )) assertContains(run(cypher), message, message = cypher)
    }

    @Test
    fun `labels() and type() of a kind known as the statement compiles are refused, as Neo4j refuses them when it plans the statement`() {
        assertEquals("fails: labels() takes a node.", run("RETURN labels(1)"))
        assertEquals("fails: type() takes a relationship.", run("RETURN type(1)"))
        assertEquals("fails: type() takes a relationship.", run("MATCH (a:P {k: 'a'}) RETURN type(a)"))
        assertEquals("fails: labels() takes a node.", run("MATCH (a:P {k: 'a'}) RETURN labels(a.k)"))
        // A list or a map written is of a kind known too, though it holds a node or a relationship: refused over no rows, where it
        // failed only as a row read it, and gave no rows.
        assertEquals("fails: labels() takes a node.", run("MATCH (a:P) WHERE false RETURN labels([a, 1])"))
        assertEquals("fails: labels() takes a node.", run("MATCH (a:P) WITH {k: a} AS m WHERE false RETURN labels(m)"))
        assertEquals("fails: type() takes a relationship.", run("MATCH ()-[r]->() WHERE false RETURN type({x: r})"))
        // So is a list the statement makes otherwise: a slice, collect(), an item of a list of lists.
        assertEquals("fails: labels() takes a node.", run("MATCH (a:P) WHERE false RETURN labels([a, 1][0..1])"))
        assertEquals("fails: labels() takes a node.", run("MATCH (a:P) WHERE false WITH a, collect([a, 1]) AS l RETURN labels(l)"))
        assertEquals("fails: labels() takes a node.", run("MATCH (a:P) WHERE false RETURN labels([[a, 1], [a]][0])"))
        assertEquals("fails: type() takes a relationship.", run("MATCH ()-[r]->() WHERE false WITH r, collect([r, 1]) AS l RETURN type(head(l))"))
        // So is any value whose type, as Neo4j plans it, rules a node out: a list in an entry of a map written, a CASE of a list
        // and an integer ("Integer or List<T>"), head() of a list of lists. Each answered, or failed only as a row read it.
        assertEquals("fails: labels() takes a node.", run("MATCH (a:P) WHERE false RETURN labels({k: [a, 1]}.k)"))
        assertEquals("fails: labels() takes a node.", run("MATCH (a:P) WHERE false RETURN labels(CASE WHEN true THEN [a, 1] ELSE 1 END)"))
        assertEquals("fails: labels() takes a node.", run("MATCH (a:P) WHERE false RETURN labels(head(collect([a, 1])))"))
        assertEquals("fails: labels() takes a node.", run("MATCH (a:P) WHERE false RETURN labels(collect([a, 1]))"))
        assertEquals("fails: type() takes a relationship.", run("MATCH ()-[r]->() WHERE false RETURN type({k: {x: r}}.k)"))
        // So is a map projection, a + of a list, reverse() of one, and such a value a WITH binds: Neo4j keeps its type there.
        for (cypher in listOf(
            "MATCH (a:P) WHERE false RETURN labels(a {x: a})",
            "MATCH (a:P) WHERE false RETURN labels(CASE WHEN true THEN a {x: a} ELSE 1 END)",
            "MATCH (a:P) WHERE false RETURN labels([a] + [1])",
            "MATCH (a:P) WHERE false RETURN labels(reverse([a, 1]))",
            "MATCH (a:P) WHERE false WITH a {x: a} AS m RETURN labels(m)",
            "MATCH (a:P) WHERE false WITH CASE WHEN true THEN [a, 1] ELSE 1 END AS v RETURN labels(v)",
            "MATCH (a:P {k: 'a'}) WITH CASE WHEN true THEN [a, 1] ELSE 1 END AS v RETURN labels(v)",
        )) assertEquals("fails: labels() takes a node.", run(cypher), cypher)
        assertEquals("fails: type() takes a relationship.", run("MATCH ()-[r]->() WHERE false WITH r {x: r} AS m RETURN type(m)"))
    }

    @Test
    fun `labels() and type() of a value Neo4j may type as a node read the row, as Neo4j reads it`() {
        for (cypher in listOf(
            "MATCH (a:P {k: 'a'}) RETURN labels([a, 1][0])",
            "MATCH (a:P {k: 'a'}) RETURN labels(CASE WHEN true THEN a ELSE 1 END)",
            "MATCH (a:P {k: 'a'}) RETURN labels({k: a}.k)",
            "MATCH (a:P {k: 'a'}) WITH {k: a} AS m RETURN labels(m.k)",
            "MATCH (a:P {k: 'a'}) RETURN labels(head([a, 1]))",
            "MATCH (a:P {k: 'a'}) RETURN labels(last([1, a]))",
            "MATCH (a:P {k: 'a'}) RETURN labels([a, 1][0..1][0])",
            "MATCH (a:P {k: 'a'}) WITH collect([a, 1]) AS ls RETURN labels(ls[0][0])",
            "MATCH (a:P {k: 'a'}) CALL { WITH a RETURN [a, 1] AS l } RETURN labels(l[0])",
            "MATCH (a:P {k: 'a'}) WITH collect(a) AS l RETURN labels(l[0])",
            "MATCH (a:P {k: 'a'}), (b:P {k: 'b'}) RETURN labels([a, b][0])",
            "MATCH (a:P {k: 'a'}) RETURN labels(CASE a WHEN a THEN a ELSE 1 END)",
            // A node bound otherwise than by a pattern is read as before: the planned type is a node's.
            "MATCH (a:P {k: 'a'}) WITH collect(a) AS l UNWIND l AS x RETURN labels(x)",
            "MATCH (a:P {k: 'a'}) CALL (a) { RETURN a AS c } RETURN labels(c)",
            "MATCH (a:P {k: 'a'}) WITH CASE WHEN true THEN a END AS x RETURN labels(x)",
            "MATCH (a:P {k: 'a'}) RETURN [x IN [a] | labels(x)][0]",
            "MATCH (a:P {k: 'a'}) ((x)-[:K]->(y))+ (b) RETURN labels(x[0])",
        )) assertEquals("[[\"P\"]]", run(cypher), cypher)
        assertEquals("[\"K\"]", run("MATCH (a:P {k: 'a'})-[r]->() RETURN type(CASE WHEN true THEN r ELSE a END)"))
        assertContains(run("MATCH (a:P {k: 'a'}) RETURN labels([[a], 1][0])"), "labels() takes a node, as in Neo4j, not a list")
        assertEquals("[]", run("MATCH (a:P {k: 'a'}) RETURN labels([a, 1][1]) LIMIT 0"))
    }

    @Test
    fun `each store reads a node's labels and a relationship's type by the id an item of any kind holds`() {
        for (compiler in listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))) {
            assertContains(compiler.compile("MATCH (a:P) WITH [a, 1] AS list RETURN labels(list[0])").sql, "labels() takes a node, as in Neo4j, not a", message = compiler::class.simpleName)
            assertContains(compiler.compile("MATCH ()-[r]->() WITH [r, 1] AS list RETURN type(list[0])").sql, "type() takes a relationship, as in Neo4j, not a", message = compiler::class.simpleName)
        }
        // The failure is JSON, as the labels and the type beside it in the CASE are: a whole number there fails the statement on
        // Postgres ("CASE types jsonb and integer cannot be matched") and on Oracle (ORA-00932) before any row.
        for ((compiler, failure) in listOf(PostgresCypherCompiler("g") to "ELSE to_jsonb(CAST(concat('", OracleCypherCompiler("g") to "ELSE JSON_SCALAR(TO_NUMBER('")) {
            assertContains(compiler.compile("MATCH (a:P) WITH [a, 1] AS list RETURN labels(list[0])").sql, "${failure}labels() takes a node", message = compiler::class.simpleName)
            assertContains(compiler.compile("MATCH ()-[r]->() WITH [r, 1] AS list RETURN type(list[0])").sql, "${failure}type() takes a relationship", message = compiler::class.simpleName)
        }
    }

    @Test
    fun `labels() and type() of an item unwound are read as the row has it, and of one carried past a write are refused`() {
        // An item unwound of a list that keeps each node's identity keeps it, read as the row has it, as Neo4j reads it: the node's
        // labels, and a failure for a number (liberation-data/drivine-cypher-spec#931).
        assertEquals("fails: [SQLITE_ERROR] SQL error or missing database (labels() takes a node, as in Neo4j, not a number)", run("MATCH (a:P {k: 'a'}) UNWIND [a, 1] AS x RETURN labels(x)"))
        assertEquals("[[\"P\"]]", run("MATCH (a:P {k: 'a'}) UNWIND [a, 1] AS x WITH x WHERE x <> 1 RETURN labels(x)"))
        // Neo4j reads this one as the row has it too: an accepted gap, refused, not answered otherwise.
        assertEquals("fails: labels() takes a node.", run("MATCH (a:P {k: 'a'}) WITH a, [a, 1] AS l SET a.z = 1 RETURN labels(l[0])"))
        assertEquals("[[\"P\"]]", run("MATCH (a:P {k: 'a'}) SET a.z = 1 WITH a, [a, 1] AS l RETURN labels(l[0])"))
    }

    @Test
    fun `labels() and type() of an item of any kind are refused after a DELETE, whose node or relationship the id no longer reads`() {
        // labels(a) of a node deleted fails, and type(r) of a relationship found and deleted gives its type: read by its id, each was null.
        val refused = "fails: labels() or type() of a value of any kind, read after a DELETE, is Cypher, and is not compiled to SQL yet."
        assertEquals(refused, run("MATCH (a:P {k: 'a'}) DETACH DELETE a RETURN labels([a, 1][0])"))
        assertEquals(refused, run("MATCH (:P {k: 'a'})-[r]->() DELETE r RETURN type([r, 1][0])"))
        assertEquals(refused, run("MATCH (:P {k: 'a'})-[r]->() WITH {x: r} AS m, [r, 1] AS l DELETE m.x RETURN type(l[0])"))
        assertEquals("[[\"P\"]]", run("MATCH (a:P {k: 'a'}) WITH a, labels([a, 1][0]) AS x DETACH DELETE a RETURN x"))
        assertEquals("[[\"P\"]]", run("MATCH (a:P {k: 'a'}) SET a.z = 1 RETURN labels([a, 1][0])"))
    }

    @Test
    fun `a property of a variable in parentheses is set and removed`() {
        assertEquals("[\"neo4j\"]", run("MATCH (n:P {k: 'a'}) SET (n).name = 'neo4j' RETURN n.name"))
        assertEquals("[\"neo4j\"]", run("MATCH ()-[r:K]->() SET (r).name = 'neo4j' RETURN r.name"))
        assertEquals("[[\"x\",null]]", run("MATCH (n:P {k: 'a'}) SET ((n)).name = 'x' REMOVE (n).k RETURN [n.name, n.k]"))
        assertEquals("fails: A write to a property of anything but a variable is Cypher, and is not compiled to SQL yet.", run("MATCH (n:P {k: 'a'}) SET (n.k).name = 'x'"))
    }
}
