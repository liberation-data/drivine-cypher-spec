package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * drivine-cypher-spec#729: the `WHERE` of a `WITH` that neither groups nor is `DISTINCT` reads a variable bound before the
 * `WITH` that the `WITH` does not pass on, as Neo4j reads it, as in the openCypher TCK's triadic selection,
 * `OPTIONAL MATCH (a)-[r:KNOWS]->(c) WITH c WHERE r IS NULL`. The SQL stores refused it ("r is not defined"). Each step runs on
 * SQLite in memory and gives the rows Neo4j gives; the stores' own steps are the spec's, in `queries.yaml` and `writes.yaml`.
 */
class WithWhereReadsBeforeTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    /** The TCK's binary-tree-1 graph, and binary-tree-2, the same with c12, c22, c32 and c42 labelled Y. */
    private fun tree(y: Boolean): String {
        fun l(name: String) = if (y && name.length == 3 && name.endsWith("2")) "Y" else "X"
        val xs = listOf("b1", "b2", "b3", "b4", "c11", "c12", "c21", "c22", "c31", "c32", "c41", "c42")
        return "CREATE (a:A {name: 'a'}), " + xs.joinToString(", ") { "($it:${l(it)} {name: '$it'})" } +
            " CREATE (a)-[:KNOWS]->(b1), (a)-[:KNOWS]->(b2), (a)-[:FOLLOWS]->(b3), (a)-[:FOLLOWS]->(b4)" +
            " CREATE (b1)-[:FRIEND]->(c11), (b1)-[:FRIEND]->(c12), (b2)-[:FRIEND]->(c21), (b2)-[:FRIEND]->(c22)," +
            " (b3)-[:FRIEND]->(c31), (b3)-[:FRIEND]->(c32), (b4)-[:FRIEND]->(c41), (b4)-[:FRIEND]->(c42)" +
            " CREATE (b1)-[:FRIEND]->(b2), (b2)-[:FRIEND]->(b3), (b3)-[:FRIEND]->(b4), (b4)-[:FRIEND]->(b1)"
    }

    /** The rows [cypher] gives over [graph] on SQLite, each its first value's JSON text, sorted. */
    private fun rows(graph: String, cypher: String, parameters: Map<String, Any?> = emptyMap()): String = SqliteStore().use { store ->
        store.rows(graph)
        store.rows(cypher, parameters).sorted().joinToString(", ")
    }

    @Test
    fun `each triadic selection of the TCK gives the rows Neo4j gives`() {
        val friend = "MATCH (a:A)-[:KNOWS]->(b)-->(c)"
        mapOf(
            // TriadicSelection1, by scenario: its graph, its statement, and the names it gives.
            2 to Triple(false, "$friend OPTIONAL MATCH (a)-[r:KNOWS]->(c) WITH c WHERE r IS NULL RETURN c.name", "b3 c11 c12 c21 c22"),
            3 to Triple(false, "$friend OPTIONAL MATCH (a)-[r:FOLLOWS]->(c) WITH c WHERE r IS NULL RETURN c.name", "b2 c11 c12 c21 c22"),
            4 to Triple(false, "$friend OPTIONAL MATCH (a)-[r]->(c) WITH c WHERE r IS NULL RETURN c.name", "c11 c12 c21 c22"),
            5 to Triple(false, "MATCH (a:A)-->(b)-->(c) OPTIONAL MATCH (a)-[r:KNOWS]->(c) WITH c WHERE r IS NULL RETURN c.name", "b3 b4 c11 c12 c21 c22 c31 c32 c41 c42"),
            6 to Triple(false, "MATCH (a:A)-[:KNOWS|FOLLOWS]->(b)-->(c) OPTIONAL MATCH (a)-[r:KNOWS]->(c) WITH c WHERE r IS NULL RETURN c.name", "b3 b4 c11 c12 c21 c22 c31 c32 c41 c42"),
            7 to Triple(true, "MATCH (a:A)-[:KNOWS]->(b:X)-->(c:X) OPTIONAL MATCH (a)-[r:KNOWS]->(c) WITH c WHERE r IS NULL RETURN c.name", "b3 c11 c21"),
            8 to Triple(true, "MATCH (a:A)-[:KNOWS]->(b:X)-->(c:Y) OPTIONAL MATCH (a)-[r:KNOWS]->(c) WITH c WHERE r IS NULL RETURN c.name", "c12 c22"),
            9 to Triple(true, "MATCH (a:A)-[:KNOWS]->(b)-->(c:X) OPTIONAL MATCH (a)-[r:KNOWS]->(c) WITH c WHERE r IS NULL RETURN c.name", "b3 c11 c21"),
            10 to Triple(true, "MATCH (a:A)-[:KNOWS]->(b:X)-->(c) OPTIONAL MATCH (a)-[r:KNOWS]->(c) WITH c WHERE r IS NULL RETURN c.name", "b3 c11 c12 c21 c22"),
            11 to Triple(true, "$friend OPTIONAL MATCH (a)-[r:KNOWS]->(c) WITH c WHERE r IS NOT NULL RETURN c.name", "b2"),
            12 to Triple(false, "$friend OPTIONAL MATCH (a)-[r:FOLLOWS]->(c) WITH c WHERE r IS NOT NULL RETURN c.name", "b3"),
            13 to Triple(false, "$friend OPTIONAL MATCH (a)-[r]->(c) WITH c WHERE r IS NOT NULL RETURN c.name", "b2 b3"),
            14 to Triple(false, "MATCH (a:A)-->(b)-->(c) OPTIONAL MATCH (a)-[r:KNOWS]->(c) WITH c WHERE r IS NOT NULL RETURN c.name", "b1 b2"),
            15 to Triple(false, "MATCH (a:A)-[:KNOWS|FOLLOWS]->(b)-->(c) OPTIONAL MATCH (a)-[r:KNOWS]->(c) WITH c WHERE r IS NOT NULL RETURN c.name", "b1 b2"),
            16 to Triple(true, "MATCH (a:A)-[:KNOWS]->(b:X)-->(c:X) OPTIONAL MATCH (a)-[r:KNOWS]->(c) WITH c WHERE r IS NOT NULL RETURN c.name", "b2"),
            17 to Triple(true, "MATCH (a:A)-[:KNOWS]->(b:X)-->(c:Y) OPTIONAL MATCH (a)-[r:KNOWS]->(c) WITH c WHERE r IS NOT NULL RETURN c.name", ""),
            18 to Triple(true, "MATCH (a:A)-[:KNOWS]->(b)-->(c:X) OPTIONAL MATCH (a)-[r:KNOWS]->(c) WITH c WHERE r IS NOT NULL RETURN c.name", "b2"),
            19 to Triple(true, "MATCH (a:A)-[:KNOWS]->(b:X)-->(c) OPTIONAL MATCH (a)-[r:KNOWS]->(c) WITH c WHERE r IS NOT NULL RETURN c.name", "b2"),
        ).forEach { (scenario, case) ->
            val (y, cypher, names) = case
            val expected = names.split(" ").filter { it.isNotEmpty() }.joinToString(", ") { "\"$it\"" }
            assertEquals(expected, rows(tree(y), cypher), "TriadicSelection1 [$scenario]: $cypher")
        }
    }

    @Test
    fun `a WHERE reads what its WITH drops as the TCK's WithWhere has it`() {
        val graph = "CREATE (:A {name: 'a1'})-[:T]->(:B {name: 'b1'}), (:A {name: 'a2'}), (:B {name: 'b2'})"
        mapOf(
            // WithWhere1 [3] and [4], WithWhere7 [1] and [3].
            "MATCH (a:A), (other:B) OPTIONAL MATCH (a)-[r]->(other) WITH other WHERE r IS NULL RETURN other.name" to "\"b1\", \"b2\", \"b2\"",
            "MATCH (other:B) OPTIONAL MATCH (a)-[r]->(other) WITH other WHERE a IS NULL RETURN other.name" to "\"b2\"",
            "MATCH (a:A) WITH a.name AS name WHERE a.name = 'a2' RETURN name" to "\"a2\"",
            "MATCH (a:A) WITH a.name AS name WHERE name = 'a1' OR a.name = 'a2' RETURN name" to "\"a1\", \"a2\"",
        ).forEach { (cypher, expected) -> assertEquals(expected, rows(graph, cypher), cypher) }
    }

    @Test
    fun `what the WHERE reads is no variable after the WITH, and an item of the same name is the item`() {
        val graph = "CREATE (:A {name: 'a1', k: 1})-[:T]->(:B {name: 'b1'}), (:A {name: 'a2', k: 2})"
        mapOf(
            // A MATCH after names a new node, as in Neo4j: every A, not only the one the WHERE read.
            "MATCH (a:A) WITH a.name AS name WHERE a.k = 1 MATCH (a:A) RETURN name + '-' + a.name" to "\"a1-a1\", \"a1-a2\"",
            // An item named as a variable before is the item: a.k is read of the map, not of the node.
            "MATCH (a:A) WITH {k: 2} AS a WHERE a.k = 2 RETURN a.k" to "2, 2",
            // Its ORDER BY, SKIP and LIMIT come before the WHERE, as Neo4j reads them.
            "MATCH (a:A) WITH a.name AS name, a.k AS k ORDER BY k DESC LIMIT 1 WHERE a.k = 1 RETURN name" to "",
            "MATCH (a:A) WITH a.name AS name, a.k AS k ORDER BY k LIMIT 1 WHERE a.k = 1 RETURN name" to "\"a1\"",
            // A quantifier and a comprehension in the WHERE read it too.
            "MATCH (a:A) WITH a.name AS name WHERE any(x IN [a.k] WHERE x = 2) RETURN name" to "\"a2\"",
            "MATCH (a:A) WITH a.name AS name WHERE size([x IN [a.k, 3] WHERE x > 1]) = 2 RETURN name" to "\"a2\"",
            // A null it reads is null, not false: NOT and OR keep no row it is null for.
            "MATCH (a:A) OPTIONAL MATCH (a)-[r]->() WITH a.name AS name WHERE NOT (r.w = 1) RETURN name" to "",
            "MATCH (a:A) OPTIONAL MATCH (a)-[r]->() WITH a.name AS name WHERE r.w = 1 OR a.k = 2 RETURN name" to "\"a2\"",
            // Inside a CALL whose brackets import, and two WITHs, each reading what it drops.
            "MATCH (a:A) CALL (a) { MATCH (a)-[r]->(b) WITH b WHERE r IS NOT NULL RETURN b.name AS n } RETURN n" to "\"b1\"",
            "MATCH (a:A) OPTIONAL MATCH (a)-[r]->(b) WITH a, b WHERE r IS NULL WITH b WHERE a.k = 2 RETURN b" to "null",
        ).forEach { (cypher, expected) -> assertEquals(expected, rows(graph, cypher), cypher) }
    }

    @Test
    fun `a write a WHERE that reads what its WITH drops guards writes only the rows it keeps`() {
        val graph = "CREATE (:A {name: 'a1'})-[:T]->(:B {name: 'b1'}), (:A {name: 'a2'}), (:B {name: 'b2'})"
        SqliteStore().use { store ->
            store.rows(graph)
            store.rows("MATCH (a:A) OPTIONAL MATCH (a)-[r:T]->() WITH a WHERE r IS NULL SET a.lonely = true RETURN count(*)")
            assertEquals(listOf("\"a1\""), store.rows("MATCH (a:A) WHERE a.lonely IS NULL RETURN a.name"))
            store.rows("MATCH (a:A) OPTIONAL MATCH (a)-[r:T]->(b) WITH b WHERE r IS NOT NULL DETACH DELETE b")
            assertEquals(listOf("\"b2\""), store.rows("MATCH (b:B) RETURN b.name"))
            store.rows("MATCH (a:A) OPTIONAL MATCH (a)-[r]->() WITH a WHERE NOT (r.w = 1) MERGE (a)-[:M]->(:C)")
            assertEquals(listOf("0"), store.rows("MATCH (c:C) RETURN count(c)"))
        }
    }

    @Test
    fun `a path, a subquery's WITH, a CALL that imports nothing and a UNION read what their WITH drops, and RETURN * gives none of it`() {
        val graph = "CREATE (:A {name: 'a1', k: 1})-[:T]->(:B {name: 'b1'}), (:A {name: 'a2', k: 2}), (:B {name: 'b2'})"
        mapOf(
            "MATCH p = (a:A)-->(b) WITH b WHERE length(p) = 1 RETURN b.name" to "\"b1\"",
            "MATCH (a:A) OPTIONAL MATCH p = (a)-->() WITH a WHERE p IS NULL RETURN a.name" to "\"a2\"",
            // RETURN * gives what the WITH passes on, the node alone, not the relationship nor the item the WHERE read it by.
            "MATCH (a:A) OPTIONAL MATCH (a)-[r]->() WITH a WHERE r IS NULL RETURN *" to "{\"k\":2,\"name\":\"a2\"}",
            "MATCH (a:A) WHERE EXISTS { MATCH (a)-[r]->(b) WITH b WHERE r IS NOT NULL RETURN b } RETURN a.name" to "\"a1\"",
            "MATCH (a:A) RETURN a.name + ':' + COUNT { MATCH (a)-[r]->(b) WITH b WHERE r IS NOT NULL RETURN b }" to "\"a1:1\", \"a2:0\"",
            "CALL { MATCH (a:A) OPTIONAL MATCH (a)-[r]->() WITH a WHERE r IS NULL RETURN a.name AS n } RETURN n" to "\"a2\"",
            "MATCH (a:A) OPTIONAL MATCH (a)-[r]->() WITH a WHERE r IS NULL RETURN a.name AS n UNION MATCH (b:B) WITH b.name AS n WHERE b.name = 'b1' RETURN n" to
                "\"a2\", \"b1\"",
            // An item named as the item made would be is the statement's own.
            "MATCH (a:A) OPTIONAL MATCH (a)-[r]->() WITH a.k AS `#before1` WHERE r IS NULL RETURN `#before1`" to "2",
        ).forEach { (cypher, expected) -> assertEquals(expected, rows(graph, cypher), cypher) }
        compilers.forEach { compiler ->
            val columns = compiler.compile("MATCH (a:A) OPTIONAL MATCH (a)-[r]->(b) WITH a WHERE r IS NULL AND b IS NULL RETURN *").columns.map { it.name }
            assertEquals(listOf("a"), columns, "${compiler::class.simpleName}")
        }
    }

    @Test
    fun `a CALL that writes, whose brackets import, reads in a WITH's WHERE what the WITH drops`() {
        // The CALL reads its imports again after each WITH: the WHERE reads r, which it does not import, and a, which it does.
        val graph = "CREATE (:A {name: 'a1', k: 1})-[:T]->(:B {name: 'b1'}), (:A {name: 'a2', k: 2})"
        SqliteStore().use { store ->
            store.rows(graph)
            assertEquals(listOf("2"), store.rows("MATCH (a:A) CALL (a) { OPTIONAL MATCH (a)-[r]->() WITH 1 AS one WHERE r IS NULL SET a.lonely = true } RETURN count(*)"))
            assertEquals(listOf("\"a2\""), store.rows("MATCH (a:A) WHERE a.lonely RETURN a.name"))
            val returned = "MATCH (a:A) CALL (a) { OPTIONAL MATCH (a)-[r]->(b) WITH b WHERE r IS NOT NULL AND a.k = 1 SET b.seen = true RETURN b.name AS n } RETURN n"
            assertEquals(listOf("\"b1\""), store.rows(returned))
            assertEquals(listOf("\"b1\""), store.rows("MATCH (b:B) WHERE b.seen RETURN b.name"))
        }
    }

    @Test
    fun `a WITH that groups or is DISTINCT still reads only its items in its WHERE`() {
        listOf(
            "MATCH (a)-[r]->(c) WITH DISTINCT c WHERE r IS NULL RETURN c",
            "MATCH (a)-[r]->(c) WITH c, count(*) AS n WHERE r IS NULL RETURN c",
        ).forEach { cypher ->
            compilers.forEach { compiler ->
                val refused = assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }.message!!
                assertEquals("r is not defined: a variable is bound by a pattern, a WITH or an UNWIND before it is used.", refused)
            }
        }
    }

    @Test
    fun `a name a comprehension in the WHERE binds of its own is no variable before the WITH that it reads`() {
        // As it compiled before: the same SQL as where no x is bound before the WITH.
        val cypher = "UNWIND [1, 2] AS x MATCH (c) WITH c WHERE any(x IN c.l WHERE x > 1) RETURN c"
        val none = "UNWIND [1, 2] AS y MATCH (c) WITH c WHERE any(x IN c.l WHERE x > 1) RETURN c"
        compilers.forEach { compiler ->
            assertEquals(compiler.compile(none).sql, compiler.compile(cypher).sql, "${compiler::class.simpleName}: $cypher")
        }
    }

    @Test
    fun `a COUNT or an EXISTS with clauses of its own in the WHERE reads what the WITH drops (#732)`() {
        // a -> b -> c; d alone. Each row's p is read within the subquery, as Neo4j reads it.
        val graph = "CREATE (:P {name: 'a'})-[:R]->(:P {name: 'b'})-[:R]->(:P {name: 'c'}), (:P {name: 'd'})"
        mapOf(
            "MATCH (p:P) WITH p.name AS n WHERE EXISTS { MATCH (x:P) WHERE x.name > p.name WITH x RETURN x.name AS m } RETURN n" to "\"a\", \"b\", \"c\"",
            "MATCH (p:P) WITH p.name AS n WHERE COUNT { MATCH (x:P) WHERE x.name > p.name RETURN x } = 1 RETURN n" to "\"c\"",
            // Within a comprehension's WHERE, and a subquery's subquery.
            "MATCH (p:P) WITH p.name AS n WHERE any(k IN [1] WHERE COUNT { MATCH (x:P) WHERE x.name > p.name RETURN x } = k) RETURN n" to "\"c\"",
            "MATCH (p:P) WITH p.name AS n WHERE EXISTS { MATCH (x:P) WHERE COUNT { MATCH (y:P) WHERE y.name > p.name RETURN y } = 2 RETURN x } RETURN n" to "\"b\"",
            // A CALL within that imports it, by * or by a WITH of its own, in a pattern too.
            "MATCH (p:P) WITH p.name AS n WHERE EXISTS { CALL (*) { MATCH (x:P) WHERE x.name < p.name RETURN x } RETURN x } RETURN n" to "\"b\", \"c\", \"d\"",
            "MATCH (p:P) WITH p.name AS n WHERE EXISTS { CALL { WITH p MATCH (p)-->(x) RETURN x } RETURN x } RETURN n" to "\"a\", \"b\"",
            // Each query of a UNION in the CALL imports by its own WITH.
            "MATCH (p:P), (q:P {name: 'd'}) WITH q WHERE EXISTS { CALL { WITH q MATCH (x:P) WHERE x.name > q.name RETURN x UNION WITH p MATCH (x:P) " +
                "WHERE x.name > p.name RETURN x } RETURN x } RETURN q.name" to "\"d\", \"d\", \"d\"",
            // A UNION within the subquery, and a CALL within a CALL that imports it by *.
            "MATCH (p:P) WITH p.name AS n WHERE EXISTS { MATCH (x:P) WHERE x.name > p.name RETURN x UNION MATCH (x:P) WHERE x.name < p.name AND x.name > 'a' " +
                "RETURN x } RETURN n" to "\"a\", \"b\", \"c\", \"d\"",
            "MATCH (p:P) WITH p.name AS n WHERE EXISTS { CALL (*) { CALL (*) { MATCH (x:P) WHERE x.name < p.name RETURN x } RETURN x } RETURN x } RETURN n" to
                "\"b\", \"c\", \"d\"",
        ).forEach { (cypher, names) -> assertEquals(names, rows(graph, cypher), cypher) }
        // A write it guards writes only the rows it keeps: q once, for p = c.
        SqliteStore().use { store ->
            store.rows(graph)
            val write = "MATCH (p:P), (q:P {name: 'a'}) WITH q WHERE COUNT { MATCH (x:P) WHERE x.name > p.name RETURN x } = 1 SET q.hit = coalesce(q.hit, 0) + 1"
            store.rows(write)
            assertEquals(listOf("1"), store.rows("MATCH (q:P {name: 'a'}) RETURN q.hit"))
        }
        // A pattern naming it is still refused, in the subquery or in a CALL whose brackets import it (drivine4j#504).
        listOf(
            "MATCH (p:P) WITH p.name AS n WHERE COUNT { MATCH (p)-->(x) RETURN x } = 1 RETURN n",
            "MATCH (p:P) WITH p.name AS n WHERE EXISTS { CALL (p) { MATCH (p)-->(x) RETURN x } RETURN x } RETURN n",
        ).forEach { cypher ->
            compilers.forEach { compiler ->
                val refused = assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }.message!!
                assertTrue(refused.startsWith("p is not defined"), "$cypher: $refused")
            }
        }
    }

    @Test
    fun `a name a CALL within a subquery binds anew is no variable before the WITH that it reads (#732)`() {
        // CALL () imports nothing, so its p is its own: the same SQL as where no p is bound before the WITH, as it compiled before.
        // So is a CALL (*)'s within it.
        listOf("CALL () { MATCH (p:P) RETURN p.name AS m }", "CALL () { CALL (*) { MATCH (p:P) RETURN p.name AS m } RETURN m }").forEach { call ->
            val cypher = "MATCH (p:P), (q:P) WITH q WHERE EXISTS { $call RETURN m } RETURN q"
            val none = "MATCH (o:P), (q:P) WITH q WHERE EXISTS { $call RETURN m } RETURN q"
            compilers.forEach { compiler ->
                assertEquals(compiler.compile(none).sql, compiler.compile(cypher).sql, "${compiler::class.simpleName}: $cypher")
            }
        }
    }

    @Test
    fun `each store compiles the triadic selection`() {
        compilers.forEach { it.compile("MATCH (a:A)-[:KNOWS]->(b)-->(c) OPTIONAL MATCH (a)-[r:KNOWS]->(c) WITH c WHERE r IS NULL RETURN c.name") }
    }
}
