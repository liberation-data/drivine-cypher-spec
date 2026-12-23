package org.drivine.cypher

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#931: Neo4j compares, keeps once, groups and orders a node or a relationship by its
 * identity, not its properties. Where a form kept only a node's properties (`coalesce(n, n)`, `head([n])`, `[x IN [1] | n]`,
 * `n {.*, s: n}`, `reduce()`), two nodes with equal properties compared as equal and DISTINCT, a grouping and UNION took them as
 * one: each is refused by name on every SQL store. A node or a relationship alone, or a list or a map that keeps its identity,
 * gives Neo4j 2026.11.0's rows on SQLite, ordered by its id, and a path is counted by its nodes and its relationships.
 */
class IdentityComparedSqliteTest {

    private val compared = "=, <> or IN of a value that may be or hold a node or a relationship it keeps no identity of is not compiled to SQL yet " +
        "(liberation-data/drivine-cypher-spec#931): compare the nodes or the relationships themselves, n = m, or their ids, id(n) = id(m), " +
        "or a list or a map that holds them, as [n] = [m] or {a: n} = {a: m}."
    private val keyed = "DISTINCT, a grouping key or UNION of a value that may be or hold a node or a relationship it keeps no identity of is not compiled to SQL yet " +
        "(liberation-data/drivine-cypher-spec#931): key the node or the relationship itself, n, or its id, id(n), or a list or a map that holds it, as [n] or {a: n}."
    private val ordered = "ORDER BY, min() or max() of a value that holds a node or a relationship, or may hold one, is not compiled to SQL yet " +
        "(liberation-data/drivine-cypher-spec#931): Neo4j orders a node or a relationship by its id; order by id(n) or a property of it, " +
        "or by the node or the relationship itself, ORDER BY n."

