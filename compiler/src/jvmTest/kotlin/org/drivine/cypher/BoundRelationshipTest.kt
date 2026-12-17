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
            // An OPTIONAL MATCH whose WHERE reads it and the pattern's new variables keeps each row it does not fit.
            "MATCH ()-[r]->() WITH r OPTIONAL MATCH (x)-[r]->(y)-[s]->(z) WHERE s.w > r.w RETURN [r.w, x.name, s.w, z.name]" to "[1,\"a\",2,\"c\"], [2,\"b\",3,\"c\"], [3,null,null,null]",
            "MATCH ()-[r]->() WITH r OPTIONAL MATCH (x)-[r]->(y) WHERE x = y RETURN [r.w, x.name]" to "[1,null], [2,null], [3,\"c\"]",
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
    fun `coalesce of nodes or of relationships gives what the one it is gives, whatever the projections after it`() {
        // Each statement, with x a coalesce whose first is null, gives on SQLite what it gives with x the variable itself: grouped
        // beside an aggregate, ordered and limited, through WITH * and another name, in a UNION, a CALL's RETURN and an
        // OPTIONAL MATCH, read, compared and written through.
        val graph = "CREATE (s:S {name: 's'})-[:R {w: 1}]->(a:A {name: 'a'}), (s)-[:R {w: 2}]->(b:B {name: 'b'}), (a)-[:R {w: 3}]->(b)"
        val nodes = "MATCH (n) OPTIONAL MATCH (n)-[:NONE]->(z) "
        listOf(
            "WITH {x} AS x, count(*) AS c MATCH (x)-->(d) RETURN x.name + d.name + c",
            "WITH {x} AS x, collect(n.name) AS c RETURN [x.name, c]",
            "WITH {x} AS x ORDER BY x.name SKIP 1 LIMIT 2 MATCH (x)-->(d) RETURN d.name",
            "WITH {x} AS x WITH * MATCH (x)-->(d) RETURN d.name",
            "WITH {x} AS x WITH x AS y MATCH (y)-->(d) RETURN d.name",
            "WITH {x} AS x MATCH (x)-->(d) RETURN d.name AS v UNION MATCH (m:A) RETURN m.name AS v",
            "CALL () { MATCH (n) OPTIONAL MATCH (n)-[:NONE]->(z) RETURN {x} AS x } MATCH (x)-->(d) RETURN d.name",
            "WITH {x} AS x OPTIONAL MATCH (x)-->(d) RETURN [x.name, d.name]",
            "WITH {x} AS x, n RETURN [labels(x), id(x) = id(n), elementId(x) = elementId(n), x = n, x]",
            "WITH {x} AS x, n SET x.k = x.name RETURN n.k",
        ).forEach { cypher ->
            assertEquals(rows(graph, nodes + cypher.replace("{x}", "n")), rows(graph, nodes + cypher.replace("{x}", "coalesce(z, n)")), cypher)
        }
        val relationships = "MATCH ()-[r]->() OPTIONAL MATCH (:NONE)-[q]->() "
        listOf(
            "WITH {x} AS x, count(*) AS c MATCH (y)-[x]->(d) RETURN [type(x), x.w, y.name, d.name, c]",
            "WITH {x} AS x ORDER BY x.w DESC LIMIT 2 RETURN [type([x][0]), [x]]",
            "WITH DISTINCT {x} AS x MATCH ()-[e]->() WHERE e = x RETURN [e.w, x]",
            "WITH {x} AS x, r SET x.k = x.w RETURN r.k",
        ).forEach { cypher ->
            assertEquals(rows(graph, relationships + cypher.replace("{x}", "r")), rows(graph, relationships + cypher.replace("{x}", "coalesce(q, r)")), cypher)
        }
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
    fun `one variable for two relationships of one MATCH matches nothing, as in Neo4j`() {
        // Match3 [29], which the TCK expects refused and Neo4j 2026.10 answers with no rows (drivine-cypher-spec#751): over a
        // relationship from a node to itself, which would fit both, in one pattern, across patterns, bound before, in an
        // OPTIONAL MATCH, which keeps its row, and in a subquery's MATCH.
        val graph = "CREATE (a:A {name: 'a'})-[:T]->(a), (a)-[:T]->(:B {name: 'b'})"
        mapOf(
            "MATCH (a)-[r]->()-[r]->(a) RETURN type(r)" to "",
            "MATCH (a)-[r]->(b), (x)-[r]->(y) RETURN type(r)" to "",
            "MATCH ()-[r]->() WITH r MATCH (a)-[r]->(b)-[r]->(c) RETURN a.name" to "",
            "MATCH (n:A) OPTIONAL MATCH (n)-[r]->(), ()-[r]->(n) RETURN r" to "null",
            "MATCH (n:A) WHERE EXISTS { MATCH (n)-[r]->()-[r]->() } RETURN n.name" to "",
            // Named once in each of two clauses, it is matched again.
            "MATCH ()-[r]->() MATCH (x)-[r]->(y) RETURN y.name" to "\"a\", \"b\"",
        ).forEach { (cypher, expected) -> assertEquals(expected, rows(graph, cypher), cypher) }
        compilers.forEach { compiler ->
            // A walk named twice is still refused, as a list of relationships bound before a walk is (drivine4j#427).
            val walked = assertThrows<CompilerException> { compiler.compile("MATCH (x)-[r*]->(y), (a)-[r*]->(b) RETURN a") }.message
            assertEquals("A relationship variable bound before its pattern is Cypher, and is not compiled to SQL yet.", walked)
            // A CREATE that names it twice is refused as before.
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
