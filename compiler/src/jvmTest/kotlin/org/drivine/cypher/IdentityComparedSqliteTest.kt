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
 * identity, not its properties. Where a form kept only a node's properties (`coalesce(n, n)`, `[x IN [1] | n]`,
 * `n {.*, s: n}`, `reduce()`), two nodes with equal properties compared as equal and DISTINCT, a grouping and UNION took them as
 * one: each is refused by name on every SQL store. A node or a relationship alone, `head()`, `last()` or an item of a list of
 * them alone, which is the one it takes by its id, or a list or a map that keeps its identity, gives Neo4j 2026.11.0's rows on
 * SQLite, ordered by its id, and a path is counted by its nodes and its relationships. `<`, `<=`, `>` and `>=` order two nodes,
 * two relationships or two lists of either alone by their ids, as Neo4j 2026.11.0 does, and refuse any other value that holds one.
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
    private val orderCompared = "<, <=, > or >= of a value that holds a node or a relationship, or may hold one, is not compiled to SQL yet " +
        "(liberation-data/drivine-cypher-spec#931): Neo4j orders a node or a relationship by its id; compare id(n) < id(m), " +
        "or the nodes or the relationships themselves, n < m, or lists of them alone, [n] < [m]."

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
            "Nodes and relationships compared by <, <=, > and >= by their ids",
        )
        val spec = CypherSpec.load("writes.yaml").let { it.copy(cases = it.cases.filter { case -> case.name in names }) }
        assertEquals(names, spec.cases.map { it.name }.toSet())
        var steps = 0
        spec.cases.forEach { case ->
            SqliteStore().use { store ->
                spec.copy(cases = listOf(case)).tests("sqlite", before = {}) { step -> steps++; rows(store.table(step.cypher, step.parameters)) }.forEach { it.executable.execute() }
            }
        }
        assertTrue(steps >= 100, "$steps")
    }

    @Test
    fun `a form that keeps only a node's properties is refused where it is compared, on every store`() {
        val forms = listOf("coalesce(%s, [%s])", "[x IN [1] | %s]", "%s {.*, s: %s}", "reduce(a = null, x IN [%s] | x)", "coalesce([%s], [%s])")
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
            compared, "$pair RETURN coalesce(n, n) = m", "$pair RETURN [coalesce(n, n)] = [m]", "$pair RETURN m IN [coalesce(n, n)]",
            "MATCH (n:A) WITH reduce(a = null, x IN [n] | x) AS h, n RETURN h = n", "$pair RETURN CASE coalesce(n, n) WHEN coalesce(m, m) THEN 1 END",
            "MATCH (n:A) UNWIND [[n]] AS l WITH l, [n] AS k RETURN l = k", "MATCH ()-[r]->(), ()-[s]->() RETURN coalesce(r, r) = coalesce(s, s)",
        )
        assertRefused(
            keyed, "MATCH (n:A) UNWIND [[n]] AS l WITH DISTINCT l RETURN count(*)", "MATCH (n:A) WITH [x IN [1] | n] AS h RETURN DISTINCT h",
            "MATCH (n:A) RETURN DISTINCT n.name, [x IN [1] | n]", "MATCH (n:A) RETURN DISTINCT collect(coalesce(n, n))",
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

    @Test
    fun `head(), last() and an item of a list of nodes or relationships alone are the one they take, by its id, on every store`() {
        // Compiled on every store: compared, kept once, grouped, put together by UNION and ordered as the node is.
        listOf(
            "$pair RETURN head([n]) = head([m])", "$pair RETURN last([n]) <> m", "$pair RETURN head([n]) IN [last([m])]", "$pair RETURN [head([n])] = [m]",
            "MATCH (n:A) RETURN count(DISTINCT head([n]))", "MATCH (n:A) RETURN DISTINCT last([n]) AS r", "MATCH (n:A) WITH head([n]) AS k, count(*) AS c RETURN c",
            "MATCH (n:A) RETURN head([n]) AS r UNION MATCH (n:A) RETURN n AS r", "MATCH (n:A) CALL (n) { RETURN head([n]) AS x UNION RETURN n AS x } RETURN count(*)",
            "MATCH (n:A) RETURN n AS r UNION MATCH (n:A) RETURN head(collect(n)) AS r", "MATCH (n:A) RETURN head(collect(n)) = last(collect(n))",
            "MATCH (n:A) RETURN collect(n)[0] = collect(n)[1]", "MATCH (n:A) RETURN n.name ORDER BY head([n])", "MATCH (n:A) WITH collect(n) AS l RETURN l[0] < l[1]",
            "MATCH p = ()-[r]->() RETURN count(DISTINCT head(relationships(p))), head(nodes(p)) = last(nodes(p))", "MATCH ()-[r]->(), ()-[s]->() RETURN head([r]) = head([s])",
        ).forEach { cypher -> compilers.forEach { compiler -> compiler.compile(cypher) } }
        // min() and max() of one are refused still, as of the node itself.
        assertRefused(ordered, "MATCH (n:A) RETURN min(head([n]))", "MATCH (n:A) RETURN max(last(collect(n)))")
        SqliteStore().use { store ->
            store.run(nodes)
            listOf(
                "$pair RETURN head([n]) = head([m])" to listOf(false, false, false), "$pair RETURN last([n]) IN [head([m])]" to listOf(false, false, false),
                "MATCH (n:A) WITH n, n AS m RETURN head([n]) = last([m])" to listOf(true, true, true),
                "MATCH (n:A) RETURN count(DISTINCT head([n]))" to listOf(3L), "MATCH (n:A) RETURN size(collect(DISTINCT last([n])))" to listOf(3L),
                "MATCH (n:A) WITH DISTINCT head([n]) AS r RETURN count(*)" to listOf(3L), "MATCH (n:A) WITH last([n]) AS k, count(*) AS c RETURN c" to listOf(1L, 1L, 1L),
                "MATCH (n:A) RETURN head([n]) AS r UNION MATCH (n:A) RETURN head([n]) AS r" to List(3) { mapOf("name" to "x") },
                // Of collect() in the same query, worked out first, and of a list a WITH binds.
                "MATCH (n:A) RETURN head(collect(n)) = last(collect(n))" to listOf(false), "MATCH (n:A) RETURN collect(n)[0] = collect(n)[1]" to listOf(false),
                "MATCH (n:A) RETURN n AS r UNION MATCH (n:A) RETURN head(collect(n)) AS r" to List(3) { mapOf("name" to "x") },
                "MATCH (n:A) CALL (n) { RETURN {x: n} AS m UNION RETURN {x: head(collect(n))} AS m } RETURN count(*)" to listOf(3L),
                "MATCH (n:A) WITH collect(n) AS l MATCH (m:A) WHERE head(l) = m RETURN count(*)" to listOf(1L),
                "MATCH (n:A) WITH collect(n) AS l MATCH (m:A) WHERE last(l) <> m RETURN count(*)" to listOf(2L),
                "MATCH (n:A) WITH collect(n) AS l UNWIND range(0, 2) AS i RETURN count(DISTINCT l[i])" to listOf(3L),
                "MATCH (n:A) WITH collect(n) AS l UNWIND l AS m RETURN count(DISTINCT head(l)), count(DISTINCT last(l))" to listOf(listOf(1L, 1L)),
                "MATCH (n:A) WITH head(collect(n)) AS h, n RETURN h = n" to listOf(true, true, true), "MATCH (n:A) WITH head(collect(n)) AS h RETURN h.name" to listOf("x"),
                "MATCH (n:A) RETURN toString(head(collect(n))), labels(last(collect(n)))" to listOf(listOf("(:A)", listOf("A"))),
                // Null: a list of a node an OPTIONAL MATCH didn't find, collect() of none, and an empty list.
                "MATCH (n:A) OPTIONAL MATCH (z:Zed) RETURN count(DISTINCT head([z, n])), count(DISTINCT last([z, n]))" to listOf(listOf(0L, 3L)),
                "OPTIONAL MATCH (z:Zed) WITH [z] AS l MATCH (n:A) RETURN head(l) = n" to listOf(null, null, null),
                "OPTIONAL MATCH (z:Zed) RETURN head(collect(z)), last(collect(z)), collect(z)[0]" to listOf(listOf(null, null, null)),
                "MATCH (n:A) RETURN head([]) = n" to listOf(null, null, null), "RETURN head([]) IS NULL" to listOf(true),
            ).forEach { (cypher, expected) -> assertEquals(expected, rows(store.table(cypher)), cypher) }
            store.run("MATCH (n) DETACH DELETE n")
            store.run("CREATE (a:A {name: 'x'})-[:R {w: 1}]->(b:A {name: 'x'}), (a)-[:R {w: 1}]->(b)")
            listOf(
                "MATCH p = ()-[:R]->() RETURN count(DISTINCT head(relationships(p))), count(DISTINCT head(nodes(p)))" to listOf(listOf(2L, 1L)),
                "MATCH p = ()-[:R]->() RETURN head(nodes(p)) = last(nodes(p))" to listOf(false, false),
                "MATCH ()-[r:R]->(), ()-[s:R]->() WHERE id(r) < id(s) RETURN head([r]) = head([s])" to listOf(false),
                "MATCH ()-[r:R]->() WITH head([r]) AS k, count(*) AS c RETURN c" to listOf(1L, 1L),
            ).forEach { (cypher, expected) -> assertEquals(expected, rows(store.table(cypher)), cypher) }
            store.run("MATCH (n) DETACH DELETE n")
            store.run("CREATE (:A {name: 'c'}), (:A {name: 'b'}), (:A {name: 'a'})")
            assertEquals(listOf("c", "b", "a"), rows(store.table("MATCH (n:A) RETURN n.name ORDER BY head([n])")))
            assertEquals(listOf("a", "b", "c"), rows(store.table("MATCH (n:A) RETURN n.name ORDER BY last([n]) DESC")))
            assertEquals(listOf("a", "b", "c"), rows(store.table("MATCH (n:A) WITH collect(n) AS l UNWIND range(0, 2) AS i WITH l[i] AS x ORDER BY x DESC RETURN x.name")))
        }
    }

    @Test
    fun `head(), last() and an item of a list of nodes or relationships the statement deleted are still one, by its id, as a variable's is`() {
        val deletedNode = "A node the statement deleted has no properties or labels to read, as in Neo4j: its id is"
        val deletedRelationship = "A relationship the statement deleted has no properties to read, as in Neo4j: its id is"
        val after = "MATCH (n:A) WITH collect(n) AS l MATCH (m:A) DETACH DELETE m"
        val afterR = "MATCH ()-[r:R]->() WITH collect(r) AS l MATCH ()-[s:R]->() DELETE s"
        listOf("$after RETURN head(l) IS NULL, labels(last(l))", "$afterR RETURN type(head(l)), l[0] IS NULL")
            .forEach { cypher -> compilers.forEach { compiler -> compiler.compile(cypher) } }
        SqliteStore().use { store ->
            listOf(
                // Not null, as the node a variable binds isn't: its row is gone, the id the list holds is not.
                "$after RETURN [head(l) IS NULL, last(l) IS NULL, l[0] IS NULL, l[5] IS NULL]" to List(2) { listOf(false, false, false, true) },
                "$after RETURN [id(head(l)) = id(l[0]), head(l) = l[0], head(l) = last(l)], count(DISTINCT head(l))" to listOf(listOf(listOf(true, true, false), 1L)),
                "$after RETURN head(l), l[1]" to List(2) { listOf(emptyMap<String, Any>(), emptyMap<String, Any>()) },
                "MATCH (n:A) DETACH DELETE n RETURN head(collect(n)) IS NULL, collect(n)[0] IS NULL" to listOf(listOf(false, false)),
                "$afterR RETURN [head(l) IS NULL, l[0] IS NULL, l[9] IS NULL], type(l[9])" to List(2) { listOf(listOf(false, false, true), null) },
                // One the statement deleted not, read as before.
                "MATCH (n:A) WITH collect(n) AS l MATCH (m:A) WHERE id(m) = id(head(l)) DETACH DELETE m RETURN last(l).name" to listOf("x"),
            ).forEach { (cypher, expected) ->
                store.run("MATCH (n) DETACH DELETE n")
                store.run("CREATE (a:A {name: 'x'})-[:R {w: 1}]->(b:A {name: 'x'}), (a)-[:R {w: 2}]->(b)")
                assertEquals(expected, rows(store.table(cypher)), cypher)
            }
            // Its properties, its labels and a relationship's type fail by name, as Neo4j fails them, where they were null.
            listOf(
                "$after RETURN head(l).name" to deletedNode, "$after RETURN labels(last(l))" to deletedNode, "$after RETURN l[0].name" to deletedNode,
                "$afterR RETURN type(head(l))" to deletedRelationship, "$afterR RETURN last(l).w" to deletedRelationship,
            ).forEach { (cypher, message) ->
                store.run("MATCH (n) DETACH DELETE n")
                store.run("CREATE (a:A {name: 'x'})-[:R {w: 1}]->(b:A {name: 'x'}), (a)-[:R {w: 2}]->(b)")
                val failure = runCatching { store.table(cypher) }.exceptionOrNull()
                assertTrue(failure?.message?.contains(message) == true, "$cypher: $failure")
            }
        }
    }

    @Test
    fun `a write through head(), last() or an item of a list of nodes or relationships acts on the one it takes, and a parameter's map is no node`() {
        val ordered = "MATCH (n:A) WITH n ORDER BY n.k WITH collect(n) AS l"
        val orderedR = "MATCH ()-[r:R]->() WITH r ORDER BY r.w WITH collect(r) AS l"
        val left = "WITH DISTINCT 1 AS one MATCH (n:A) RETURN n.k ORDER BY n.k"
        val writes = listOf(
            "$ordered DELETE l[2] $left" to listOf(1L, 2L), "$ordered DETACH DELETE head(l) $left" to listOf(2L, 3L), "$ordered DETACH DELETE l[1] $left" to listOf(1L, 3L),
            "$ordered UNWIND l AS x DETACH DELETE last(l) $left" to listOf(1L, 2L),
            "$orderedR DELETE last(l) WITH DISTINCT 1 AS one MATCH ()-[r:R]->() RETURN r.w" to listOf(1L),
            "$ordered FOREACH (x IN [head(l), last(l)] | SET x.y = x.k) WITH DISTINCT 1 AS one MATCH (n:A) RETURN n.y ORDER BY n.k" to listOf(1L, null, 3L),
            "$ordered WITH head(l) AS h, last(l) AS t CREATE (h)-[:Q]->(t) WITH DISTINCT 1 AS one MATCH (a)-[:Q]->(b) RETURN [a.k, b.k]" to listOf(listOf(1L, 3L)),
            "$ordered WITH l[1] AS h, last(l) AS t MERGE (h)-[:Q]->(t) WITH DISTINCT 1 AS one MATCH (a)-[:Q]->(b) RETURN [a.k, b.k]" to listOf(listOf(2L, 3L)),
            "$ordered MATCH (m:A {k: 1}) SET m += last(l) RETURN m.k" to listOf(3L), "$ordered MATCH (m:A {k: 1}) SET m = l[1] RETURN m.k" to listOf(2L),
            "$ordered CREATE (c:C {k: last(l).k}) SET c.j = head(l).k RETURN [c.k, c.j]" to listOf(listOf(3L, 1L)),
            "$ordered UNWIND l AS m RETURN count(head(l)), count(l[5]), size(collect(DISTINCT l[0]))" to listOf(listOf(3L, 0L, 1L)),
        )
        writes.forEach { (cypher, _) -> compilers.forEach { compiler -> compiler.compile(cypher) } }
        val parameters = mapOf("list" to listOf(mapOf("name" to "x"), mapOf("name" to "x")))
        SqliteStore().use { store ->
            val seed = "CREATE (a:A {name: 'x', k: 1})-[:R {w: 1}]->(b:A {name: 'x', k: 2}), (a)-[:R {w: 2}]->(b), (:A {name: 'x', k: 3})"
            writes.forEach { (cypher, expected) ->
                store.run("MATCH (n) DETACH DELETE n")
                store.run(seed)
                assertEquals(expected, rows(store.table(cypher)), cypher)
            }
            // A node is no property's value, read from a list by its id too, as in Neo4j.
            listOf("$ordered MATCH (m:A {k: 1}) SET m.p = head(l)", "$ordered CREATE (:C {p: l[1]})").forEach { cypher ->
                val failure = runCatching { store.table(cypher) }.exceptionOrNull()
                assertTrue(failure?.message?.contains("A property is a number, a text, a truth value, a temporal value or a list of them") == true, "$cypher: $failure")
            }
            // A parameter's maps, which equal properties make equal, as Neo4j compares maps, are no nodes.
            listOf(
                "RETURN [head(${'$'}list) = last(${'$'}list), head(${'$'}list) IN ${'$'}list], count(DISTINCT head(${'$'}list))" to listOf(listOf(listOf(true, true), 1L)),
                "MATCH (n:A {k: 1}) RETURN [head(${'$'}list) = n, ${'$'}list[0] = n, n IN ${'$'}list]" to listOf(listOf(false, false, false)),
                "UNWIND ${'$'}list AS r WITH DISTINCT head([r]) AS h RETURN count(*)" to listOf(1L),
                "UNWIND ${'$'}list AS r WITH head([r]) AS h, count(*) AS c RETURN [c, h.name]" to listOf(listOf(2L, "x")),
            ).forEach { (cypher, expected) ->
                compilers.forEach { compiler -> compiler.compile(cypher, parameters) }
                assertEquals(expected, rows(store.table(cypher, parameters)), cypher)
            }
        }
    }

    @Test
    fun `two nodes, two relationships and two lists of either alone are ordered by their ids, and any other value holding one is refused`() {
        // Refused on every store: a list or a map that holds a node among other values, a list of lists, a path, a node beside a
        // relationship, a value that keeps no identity, and a list of nodes beside a list of other values.
        assertRefused(
            orderCompared, "$pair RETURN [n, 1] < [m, 2]", "$pair RETURN [1, n] <= [1, m]", "$pair RETURN {a: n} > {a: m}", "$pair RETURN [[n]] >= [[m]]",
            "$pair RETURN coalesce(n, n) < m", "$pair RETURN [n] < [1]", "MATCH (n:A) RETURN [n] < []", "MATCH (n:A), ()-[r]->() RETURN n < r",
            "$pair AND [n, 1] < [m, 1] RETURN count(*)", "MATCH (n:A) WITH collect([n, 1]) AS l RETURN l[0] < l[1]",
            "MATCH (n:A) WITH [x IN [1] | n] AS l, n RETURN l < [n]",
        )
        listOf("$pair RETURN n < m", "$pair RETURN [n] >= [m]", "MATCH (n:A) RETURN n < 1, 'a' > n, [n] < 1, n < null, n < date('2020-01-01')", "MATCH ()-[r]->(), ()-[s]->() RETURN r <= s, [r] > [s]")
            .forEach { cypher -> compilers.forEach { compiler -> compiler.compile(cypher) } }
        SqliteStore().use { store ->
            store.run("CREATE (a:A {name: 'x'})-[:R {w: 1}]->(b:A {name: 'x'}), (a)-[:R {w: 1}]->(b)")
            listOf(
                "$pair RETURN [n < m, n <= m, n > m, n >= m]" to listOf(listOf(true, true, false, false)),
                "MATCH (n:A) WITH n, n AS m RETURN [n < m, n <= m, n > m, n >= m]" to List(2) { listOf(false, true, false, true) },
                "$pair RETURN [[n] < [m], [n] <= [m], [n] > [m], [head([n])] < [head([m])], head([n]) < last([m])]" to listOf(listOf(true, true, false, true, true)),
                "MATCH (n:A) WITH n, n AS m RETURN [[n] < [m], [n] <= [m]]" to List(2) { listOf(false, true) },
                "$pair RETURN [n < 1, 1 < n, n < 'a', [n] < 1, n < null]" to listOf(listOf(null, null, null, null, null)),
                "MATCH (n:A), (m:A) WHERE n < m RETURN count(*)" to listOf(1L), "MATCH (n:A), (m:A) WHERE [n] >= [m] RETURN count(*)" to listOf(3L),
                "MATCH (n:A), (m:A) WHERE NOT (n > m) RETURN count(*)" to listOf(3L),
                "MATCH (n:A) WITH n ORDER BY id(n) WITH collect(n) AS l RETURN [head(l) < last(l), l < l, l <= l]" to listOf(listOf(true, false, true)),
                "OPTIONAL MATCH (z:Zed) MATCH (n:A) RETURN [z < n, [z] < [n]]" to List(2) { listOf(null, null) },
                "MATCH ()-[r:R]->(), ()-[s:R]->() WHERE id(r) < id(s) RETURN [r < s, r >= s, [r] < [s]]" to listOf(listOf(true, false, true)),
                // A property of a node is data, ordered as any.
                "$pair RETURN [n.name] < [m.name], n.name <= m.name" to listOf(listOf(false, true)),
            ).forEach { (cypher, expected) -> assertEquals(expected, rows(store.table(cypher)), cypher) }
        }
    }
}