    private val compilers = listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))
    private val json = ObjectMapper()

    private fun value(node: JsonNode): Any? = when {
        node.isNull -> null
        node.isIntegralNumber -> node.longValue()
        node.isNumber -> node.doubleValue()
        node.isTextual -> node.asText()
        node.isArray -> node.map { value(it) }
        else -> json.treeToValue(node, Any::class.java)
    }

    private fun rows(table: List<List<String>>): List<Any?> = table.map { row -> row.map { value(json.readTree(it)) }.let { if (it.size == 1) it[0] else it } }

    private fun assertRefused(message: String, vararg statements: String) = statements.forEach { cypher ->
        compilers.forEach { compiler ->
            val failure = runCatching { compiler.compile(cypher) }.exceptionOrNull()
            assertTrue(failure is CompilerException && failure.message == message, "${compiler::class.simpleName}: $cypher: $failure")
        }
    }

    private val nodes = "CREATE (:A {name: 'x'}), (:A {name: 'x'}), (:A {name: 'x'})"
    private val pair = "MATCH (n:A), (m:A) WHERE id(n) < id(m)"

    @Test
    fun `the spec's cases of nodes, relationships and paths of equal properties give Neo4j 2026_11's rows on SQLite`() {
        val names = setOf(
            "Nodes with equal properties, compared, kept once and grouped by their identity",
            "Relationships and paths with equal properties, compared, kept once and grouped by their identity",
            "Nodes ordered by their identity", "Relationships ordered by their identity",
        )
        val spec = CypherSpec.load("writes.yaml").let { it.copy(cases = it.cases.filter { case -> case.name in names }) }
        assertEquals(names, spec.cases.map { it.name }.toSet())
        var steps = 0
        spec.cases.forEach { case ->
            SqliteStore().use { store ->
                spec.copy(cases = listOf(case)).tests("sqlite", before = {}) { step -> steps++; rows(store.table(step.cypher, step.parameters)) }.forEach { it.executable.execute() }
            }
        }
        assertTrue(steps >= 40, "$steps")
    }

    @Test
    fun `a form that keeps only a node's properties is refused where it is compared, on every store`() {
        val forms = listOf("coalesce(%s, [%s])", "head([%s])", "last([%s])", "[x IN [1] | %s]", "%s {.*, s: %s}", "reduce(a = null, x IN [%s] | x)", "coalesce([%s], [%s])")
        forms.forEach { form ->
            val (a, b) = form.replace("%s", "n") to form.replace("%s", "m")
            assertRefused(compared, "$pair RETURN $a = $b", "$pair RETURN $a <> $b", "$pair RETURN $a IN [$b]", "MATCH (n:A) WITH n, n AS m RETURN $a = $b", "$pair AND $a = $b RETURN n")
            assertRefused(keyed, "MATCH (n:A) RETURN count(DISTINCT $a)", "MATCH (n:A) RETURN size(collect(DISTINCT $a))", "MATCH (n:A) RETURN DISTINCT $a AS r",
                "MATCH (n:A) RETURN $a AS k, count(*) AS c", "MATCH (n:A) RETURN $a AS r UNION MATCH (n:A) RETURN $a AS r",
                "MATCH (n:A) CALL (n) { RETURN $a AS r UNION RETURN $a AS r } RETURN count(*)", "MATCH (n:A) RETURN COUNT { RETURN $a AS r UNION RETURN n AS r }")
            assertRefused(ordered, "MATCH (n:A) RETURN n.name ORDER BY $a", "MATCH (n:A) RETURN min($a)", "MATCH (n:A) RETURN max($a)")
        }
        // Beside the node itself or a list that keeps it, a value bound to such a form, a simple CASE, a relationship's.
        assertRefused(
            compared, "$pair RETURN head([n]) = m", "$pair RETURN [head([n])] = [m]", "$pair RETURN m IN [coalesce(n, n)]",
            "MATCH (n:A) WITH head(collect(n)) AS h, n RETURN h = n", "$pair RETURN CASE coalesce(n, n) WHEN coalesce(m, m) THEN 1 END",
            "MATCH (n:A) UNWIND [[n]] AS l WITH l, [n] AS k RETURN l = k", "MATCH ()-[r]->(), ()-[s]->() RETURN head([r]) = head([s])",
        )
        assertRefused(
            keyed, "MATCH (n:A) UNWIND [[n]] AS l WITH DISTINCT l RETURN count(*)", "MATCH (n:A) WITH head(collect(n)) AS h RETURN DISTINCT h",
            "MATCH (n:A) RETURN DISTINCT n.name, head([n])", "MATCH (n:A) RETURN DISTINCT collect(coalesce(n, n))",
            "MATCH ()-[r]->() RETURN count(DISTINCT coalesce(r, r))",
        )
        // Ordered: any value that holds a node, though it keeps its identity, as Neo4j orders it by the node's id; min() and max() of a node too.
        assertRefused(ordered, "MATCH (n:A) RETURN n.name ORDER BY [n]", "MATCH (n:A) RETURN n.name ORDER BY {a: n}", "MATCH (n:A) WITH collect(n) AS l RETURN l ORDER BY l",
            "MATCH (n:A) RETURN min(n)", "MATCH ()-[r]->() RETURN max(r)", "MATCH (n:A) RETURN min([n, 1])")
    }

    @Test
    fun `two nodes of equal properties are told apart where the value keeps their identity, and a property of one is data`() {
        SqliteStore().use { store ->
            store.run(nodes)
            listOf(
                "$pair RETURN n = m" to listOf(false, false, false), "$pair RETURN [n] = [m]" to listOf(false, false, false),
                "$pair RETURN {a: n} IN [{a: m}]" to listOf(false, false, false), "$pair RETURN [n, 1] <> [m, 1]" to listOf(true, true, true),
                "MATCH (n:A) WITH n, n AS m RETURN {a: n} = {a: m}" to listOf(true, true, true),
                "MATCH (n:A) RETURN count(DISTINCT n)" to listOf(3L), "MATCH (n:A) RETURN count(DISTINCT {a: n})" to listOf(3L),
                "MATCH (n:A) WITH DISTINCT coalesce(n, n) AS r RETURN count(*)" to listOf(3L),
                // coalesce() of nodes a DISTINCT or a grouping keys is the node, in a RETURN too, as in a WITH.
                "MATCH (n:A) RETURN DISTINCT coalesce(n, n) AS r" to listOf(mapOf("name" to "x"), mapOf("name" to "x"), mapOf("name" to "x")),
                "MATCH (n:A) RETURN coalesce(n, n) AS k, count(*) AS c" to List(3) { listOf(mapOf("name" to "x"), 1L) },
                // And where a query of a UNION without ALL gives it, in a statement's own RETURN or a COUNT { … }'s.
                "MATCH (n:A) RETURN n AS r UNION MATCH (n:A) RETURN coalesce(n, n) AS r" to List(3) { mapOf("name" to "x") },
                "MATCH (n:A) RETURN coalesce(n, n) AS r, 1 AS k UNION MATCH (n:A) RETURN n AS r, 1 AS k" to List(3) { listOf(mapOf("name" to "x"), 1L) },
                "MATCH (n:A) WITH collect(n) AS l RETURN COUNT { UNWIND l AS x RETURN coalesce(x, x) AS r UNION UNWIND l AS x RETURN x AS r }" to listOf(3L),
                "MATCH (n:A) WITH [n] AS k, count(*) AS c RETURN c" to listOf(1L, 1L, 1L),
                // A property of a node a form keeps no identity of, bound alone, is data: compared, kept once and grouped as any.
                "MATCH (n:A) WITH head(collect(n)) AS h RETURN h.name = 'x'" to listOf(true), "MATCH (n:A) WITH head(collect(n)) AS h WHERE h.name = 'x' RETURN count(*)" to listOf(1L),
                "MATCH (n:A) WITH head(collect(n)) AS h RETURN DISTINCT h.name" to listOf("x"), "MATCH (n:A) WITH last(collect(n)) AS h RETURN h.name AS k, count(*) AS c" to listOf(listOf("x", 1L)),
                "MATCH (n:A) WITH coalesce(head(collect(n)), null) AS h RETURN h.name ORDER BY h.name" to listOf("x"),
                // Beside a number, a text or a truth value, which no node is equal to, as on Neo4j.
                "MATCH (n:A) UNWIND [n, 1] AS x WITH x WHERE x = 1 RETURN count(*)" to listOf(3L), "MATCH (n:A) RETURN coalesce(n, n) = 'x'" to listOf(false, false, false),
            ).forEach { (cypher, expected) -> assertEquals(expected, rows(store.table(cypher)), cypher) }
        }
    }

    @Test
    fun `a node and a relationship are ordered by their ids, and a path is counted by its relationships too`() {
        SqliteStore().use { store ->
            store.run("CREATE (:A {name: 'c'}), (:A {name: 'b'}), (:A {name: 'a'})")
            assertEquals(listOf("c", "b", "a"), rows(store.table("MATCH (n:A) RETURN n.name ORDER BY n")))
            assertEquals(listOf("a", "b", "c"), rows(store.table("MATCH (n:A) WITH n ORDER BY n DESC RETURN n.name")))
            assertEquals(listOf("c", "b"), rows(store.table("MATCH (n:A) RETURN n.name ORDER BY n LIMIT 2")))
            // A node an OPTIONAL MATCH didn't find is last, as Neo4j orders null.
            assertEquals(listOf("c", "b", "a", "z"), rows(store.table("UNWIND ['z', 'a', 'b', 'c'] AS k OPTIONAL MATCH (n:A {name: k}) RETURN k ORDER BY n")))
            store.run("MATCH (n) DETACH DELETE n")
            store.run("CREATE (a:A {name: 'x'}), (b:A {name: 'y'}), (a)-[:R {w: 3}]->(b), (a)-[:R {w: 2}]->(b), (a)-[:R {w: 1}]->(b)")
            assertEquals(listOf(3L, 2L, 1L), rows(store.table("MATCH ()-[r:R]->() RETURN r.w ORDER BY r")))
            assertEquals(listOf(3L), rows(store.table("MATCH p = ()-[:R]->() RETURN count(DISTINCT p)")))
            assertEquals(listOf(listOf(1L, 3L)), rows(store.table("MATCH p = ()-[:R]->() RETURN count(DISTINCT nodes(p)), count(DISTINCT p)")))
            assertEquals(listOf(0L), rows(store.table("OPTIONAL MATCH p = ()-[:NONE]->() RETURN count(DISTINCT p)")))
        }
    }
}
