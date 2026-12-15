package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals

/**
 * drivine4j#427: a relationship variable bound before its pattern, by a `MATCH` before or earlier in the same pattern, is
 * matched as Neo4j matches it, that relationship with the pattern's type, direction, ends and properties as conditions on it;
 * the SQL stores refused it ("A relationship variable bound before its pattern is Cypher, and is not compiled to SQL yet.").
 * And `coalesce()` of nodes that a `WITH` binds is a node, which a pattern after matches as one, where the SQL stores refused it
 * ("x is not a node, and is used as one in a pattern."). Each step runs on SQLite in memory and gives the rows Neo4j gives, as
 * the openCypher TCK has them; the stores' own steps are the spec's, in `queries.yaml` and `writes.yaml`.
 */
class BoundRelationshipTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    /** The rows [cypher] gives over [graph] on SQLite, each its first value's JSON text, sorted; after it compiles on each store. */
    private fun rows(graph: String, cypher: String): String {
        compilers.forEach { it.compile(cypher) }
        return SqliteStore().use { store ->
            store.rows(graph)
            store.rows(cypher).sorted().joinToString(", ")
        }
    }

    @Test
    fun `each TCK scenario of a relationship bound before its pattern gives the rows Neo4j gives`() {
        val at = "CREATE (:A)-[:T]->(:B)"
        val line = "CREATE (n0:Node), (n1:Node), (n2:Node), (n3:Node), (n0)-[:EDGE]->(n1), (n1)-[:EDGE]->(n2), (n2)-[:EDGE]->(n3)"
        listOf(
            // Match2 [7]: of another type, no row.
            Triple("CREATE ()-[:T]->()", "MATCH (a1)-[r:T]->() WITH r, a1 MATCH (a1)-[r:Y]->(b2) RETURN [labels(a1), type(r), labels(b2)]", ""),
            // Match3 [24], [25] and [26].
            Triple(at, "MATCH (a1)-[r:T]->() WITH r, a1 MATCH (a1)-[r:T]->(b2) RETURN [labels(a1), type(r), labels(b2)]", "[[\"A\"],\"T\",[\"B\"]]"),
            Triple("CREATE ()-[:T]->()", "MATCH (a1)-[r]->() WITH r, a1 MATCH (a1:X)-[r]->(b2) RETURN [labels(a1), type(r), labels(b2)]", ""),
            Triple("CREATE (:X:Y)-[:T]->()", "MATCH (a1:X:Y)-[r]->() WITH r, a1 MATCH (a1:Y)-[r]->(b2) RETURN [labels(a1), type(r), labels(b2)]", "[[\"X\",\"Y\"],\"T\",[]]"),
            // Match4 [7]: a bound relationship between two walks, which take it no more.
            Triple(line, "MATCH ()-[r:EDGE]-() MATCH p = (n)-[*0..1]-()-[r]-()-[*0..1]-(m) RETURN count(p) AS c", "32"),
            // Match7 [4], [5] and [6], and MatchWhere6 [5]: an OPTIONAL MATCH it doesn't fit keeps its row.
            Triple(at, "MATCH (a1)-[r]->() WITH r, a1 LIMIT 1 OPTIONAL MATCH (a1)<-[r]-(b2) RETURN [labels(a1), type(r), labels(b2)]", "[[\"A\"],\"T\",null]"),
            Triple(at, "MATCH ()-[r]->() WITH r LIMIT 1 OPTIONAL MATCH (a2)-[r]->(b2) RETURN [labels(a2), type(r), labels(b2)]", "[[\"A\"],\"T\",[\"B\"]]"),
            Triple(at, "MATCH (a1)-[r]->() WITH r, a1 LIMIT 1 OPTIONAL MATCH (a1)-[r]->(b2) RETURN [labels(a1), type(r), labels(b2)]", "[[\"A\"],\"T\",[\"B\"]]"),
            Triple(at, "MATCH (a1)-[r]->() WITH r, a1 LIMIT 1 OPTIONAL MATCH (a2)<-[r]-(b2) WHERE a1 = a2 RETURN [labels(a1), type(r), labels(b2), labels(a2)]", "[[\"A\"],\"T\",null,null]"),
        ).forEach { (graph, cypher, expected) -> assertEquals(expected, rows(graph, cypher), cypher) }
    }

    @Test
    fun `a bound relationship's edges as Neo4j matches them`() {
        val graph = "CREATE (a:A {name: 'a'})-[:T {w: 1}]->(b:B {name: 'b'}), (b)-[:Y {w: 2}]->(c:C {name: 'c'}), (c)-[:T {w: 3}]->(c)"
        mapOf(
            // A null one matches nothing.
            "MATCH (a:A) OPTIONAL MATCH (a)-[r:NONE]->() WITH r MATCH (x)-[r]->(y) RETURN x.name" to "",
            "MATCH (a:A) OPTIONAL MATCH (a)-[r:NONE]->() WITH a, r OPTIONAL MATCH (x)-[r]->(y) RETURN [a.name, x.name]" to "[\"a\",null]",
            // Undirected: both ways, one row each, and once from a node to itself.
            "MATCH ()-[r:T {w: 1}]->() WITH r MATCH (x)-[r]-(y) RETURN x.name + y.name" to "\"ab\", \"ba\"",
            "MATCH ()-[r:T {w: 3}]->() WITH r MATCH (x)-[r]-(y) RETURN x.name + y.name" to "\"cc\"",
            "MATCH (a:A)-[r]->() WITH a, r MATCH (a)-[r]-(y) RETURN y.name" to "\"b\"",
            "MATCH (a:A)-[r]->() WITH a, r MATCH (y)-[r]-(a) RETURN y.name" to "\"b\"",
            // Both ends bound, each way.
            "MATCH (a)-[r]->(b) WITH a, b, r MATCH (b)<-[r]-(a) RETURN type(r) + r.w" to "\"T1\", \"T3\", \"Y2\"",
            "MATCH (a)-[r]->(b) WITH a, b, r MATCH (b)-[r]->(a) RETURN type(r) + r.w" to "\"T3\"",
            // Another relationship of the pattern is not it.
            "MATCH (a)-[r]->(b) MATCH (x)-[r]->(y)-[s]->(z) RETURN [r.w, s.w]" to "[1,2], [2,3]",
            "MATCH (a)-[r]->(b)-[s]->(c) WITH r, s MATCH (x)-[r]->(y)-[s]->(z) RETURN [r.w, s.w]" to "[1,2], [2,3]",
            // A WHERE on its properties, its properties in the pattern, and of a type among several.
            "MATCH ()-[r]->() WITH r MATCH (x)-[r]->(y) WHERE r.w > 1 RETURN r.w" to "2, 3",
            "MATCH ()-[r]->() WITH r MATCH (x)-[r {w: 2}]->(y) RETURN x.name" to "\"b\"",
            "MATCH ()-[r]->() WITH r MATCH (x)-[r:T|Y]->(y) RETURN r.w" to "1, 2, 3",
            "MATCH ()-[r]->() WITH r MATCH (x)-[r:Y|Z]->(y) RETURN r.w" to "2",
            // In a path, an EXISTS, a COUNT and a pattern comprehension.
            "MATCH ()-[r:Y]->() WITH r MATCH p = (x)-[r]->(y)-->(z) RETURN [length(p), z.name]" to "[2,\"c\"]",
            "MATCH ()-[r]->() WITH r MATCH (x:B) WHERE EXISTS { (x)-[r]->() } RETURN r.w" to "2",
            "MATCH ()-[r]->() WITH r RETURN COUNT { (:B)-[r]->() } AS c" to "0, 0, 1",
            "MATCH ()-[r]->() WITH r RETURN [(x)-[r]->(y) | x.name + y.name] AS c" to "[\"ab\"], [\"bc\"], [\"cc\"]",
            // As it is now, after a SET, and none once deleted; through a path's list, and into a subquery.
            "MATCH ()-[r:T {w: 1}]->() SET r.w = 10 WITH r MATCH ()-[r]->() WHERE r.w = 10 RETURN r.w" to "10",
            "MATCH ()-[r:T {w: 1}]->() DELETE r WITH r MATCH (x)-[r]-() RETURN x.name" to "",
            "MATCH p = ()-[:Y]->() UNWIND relationships(p) AS r MATCH (x)-[r]->(y) RETURN x.name" to "\"b\"",
            "MATCH ()-[r]->() CALL (r) { MATCH (x)-[r]->(:C) RETURN x.name AS n } RETURN n" to "\"b\", \"c\"",
        ).forEach { (cypher, expected) -> assertEquals(expected, rows(graph, cypher), cypher) }
    }

    @Test
    fun `coalesce of nodes a WITH binds is a node`() {
        // Match7 [22]: null, so nothing; and the first that is not null where one is.
        val graph = "CREATE (s:Single), (a:A {num: 42}), (b:B {num: 46}), (c:C) CREATE (s)-[:REL]->(a), (s)-[:REL]->(b), (a)-[:REL]->(c), (b)-[:LOOP]->(b)"
        mapOf(
            "MATCH (a:Single) OPTIONAL MATCH (a)-->(b:NonExistent) OPTIONAL MATCH (a)-->(c:NonExistent) WITH coalesce(b, c) AS x MATCH (x)-->(d) RETURN d" to "",
            "MATCH (a:Single) OPTIONAL MATCH (a)-->(b:NonExistent) OPTIONAL MATCH (a)-->(c:A) WITH coalesce(b, c) AS x MATCH (x)-->(d) RETURN labels(d)" to "[\"C\"]",
            "MATCH (a:Single) OPTIONAL MATCH (a)-->(b:NonExistent) OPTIONAL MATCH (a)-->(c:A) WITH coalesce(b, c) AS x RETURN [labels(x), x.num, id(x) IS NULL]" to "[[\"A\"],42,false]",
            "MATCH (a:Single) OPTIONAL MATCH (a)-[r:NONE]->() OPTIONAL MATCH (a)-[s:REL]->(:B) WITH coalesce(r, s) AS x MATCH (y)-[x]->(z) RETURN [type(x), labels(z)]" to "[\"REL\",[\"B\"]]",
            // Kept distinct, as a node is: Postgres read it as its properties' text there, and refused it in a pattern.
            "MATCH (s:Single)-->(m) OPTIONAL MATCH (m)-[:NONE]->(b) WITH DISTINCT coalesce(b, s) AS x MATCH (x)-->(d) RETURN labels(d)" to "[\"A\"], [\"B\"]",
        ).forEach { (cypher, expected) -> assertEquals(expected, rows(graph, cypher), cypher) }
    }

    @Test
    fun `a write through a bound relationship writes it`() {
        SqliteStore().use { store ->
            store.rows("CREATE (:A)-[:T]->(:B), (:A)-[:T]->(:C)")
            store.rows("MATCH ()-[r:T]->() WITH r MATCH (a)-[r]->(b:B) SET r.x = 1")
            assertEquals(listOf("1", "null"), store.rows("MATCH ()-[r:T]->(b) RETURN r.x ORDER BY labels(b)[0]"))
            store.rows("MATCH ()-[r:T]->() WITH r MATCH (a)-[r]->(b:C) DELETE r")
            assertEquals(listOf("1"), store.rows("MATCH ()-[r:T]->() RETURN count(r)"))
        }
    }

    @Test
    fun `one variable for two relationships of one MATCH is refused, as Neo4j refuses it`() {
        // Match3 [29], across patterns, bound before, in an OPTIONAL MATCH, a subquery's MATCH and of walks.
        listOf(
            "MATCH (a)-[r]->()-[r]->(a) RETURN r",
            "MATCH (a)-[r]->(b), (x)-[r]->(y) RETURN r",
            "MATCH ()-[r]->() WITH r MATCH (a)-[r]->(b)-[r]->(c) RETURN a",
            "MATCH (n) OPTIONAL MATCH (n)-[r]->(), ()-[r]->(n) RETURN r",
            "MATCH (n) WHERE EXISTS { MATCH (n)-[r]->()-[r]->() } RETURN n",
            "MATCH (x)-[r*]->(y), (a)-[r*]->(b) RETURN a",
        ).forEach { cypher ->
            compilers.forEach { compiler ->
                val refused = assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }.message
                assertEquals("r is used for more than one relationship of one MATCH, which Neo4j refuses.", refused, cypher)
            }
        }
        // Named once in each of two clauses, it is matched again; a CREATE that names it twice is refused as before.
        assertEquals("1, 2, 3", rows("CREATE ()-[:T {w: 1}]->()-[:T {w: 2}]->()-[:T {w: 3}]->()", "MATCH ()-[r]->() MATCH (a)-[r]->(b) RETURN r.w"))
        compilers.forEach { compiler ->
            val refused = assertThrows<CompilerException> { compiler.compile("CREATE (a)-[r:T]->(b)-[r:T]->(c)") }.message
            assertEquals("r is bound already, so a CREATE makes no relationship of it, as in Neo4j.", refused)
        }
    }

    @Test
    fun `a relationship bound to no relationship is refused`() {
        listOf("MATCH (n) WITH n AS r MATCH ()-[r]->() RETURN r", "WITH 1 AS r MATCH ()-[r]->() RETURN r").forEach { cypher ->
            compilers.forEach { compiler ->
                assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }
            }
        }
    }
}
