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
 * identity, not its properties. Where a form kept only a node's properties (`coalesce(n, n)`, `n {.*, s: n}`,
 * `reduce()`), two nodes with equal properties compared as equal and DISTINCT, a grouping and UNION took them as
 * one: each is refused by name on every SQL store. A node or a relationship alone, `head()`, `last()` or an item of a list of
 * them alone, which is the one it takes by its id, or a list or a map that keeps its identity, gives Neo4j 2026.11.0's rows on
 * SQLite, ordered by its id, and a path is counted by its nodes and its relationships. `<`, `<=`, `>` and `>=` order two nodes,
 * two relationships or two lists of either alone by their ids, as Neo4j 2026.11.0 does, and refuse any other value that holds one.
 * `tail()`, `reverse()` and a slice of a list of nodes or relationships alone are such a list of the ids they keep, and an item an
 * `UNWIND` binds of a list that keeps each one's identity keeps it, so they group, key, compare, order and are written by identity
 * too: openCypher's TCK Quantifier1 to Quantifier4 [9] group by `tail(relationships(p))`.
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

    private fun assertRefused(message: String, vararg statements: String, oracleOnly: Boolean = false) = statements.forEach { cypher ->
        compilers.filter { !oracleOnly || it is OracleCypherCompiler }.forEach { compiler ->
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
        val forms = listOf("coalesce(%s, [%s])", "%s {.*, s: %s}", "reduce(a = null, x IN [%s] | x)", "coalesce([%s], [%s])")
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
            "MATCH ()-[r]->(), ()-[s]->() RETURN coalesce(r, r) = coalesce(s, s)",
        )
        assertRefused(
            keyed, "MATCH (n:A) UNWIND [reduce(a = [], x IN [1] | a + [n])] AS l WITH DISTINCT l RETURN count(*)", "MATCH (n:A) WITH reduce(a = [], x IN [1] | a + [n]) AS h RETURN DISTINCT h",
            "MATCH (n:A) RETURN DISTINCT n.name, n {.*, s: n}", "MATCH (n:A) RETURN DISTINCT collect(coalesce(n, n))",
            "MATCH ()-[r]->() RETURN count(DISTINCT coalesce(r, r))",
        )
        // Ordered: any value that holds a node but a list of nodes or relationships alone, though it keeps its identity, as Neo4j orders it by
        // the node's id; min() and max() of a node too.
        assertRefused(ordered, "MATCH (n:A) RETURN n.name ORDER BY {a: n}", "MATCH (n:A) RETURN n.name ORDER BY [n, 1]",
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
                // An item unwound of a list that keeps the identity of each node it holds keeps it too.
                "MATCH (n:A) UNWIND [[n]] AS l WITH l, [n] AS k RETURN l = k" to listOf(true, true, true), "MATCH (n:A) UNWIND [[n]] AS l WITH DISTINCT l RETURN count(*)" to listOf(3L),
                "MATCH (n:A) WITH collect([n]) AS ls UNWIND ls AS l RETURN count(DISTINCT l)" to listOf(3L),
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
            // A list of nodes alone by their ids, item by item, as Neo4j 2026.11.0 orders [n] (writes.yaml's "Nodes ordered by their identity").
            assertEquals(listOf("c", "b", "a"), rows(store.table("MATCH (n:A) RETURN n.name ORDER BY [n]")))
            assertEquals(listOf("a", "b", "c"), rows(store.table("MATCH (n:A) RETURN n.name ORDER BY [n] DESC")))
            assertEquals(listOf(listOf("c", "b", "a"), listOf("b", "a"), listOf("a")),
                rows(store.table("MATCH (n:A) WITH n ORDER BY id(n) WITH collect(n) AS l UNWIND range(0, 2) AS i WITH l[i..] AS t ORDER BY t RETURN [x IN t | x.name]")))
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

    @Test
    fun `tail(), reverse(), a slice and an item of relationships(p), nodes(p) or collect(n) keep each one's identity, so two of equal properties stay apart`() {
        // Two paths alike but for their ids: each relationship and each node has the properties of every other of its kind.
        val graph = "CREATE (s:S), (s)-[:R {w: 1}]->(:A {name: 'x'})-[:R {w: 1}]->(:A {name: 'x'}), (s)-[:R {w: 1}]->(:A {name: 'x'})-[:R {w: 1}]->(:A {name: 'x'})"
        val paths = "MATCH p = (:S)-[:R*2]->()"
        val pairs = "MATCH p = (:S)-[:R*2]->(), q = (:S)-[:R*2]->() WHERE id(last(nodes(p))) < id(last(nodes(q)))"
        val collected = "MATCH (s:S)-[:R]->(a)-[:R]->(b) WITH a ORDER BY id(a) WITH collect(a) AS l"
        val forms = listOf(
            "tail(relationships(p))", "relationships(p)[1..]", "relationships(p)[-1..]", "reverse(relationships(p))", "relationships(p)[1]", "relationships(p)[-1]",
            "tail(nodes(p))", "nodes(p)[1..]", "nodes(p)[1..3]", "reverse(nodes(p))", "nodes(p)[-1]", "nodes(p)[1]",
        )
        // Compiled on every store, where #931's walk refused them as a value that keeps no identity.
        forms.forEach { form ->
            listOf(
                "$paths WITH $form AS k, count(*) AS c RETURN k, c", "$paths RETURN DISTINCT $form AS k", "$paths RETURN count(DISTINCT $form)",
                "$pairs RETURN ${form} = ${form.replace("(p)", "(q)")}", "$paths RETURN toString($form)",
                "$paths RETURN $form AS k UNION MATCH p = (:S)-[:R*2]->() RETURN $form AS k",
            ).forEach { cypher -> compilers.forEach { compiler -> compiler.compile(cypher) } }
        }
        listOf("$collected RETURN tail(l) = l[1..], reverse(l)[0] = l[1]", "$collected WITH tail(l) AS k, count(*) AS c RETURN c", "$collected RETURN DISTINCT l[1..] AS k")
            .forEach { cypher -> compilers.forEach { compiler -> compiler.compile(cypher) } }
        // A list a form keeps no identity of, tailed or sliced, is refused still.
        assertRefused(keyed, "MATCH (n:A) WITH tail(reduce(a = [], x IN [1, 2] | a + [n])) AS k, count(*) AS c RETURN c", "MATCH (n:A) RETURN DISTINCT reduce(a = [], x IN [1, 2] | a + [n])[1..] AS k",
            "MATCH (n:A) RETURN count(DISTINCT reverse(reduce(a = [], x IN [1, 2] | a + [n])))")
        assertRefused(compared, "$pair RETURN tail(reduce(a = [], x IN [1, 2] | a + [n])) = tail(reduce(a = [], x IN [1, 2] | a + [m]))")
        // Ordered: a list of them alone by their ids, as the whole list is; a list a form keeps no identity of is refused still.
        assertRefused(ordered, "MATCH (n:A) RETURN 1 ORDER BY tail(reduce(a = [], x IN [1, 2] | a + [n]))", "MATCH (n:A) RETURN min(tail([n, n]))")
        SqliteStore().use { store ->
            store.run(graph)
            forms.forEach { form ->
                listOf(
                    "$paths WITH $form AS k, count(*) AS c RETURN c" to listOf(1L, 1L), "$paths WITH DISTINCT $form AS k RETURN count(*)" to listOf(2L),
                    "$paths RETURN count(DISTINCT $form)" to listOf(2L), "$pairs RETURN ${form} = ${form.replace("(p)", "(q)")}" to listOf(false),
                    "$paths RETURN $form = $form" to listOf(true, true),
                    "$paths RETURN $form AS k UNION MATCH p = (:S)-[:R*2]->() RETURN $form AS k" to null,
                ).forEach { (cypher, expected) -> rows(store.table(cypher)).let { got -> if (expected == null) assertEquals(2, got.size, cypher) else assertEquals(expected, got, cypher) } }
            }
            listOf(
                // As Neo4j 2026.11.0 writes a list of relationships or nodes, by type or labels (#899).
                "$paths RETURN toString(tail(relationships(p))), toString(relationships(p)[1..]), toString(reverse(relationships(p))), toString(relationships(p)[0])" to
                    List(2) { listOf("[[:R]]", "[[:R]]", "[[:R], [:R]]", "[:R]") },
                "$paths RETURN toString(tail(nodes(p))), toString(nodes(p)[0..1]), toString(nodes(p)[-1])" to List(2) { listOf("[(:A), (:A)]", "[(:S)]", "(:A)") },
                "$collected RETURN toString(tail(l)), toString(l[0..1]), toString(l[1])" to listOf(listOf("[(:A)]", "[(:A)]", "(:A)")),
                // Of collect(): tail() and a slice of it are the nodes they keep.
                "$collected RETURN [tail(l) = l[1..], tail(l) = l[0..1], reverse(l)[0] = l[1], reverse(l) = l, reverse(reverse(l)) = l, l[0] = l[1]]" to
                    listOf(listOf(true, false, true, false, true, false)),
                "$collected UNWIND [0, 1] AS i WITH l[i..i + 1] AS k, count(*) AS c RETURN c" to listOf(1L, 1L),
                "$collected UNWIND [0, 1] AS i WITH l[i] AS k, count(*) AS c RETURN c" to listOf(1L, 1L),
                "$collected UNWIND [0, 1] AS i RETURN count(DISTINCT l[i..]), count(DISTINCT tail(l)), count(DISTINCT l[i])" to listOf(listOf(2L, 1L, 2L)),
                // head() of a tail is the node it takes, by its id; its property is data.
                "$paths RETURN count(DISTINCT head(tail(nodes(p)))), count(DISTINCT head(tail(nodes(p))).name)" to listOf(listOf(2L, 1L)),
                "$paths WITH head(relationships(p)[1..]) AS k, count(*) AS c RETURN c" to listOf(1L, 1L),
                // Null and empty: a tail of a list of one is empty, and of null null.
                "MATCH p = (:S) RETURN tail(nodes(p)), tail(relationships(p)), nodes(p)[1..]" to listOf(listOf(emptyList<Any>(), emptyList<Any>(), emptyList<Any>())),
                "OPTIONAL MATCH p = (:Zed) RETURN tail(nodes(p)), reverse(relationships(p)), nodes(p)[1..]" to listOf(listOf(null, null, null)),
                "$paths WITH tail(relationships(p)) AS k RETURN [x IN k | x.w]" to List(2) { listOf(1L) },
                // Put together of the forms: concatenated, through a comprehension of the items themselves, and tailed again.
                "$paths WITH relationships(p) + tail(relationships(p)) AS k, count(*) AS c RETURN c" to listOf(1L, 1L),
                "$paths WITH [x IN tail(nodes(p)) | x] AS k, count(*) AS c RETURN c" to listOf(1L, 1L),
                "$collected WITH [x IN l | x][1..] AS k, count(*) AS c RETURN c" to listOf(1L),
                "$paths RETURN count(DISTINCT reverse(tail(relationships(p)))), count(DISTINCT tail(nodes(p))[0..1])" to listOf(listOf(2L, 2L)),
                // Collected, each list is one by its identity, and an item of the collected list the list it was.
                "$paths WITH tail(relationships(p)) AS v WITH collect(v) AS vs RETURN [vs[0] = vs[1], vs[0] = vs[0], vs[1] IN vs]" to listOf(listOf(false, true, true)),
                "$paths WITH collect(tail(nodes(p))) AS vs UNWIND vs AS v RETURN count(DISTINCT v)" to listOf(2L),
                "$paths WITH nodes(p) AS ns, nodes(p)[1..] AS v WITH collect(v) AS vs, collect(ns) AS nss RETURN [nss[0][1..] = vs[0], nss[1][1..] = vs[0]]" to listOf(listOf(true, false)),
                // Unwound from a list of such lists, each is its own, as it was.
                "$paths UNWIND [tail(relationships(p)), relationships(p)] AS t WITH DISTINCT t RETURN count(*)" to listOf(4L),
                "$paths UNWIND [tail(nodes(p)), nodes(p)[1..]] AS t RETURN count(DISTINCT t)" to listOf(2L),
                "$paths UNWIND [relationships(p)[1]] AS t WITH t, count(*) AS c RETURN c" to listOf(1L, 1L),
                // In: a relationship is in the tail of its own path alone (in two MATCHes, as one MATCH never binds a relationship twice).
                "MATCH p = (:S)-[:R*2]->() MATCH q = (:S)-[:R*2]->() RETURN count(CASE WHEN last(relationships(p)) IN tail(relationships(q)) THEN 1 END)" to listOf(2L),
                "MATCH p = (:S)-[:R*2]->() MATCH q = (:S)-[:R*2]->() RETURN count(CASE WHEN head(relationships(p)) IN tail(relationships(q)) THEN 1 END)" to listOf(0L),
                // Ordered by the ids it holds, item by item, as Neo4j orders a list of nodes (writes.yaml's "Nodes ordered by their identity").
                "$paths WITH p ORDER BY tail(nodes(p)) WITH collect(id(nodes(p)[1])) AS ids RETURN ids[0] < ids[1]" to listOf(true),
                "$paths WITH p ORDER BY nodes(p)[1..] DESC WITH collect(id(nodes(p)[1])) AS ids RETURN ids[0] > ids[1]" to listOf(true),
                "$paths WITH p ORDER BY reverse(relationships(p)) WITH collect(id(last(relationships(p)))) AS ids RETURN ids[0] < ids[1]" to listOf(true),
            ).forEach { (cypher, expected) -> assertEquals(expected, rows(store.table(cypher)), cypher) }
        }
    }

    @Test
    fun `openCypher's TCK Quantifier1 to Quantifier4, scenario 9, group by tail(relationships(p)) and give the TCK's rows on SQLite`() {
        val graph = """
            CREATE (s1:SRelationships), (s2:SNodes)
            CREATE (a:A {name: 'a'}), (b:B {name: 'b'})
            CREATE (aa:A {name: 'a'}), (ab:B {name: 'b'}), (ba:A {name: 'a'}), (bb:B {name: 'b'})
            CREATE (aaa:A {name: 'a'}), (aab:B {name: 'b'}), (aba:A {name: 'a'}), (abb:B {name: 'b'}),
                   (baa:A {name: 'a'}), (bab:B {name: 'b'}), (bba:A {name: 'a'}), (bbb:B {name: 'b'})
            CREATE (s1)-[:I]->(s2), (s2)-[:RA {name: 'a'}]->(a), (s2)-[:RB {name: 'b'}]->(b)
            CREATE (a)-[:RA {name: 'a'}]->(aa), (a)-[:RB {name: 'b'}]->(ab), (b)-[:RA {name: 'a'}]->(ba), (b)-[:RB {name: 'b'}]->(bb)
            CREATE (aa)-[:RA {name: 'a'}]->(aaa), (aa)-[:RB {name: 'b'}]->(aab), (ab)-[:RA {name: 'a'}]->(aba), (ab)-[:RB {name: 'b'}]->(abb),
                   (ba)-[:RA {name: 'a'}]->(baa), (ba)-[:RB {name: 'b'}]->(bab), (bb)-[:RA {name: 'a'}]->(bba), (bb)-[:RB {name: 'b'}]->(bbb)
        """.trimIndent()
        // The TCK's table: each list of relationships by the names of its relationships, and each quantifier's result.
        val lists = listOf("", "a", "aa", "aaa", "aab", "ab", "aba", "abb", "b", "ba", "baa", "bab", "bb", "bba", "bbb")
        val quantifiers = mapOf(
            "none" to { names: String -> 'a' !in names }, "single" to { names: String -> names.count { it == 'a' } == 1 },
            "any" to { names: String -> 'a' in names }, "all" to { names: String -> names.all { it == 'a' } },
        )
        quantifiers.forEach { (quantifier, result) ->
            val cypher = "MATCH p = (:SRelationships)-[*0..4]->(x) WITH tail(relationships(p)) AS relationships, COUNT(*) AS c " +
                "RETURN relationships, $quantifier(x IN relationships WHERE x.name = 'a') AS result"
            compilers.forEach { compiler -> compiler.compile(cypher) }
            SqliteStore().use { store ->
                store.run(graph)
                val got = rows(store.table(cypher)).map { row ->
                    row as List<*>
                    (row[0] as List<*>).joinToString("") { (it as Map<*, *>)["name"] as String } to row[1]
                }.sortedBy { it.first }
                assertEquals(lists.map { it to result(it) }, got, quantifier)
            }
        }
    }

    @Test
    fun `an item unwound keeps its own identity row by row, a number never read as the node of that id, and a value that is no list is its item`() {
        SqliteStore().use { store ->
            store.run(nodes)
            listOf(
                // k is m's id: a row that is a number is the number, compared, kept once and written as one, not the node of that id.
                "$pair WITH n, m, id(m) AS k UNWIND [n, k] AS x RETURN [count(CASE WHEN x = m THEN 1 END), count(CASE WHEN x IN [m] THEN 1 END), " +
                    "count(CASE WHEN x = n THEN 1 END), count(CASE WHEN x = k THEN 1 END), count(CASE WHEN toString(x) = toString(k) THEN 1 END)]" to listOf(listOf(0L, 0L, 3L, 3L, 3L)),
                "$pair WITH n, m, id(m) AS k UNWIND [n, k, m] AS x RETURN count(DISTINCT x)" to listOf(5L),
                "$pair WITH n, m, id(m) AS k UNWIND [n, k, m] AS x WITH x, count(*) AS c RETURN count(*)" to listOf(5L),
                "MATCH (n:A) UNWIND [[n], [id(n)]] AS x WITH DISTINCT x RETURN count(*)" to listOf(6L),
                "$pair WITH n, m, id(m) AS k UNWIND [[n], [k]] AS x RETURN count(CASE WHEN x = [m] THEN 1 END), count(CASE WHEN x = [k] THEN 1 END)" to listOf(listOf(0L, 3L)),
                // A value that is no list is one row, itself, and keeps its identity so: a map that holds a node, or the node.
                "MATCH (n:A) UNWIND {a: n} AS x RETURN x = {a: n}" to List(3) { true },
                "$pair UNWIND {a: n} AS x RETURN x = {a: m}" to List(3) { false },
                "MATCH (n:A) UNWIND CASE WHEN n.name = 'x' THEN n ELSE [n] END AS x RETURN count(DISTINCT x)" to listOf(3L),
                "MATCH (n:A) UNWIND CASE WHEN n.name = 'x' THEN {a: n} ELSE [n] END AS x WITH DISTINCT x RETURN count(*)" to listOf(3L),
                "MATCH (n:A) UNWIND CASE WHEN n.name = 'x' THEN {a: n} ELSE [n] END AS x WITH x, count(*) AS c RETURN c" to List(3) { 1L },
            ).forEach { (cypher, expected) -> assertEquals(expected, rows(store.table(cypher)), cypher) }
        }
    }

    @Test
    fun `a list of nodes alone is ordered item by item by their ids, a null item last and a shorter list first, past nine ids`() {
        SqliteStore().use { store ->
            store.run("UNWIND range(1, 25) AS i CREATE (:C {i: i})")
            val listed = "MATCH (n:C) WITH n ORDER BY id(n) WITH collect(n) AS l"
            listOf(
                "MATCH (n:C) RETURN n.i ORDER BY [n]" to (1L..25L).toList(), "MATCH (n:C) RETURN n.i ORDER BY tail([n, n]) DESC" to (25L downTo 1L).toList(),
                // [] < [a] < [a, b], and [a, null] after [a, b], as Neo4j orders lists.
                "$listed UNWIND [1, 3, 2, 0] AS i RETURN i ORDER BY l[0..i]" to listOf(0L, 1L, 2L, 3L),
                "$listed UNWIND [1, 3, 2, 0] AS i RETURN i ORDER BY reverse(l[0..i]) DESC" to listOf(3L, 2L, 1L, 0L),
                "$listed UNWIND range(0, 24) AS i RETURN i ORDER BY l[i..]" to (0L..24L).toList(),
                "MATCH (n:C {i: 1}) UNWIND [1, 2, 3] AS k OPTIONAL MATCH (m:C {i: k}) WHERE k > 1 RETURN k ORDER BY [n, m]" to listOf(2L, 3L, 1L),
                "MATCH (n:C {i: 1}) UNWIND [1, 2, 3] AS k OPTIONAL MATCH (m:C {i: k}) WHERE k > 1 RETURN k ORDER BY [n, m] DESC" to listOf(1L, 3L, 2L),
            ).forEach { (cypher, expected) -> assertEquals(expected, rows(store.table(cypher)), cypher) }
        }
    }

    @Test
    fun `a list of relationships tailed or sliced compares through collect(), and an item of a list of a node beside a number orders and keeps them apart`() {
        val graph = "CREATE (s:S), (s)-[:R {w: 1}]->(:A {name: 'x'})-[:R {w: 1}]->(:A {name: 'x'}), (s)-[:R {w: 1}]->(:A {name: 'x'})-[:R {w: 1}]->(:A {name: 'x'})"
        val paths = "MATCH p = (:S)-[:R*2]->() WITH p ORDER BY id(last(nodes(p)))"
        val collected = "MATCH (n:A) WITH n ORDER BY id(n) WITH collect(n) AS ns"
        val cases = listOf("tail(relationships(p))", "relationships(p)[1..]").map { form ->
            "$paths WITH $form AS v WITH collect(v) AS vs MATCH p = (:S)-[:R*2]->() WITH vs, p ORDER BY id(last(nodes(p))) RETURN [$form = vs[0], vs[0] = vs[1], $form IN vs]" to
                listOf(listOf(true, false, true), listOf(false, false, true))
        } + listOf(
            // Each node beside its id, a text and null: sixteen rows, ordered, the node before the text, the text before the number.
            "MATCH (n:A) UNWIND [n, id(n), 'a', null] AS x WITH x ORDER BY x RETURN count(*)" to listOf(16L),
            "$collected UNWIND [ns[2], id(ns[0]), ns[0], {k: 1}, ns[1], 'a', null] AS x RETURN [i IN range(0, 2) WHERE ns[i] = x], toString(x) ORDER BY x" to listOf(
                listOf(emptyList<Any>(), "{k: 1}"), listOf(listOf(0L), "(:A)"), listOf(listOf(1L), "(:A)"), listOf(listOf(2L), "(:A)"), listOf(emptyList<Any>(), "a"),
                listOf(emptyList<Any>(), "ID0"), listOf(emptyList<Any>(), null),
            ),
            "$collected UNWIND [ns[2], id(ns[0]), ns[0], ns[1], 'a', null] AS x RETURN toString(x) ORDER BY x DESC" to listOf(null, "ID0", "a", "(:A)", "(:A)", "(:A)"),
            // A node and the number that is its id stay apart, through + and tail() too.
            "$collected UNWIND tail(ns + [id(ns[1])]) AS x WITH DISTINCT x RETURN count(*)" to listOf(4L),
            "$collected UNWIND tail(ns + [id(ns[1])]) AS x RETURN count(CASE WHEN x = ns[1] THEN 1 END), count(CASE WHEN x = id(ns[1]) THEN 1 END)" to listOf(listOf(1L, 1L)),
            "$collected WITH ns + [id(ns[0])] AS v, ns RETURN [v = ns + [id(ns[0])], v = ns + [ns[0]], tail(v) = tail(ns) + [id(ns[0])], tail(v)[0] = ns[1], tail(v)[3] = ns[0]]" to
                listOf(listOf(true, false, true, true, false)),
            "$collected WITH ns + [id(ns[0])] AS v RETURN DISTINCT v" to null,
        )
        cases.forEach { (cypher, _) -> compilers.forEach { compiler -> compiler.compile(cypher) } }
        SqliteStore().use { store ->
            store.run(graph)
            val id0 = rows(store.table("MATCH (n:A) RETURN min(id(n))")).single().toString()
            cases.forEach { (cypher, expected) ->
                val got = rows(store.table(cypher))
                if (expected == null) assertEquals(1, got.size, cypher) else assertEquals(expected.map { if (it is List<*>) it.map { v -> if (v == "ID0") id0 else v } else if (it == "ID0") id0 else it }, got, cypher)
            }
        }
    }

    @Test
    fun `tail(), reverse(), + and a slice of a list of nodes beside values keep each item's identity at its place, and an unwound item of them orders by kind as Neo4j does`() {
        val collected = "MATCH (n:A) WITH n ORDER BY id(n) WITH collect(n) AS ns"
        val mixed = "[ns[0], 1, ns[1], null, [2], ns[2]]"
        SqliteStore().use { store ->
            // reverse() of a text calls drivine_reverse, which each library registers itself.
            store.register("drivine_reverse", object : org.sqlite.Function() {
                override fun xFunc() = result(value_text(0)?.reversed())
            }, 1)
            store.run(nodes)
            store.run("MATCH (a:A) WITH a ORDER BY id(a) LIMIT 1 MATCH (b:A) WHERE id(b) > id(a) CREATE (a)-[:R {w: 1}]->(b)")
            val equalTo = "[i IN range(0, size(l) - 1) | [j IN range(0, 3) WHERE l[i] = [ns[0], ns[1], ns[2], 1][j]]]"
            listOf<Pair<String, Any?>>(
                // Item by item: a node is the node at its place, a number the number, never the node at the next place or of that id.
                "$collected WITH ns, tail($mixed) AS l RETURN $equalTo" to listOf(listOf(listOf(3L), listOf(1L), emptyList<Any>(), emptyList(), listOf(2L))),
                "$collected WITH ns, reverse($mixed) AS l RETURN [l[0] = ns[2], l[1] = [2], l[2] IS NULL, l[3] = ns[1], l[4] = 1, l[5] = ns[0], l[5] = ns[1]]" to
                    listOf(listOf(true, true, true, true, true, true, false)),
                "$collected WITH ns, tail(tail([ns[0], 1, ns[1], null, ns[2]])) AS l RETURN [l[0] = ns[1], l[2] = ns[2], l[0] = ns[0]]" to listOf(listOf(true, true, false)),
                "$collected WITH ns, reverse(tail([ns[0], 1, ns[1], 7, ns[2]])) AS l RETURN [l[0] = ns[2], l[1] = 7, l[2] = ns[1], l[3] = 1]" to listOf(listOf(true, true, true, true)),
                "$collected WITH ns, [1] + ns AS l RETURN [l[0] = 1, l[1] = ns[0], l[3] = ns[2], l[1] = ns[1]]" to listOf(listOf(true, true, true, false)),
                "$collected WITH ns, ns + ns AS l RETURN [l[3] = ns[0], l[4] = ns[1], l[1] = ns[0]]" to listOf(listOf(true, true, false)),
                "$collected WITH ns, ([1, ns[1]] + ns)[1..4] AS l RETURN [l[0] = ns[1], l[1] = ns[0], l[2] = ns[1], l[0] = ns[0]]" to listOf(listOf(true, true, true, false)),
                "$collected WITH ns, reverse([ns[0], 1] + [ns[1]]) AS l RETURN [l[0] = ns[1], l[2] = ns[0], l[0] = ns[0]]" to listOf(listOf(true, true, false)),
                "$collected WITH ns, [ns[0], [1, ns[1]]] AS l RETURN [tail(l)[0][1] = ns[1], reverse(l)[0][1] = ns[1], reverse(l)[1] = ns[0]]" to listOf(listOf(true, true, true)),
                // Collected, and taken back by an index.
                "$collected WITH ns, collect(tail([1, ns[0], ns[1]])) AS c RETURN [c[0][0] = ns[0], c[0][1] = ns[1], c[0][0] = ns[1]]" to listOf(listOf(true, true, false)),
                "$collected UNWIND tail([ns[0], ns[1], 1]) + reverse([2, ns[2]]) AS x WITH ns, collect(x) AS c RETURN [c[0] = ns[1], c[1] = 1, c[2] = ns[2], c[3] = 2]" to
                    listOf(listOf(true, true, true, true)),
                "$collected UNWIND ([1, ns[1]] + [2, ns[0]])[1..] AS x RETURN [x = ns[1], x = ns[0]]" to listOf(listOf(true, false), listOf(false, false), listOf(false, true)),
                "$collected UNWIND [ns[0], 'a'] + [[ns[1]], []] AS x RETURN count(DISTINCT x)" to listOf(4L),
                // A row on which the list is a text: reverse() of it is the text reversed, equal to it and kept apart from the list.
                "$collected WITH ns, CASE WHEN size(ns) > 1 THEN 'ab' ELSE [ns[0]] END AS v RETURN reverse(v) = 'ba'" to listOf(true),
                "$collected UNWIND [1, 2] AS k WITH ns, CASE WHEN k = 1 THEN 'ab' ELSE [ns[0], 1] END AS v RETURN count(DISTINCT reverse(v)), collect(reverse(v) = 'ba')" to
                    listOf(listOf(2L, listOf(true, false))),
                "$collected UNWIND [1, 2] AS k WITH ns, CASE WHEN k = 1 THEN 'ab' ELSE [ns[0], 1] END AS v WITH reverse(v) AS r, count(*) AS c RETURN c" to listOf(1L, 1L),
                // Unwound of a list of a node, a relationship and values of each kind: Neo4j's order, a map, the nodes by their ids, the
                // relationship, a list, a temporal value, a text, a truth value, the numbers, NaN, then null; reversed descending.
                "$collected MATCH ()-[r]->() WITH ns, collect(r)[0] AS r UNWIND [ns[2], 1e300, r, {k: 1}, null, ns[0], 0.0 / 0.0, [1], date('2020-01-01'), 'a', true, -1e300, ns[1]] AS x " +
                    "RETURN [i IN range(0, 2) WHERE ns[i] = x][0], x = r, toString(x) ORDER BY x" to listOf(
                    listOf(null, false, "{k: 1}"), listOf(0L, false, "(:A)"), listOf(1L, false, "(:A)"), listOf(2L, false, "(:A)"), listOf(null, true, "[:R]"),
                    listOf(null, false, "[1]"), listOf(null, false, "2020-01-01"), listOf(null, false, "a"), listOf(null, false, "true"), listOf(null, false, "-1.0E300"),
                    listOf(null, false, "1.0E300"), listOf(null, false, "NaN"), listOf(null, null, null),
                ),
                "$collected UNWIND [ns[2], 1, ns[0], 'a', null, {k: 1}] AS x RETURN [i IN range(0, 2) WHERE ns[i] = x][0], toString(x) ORDER BY x DESC" to listOf(
                    listOf(null, null), listOf(null, "1"), listOf(null, "a"), listOf(2L, "(:A)"), listOf(0L, "(:A)"), listOf(null, "{k: 1}"),
                ),
                // A term after one that ties decides, null among them.
                "$collected UNWIND [ns[0], 1, null] AS x UNWIND [2, 1] AS y RETURN [toString(x), y] ORDER BY x, y" to
                    listOf(listOf("(:A)", 1L), listOf("(:A)", 2L), listOf("1", 1L), listOf("1", 2L), listOf(null, 1L), listOf(null, 2L)),
            ).forEach { (cypher, expected) -> assertEquals(expected, rows(store.table(cypher)), cypher) }
        }
        // On Oracle a number among them is ordered by its number keys, as any value of open kind is, where Oracle's JSON orders
        // one through a NUMBER, in which 1e200 and -1e200 are out of range (drivine-cypher-spec#309).
        val sql = OracleCypherCompiler("g").compile("MATCH (n:A) UNWIND [n, 1e200, -1e200] AS x RETURN x ORDER BY x").sql
        assertTrue(sql.substringAfterLast("ORDER BY").contains("RETURNING BINARY_DOUBLE NULL ON ERROR TYPE(STRICT)"), sql)
    }

    @Test
    fun `an item of a comprehension over a list that keeps each one's identity keeps its own, and an UNWIND of a + of nodes and values orders them`() {
        // Two :Start nodes, made first so their ids are the numbers the lists hold beside them, each a path of one and of two hops
        // through the same relationships: every tail of a path has a twin, the other :Start's.
        val graph = "CREATE (s1:Start {name: 'x'}), (s2:Start {name: 'x'}), (a:A {name: 'x'}), (b:A {name: 'x'}), (s1)-[:R {w: 1}]->(a), (s2)-[:R {w: 1}]->(a), (a)-[:R {w: 1}]->(b)"
        val starts = "MATCH (n:Start) WITH n ORDER BY id(n) WITH collect(n) AS ns, collect(id(n)) AS ids"
        val cases = listOf(
            "MATCH p = (:Start)-[:R*1..2]->() WITH tail(relationships(p)) AS v WITH collect(v) AS vs RETURN size([a IN vs WHERE a = vs[0]])" to listOf(2L),
            "MATCH p = (:Start)-[:R*1..2]->() WITH relationships(p)[1..] AS v WITH collect(v) AS vs RETURN size([a IN vs WHERE a = vs[0]])" to listOf(2L),
            "MATCH (n:Start) WITH collect(n) AS ns UNWIND ns + [1, 'a'] AS x WITH x ORDER BY x RETURN collect(x IS NULL)" to listOf(listOf(false, false, false, false)),
            "MATCH (n:Start) WITH collect(n) AS ns, collect(id(n)) AS ids WITH ns[0..1] + ids[0..1] + ns[1..] + ids[1..] AS l UNWIND tail(l) AS x RETURN count(DISTINCT x)" to listOf(3L),
            "MATCH (n:Start) WITH collect(n) AS ns, collect(id(n)) AS ids WITH reverse(ns + ids) AS l RETURN size([y IN l WHERE y = l[0]])" to listOf(1L),
            // The item of a comprehension, a quantifier and reduce() over such a list is the node or the number at its place, never the
            // node of that id, and what a comprehension gathers of them keeps each one's identity.
            "$starts WITH ns, ids, ns + ids AS l RETURN [size([y IN l WHERE y = ns[0]]), size([y IN l WHERE y = ids[0]]), size([y IN l WHERE y IN ns])]" to listOf(listOf(1L, 1L, 2L)),
            "$starts RETURN [single(y IN reverse(ns + ids) WHERE y = ns[1]), any(y IN tail(ids + ns) WHERE y = ids[0]), all(y IN ns[1..] + ids[1..] WHERE y <> ns[0])]" to
                listOf(listOf(true, false, true)),
            "$starts WITH ns, ids, [y IN ns + ids | y] AS m RETURN [m = ns + ids, m[2] = ids[0], m[0] = ns[0], m[0] = ns[1], [y IN m WHERE y <> ids[0]] = [ns[0], ns[1], ids[1]]]" to
                listOf(listOf(true, true, true, false, true)),
            "$starts UNWIND [[y IN ns + ids | y], [y IN ids + ns | y]] AS m RETURN count(DISTINCT m)" to listOf(2L),
            // A comprehension that gathers a node, of any list, gathers it by its identity: two of equal properties stay apart.
            "MATCH (n:Start), (m:Start) WHERE id(n) < id(m) RETURN [[x IN [1] | n] = [x IN [1] | m], [x IN [1, 2] | n][1..] = [n], tail([x IN [1, 2] | n]) = tail([x IN [1, 2] | m])]" to
                listOf(listOf(false, true, false)),
            "MATCH (n:Start) WITH [x IN [1] | n] AS h RETURN count(DISTINCT h)" to listOf(2L),
            "MATCH (n:Start) UNWIND [[x IN [1] | n]] AS l WITH DISTINCT l RETURN count(*)" to listOf(2L),
        )
        cases.forEach { (cypher, _) -> compilers.forEach { compiler -> compiler.compile(cypher) } }
        // reduce()'s step: its item is the node or the number at its place too. Oracle works the step out in a function given the row
        // as JSON, where a node the row holds is its properties, so a step that compares one is refused there by name, as before.
        val reduced = "$starts RETURN [reduce(c = 0, y IN ns + ids | c + CASE WHEN y = ns[0] THEN 10 WHEN y = ids[0] THEN 1 ELSE 0 END), " +
            "reduce(c = 0, y IN reverse(ids + ns) | c + CASE WHEN y = ns[1] THEN 10 WHEN y = ids[1] THEN 1 ELSE 0 END), reduce(c = 0, y IN tail(ns + ids) | c + CASE WHEN y = ns[0] THEN 1 ELSE 0 END)]"
        PostgresCypherCompiler("g").compile(reduced)
        assertRefused(compared, reduced, oracleOnly = true)
        // A step that reads no node of the row compiles on every store: a number that is a node's id is the number, not the node.
        val ownList = "$starts RETURN [reduce(c = 0, y IN ns + ids | c + CASE WHEN y = 1 THEN 1 ELSE 0 END), reduce(c = 0, y IN reverse(ids + ns) | c * 10 + CASE WHEN y = 2 THEN 1 ELSE 0 END)]"
        compilers.forEach { compiler -> compiler.compile(ownList) }
        SqliteStore().use { store ->
            // reverse() of a text calls drivine_reverse, which each library registers itself.
            store.register("drivine_reverse", object : org.sqlite.Function() {
                override fun xFunc() = result(value_text(0)?.reversed())
            }, 1)
            store.run(graph)
            assertEquals(listOf(1L, 2L), rows(store.table("MATCH (n:Start) RETURN id(n) ORDER BY id(n)")))
            cases.forEach { (cypher, expected) -> assertEquals(expected, rows(store.table(cypher)), cypher) }
            assertEquals(listOf(listOf(11L, 11L, 0L)), rows(store.table(reduced)), reduced)
            assertEquals(listOf(listOf(1L, 10L)), rows(store.table(ownList)), ownList)
        }
    }

    @Test
    fun `collect() of an item that keeps its identity leaves a null out of its identity as of its value, so each item stays at its place`() {
        val starts = "MATCH (n:Start) WITH n ORDER BY id(n) WITH collect(n) AS ns, collect(id(n)) AS ids"
        val cases = listOf(
            // ids are [1, 2]: a null left out of the value and kept in its identity put each node at the next item's place.
            "$starts UNWIND [null, ns[0], 1, null, ns[1]] AS y WITH ns, collect(y) AS c RETURN [c[0] = ns[0], c[1] = 1, c[2] = ns[1], c[2] = 1, size(c)]" to
                listOf(listOf(true, true, true, false, 3L)),
            "$starts UNWIND [null, ns[0], 1, null, ns[1]] AS y WITH ns, collect(y) AS c UNWIND c AS z RETURN [z = ns[0], z = ns[1], z = 1]" to
                listOf(listOf(true, false, false), listOf(false, false, true), listOf(false, true, false)),
            "$starts UNWIND [x IN [null, ns[0], 1, null, ns[1]] | [x]] AS y WITH ns, collect(y[0]) AS c RETURN [c[0] = ns[0], c[2] = ns[1], size(c)]" to listOf(listOf(true, true, 3L)),
            "$starts UNWIND [ns[0], null, ns[1], 1, ns[0]] AS y WITH ns, collect(DISTINCT y) AS c RETURN [c[0] = ns[0], c[1] = ns[1], c[2] = 1, size(c)]" to
                listOf(listOf(true, true, true, 3L)),
            "$starts UNWIND [0, 1, 2] AS k WITH ns, k ORDER BY k WITH ns, collect([null, ns[1], ns[0]][k]) AS c RETURN [c[0] = ns[1], c[1] = ns[0], size(c)]" to
                listOf(listOf(true, true, 2L)),
        )
        cases.forEach { (cypher, _) -> compilers.forEach { compiler -> compiler.compile(cypher) } }
        SqliteStore().use { store ->
            store.run("CREATE (:Start {name: 'x'}), (:Start {name: 'x'})")
            assertEquals(listOf(1L, 2L), rows(store.table("MATCH (n:Start) RETURN id(n) ORDER BY id(n)")))
            cases.forEach { (cypher, expected) -> assertEquals(expected, rows(store.table(cypher)), cypher) }
        }
    }

    @Test
    fun `an unwound item reads the identity of its list worked out once for the row, so its SQL grows by each operation's own, not by every read of the item`() {
        val starts = "MATCH (n:Start) WITH collect(n) AS ns, collect(id(n)) AS ids"
        // openCypher-shaped t1 of the #931 probe, Oracle hung on (its JSON_TABLEs, worked out again at each read of the item by
        // count(DISTINCT …)'s keys), with fewer and more operations: each added + or slice costs about the same.
        // From a list that is no list of nodes alone on, whose own identity the first + makes once.
        val lists = listOf("ns[0..1] + ids[0..1]", "ns[0..1] + ids[0..1] + ns[1..]", "ns[0..1] + ids[0..1] + ns[1..] + ids[1..]", "ns[0..1] + ids[0..1] + ns[1..] + ids[1..] + ns")
        val forms = listOf<(String) -> String>({ "$starts WITH $it AS l UNWIND tail(l) AS x RETURN count(DISTINCT x)" }, { "$starts UNWIND tail($it) AS x RETURN count(DISTINCT x)" })
        compilers.forEach { compiler ->
            forms.forEach { form ->
                val sizes = lists.map { compiler.compile(form(it)).sql.length }
                val steps = sizes.zipWithNext { a, b -> b - a }
                // Linear in the operations: no step past twice the least of them, nor the whole past a bound.
                assertTrue(steps.all { it < 2 * steps.min() + 2_000 } && sizes.last() < 160_000, "${compiler::class.simpleName}: ${form("l")}: $sizes")
            }
        }
        SqliteStore().use { store ->
            store.run("CREATE (:Start {name: 'x'}), (:Start {name: 'x'})")
            assertEquals(listOf(3L), rows(store.table(forms[0](lists[2]))))
            assertEquals(listOf(3L), rows(store.table(forms[1](lists[2]))))
        }
    }

    @Test
    fun `each operation that carries a list's identity, chained deeper, grows the compiled SQL by about its own size each time, on every store`() {
        val starts = "MATCH (n:Start) WITH collect(n) AS ns, collect(id(n)) AS ids"
        val operations = linkedMapOf<String, (String) -> String>(
            "slice" to { "($it)[0..]" }, "+" to { "$it + [1]" }, "+ nodes" to { "ns + $it" }, "tail" to { "tail($it)" }, "reverse" to { "reverse($it)" },
            "comprehension" to { "[y IN $it | y]" }, "filtered" to { "[y IN $it WHERE y IS NOT NULL]" }, "index" to { "[$it, [1]][0]" },
            "reduce" to { "reduce(a = [], y IN $it | a + [y])" }, "quantified" to { "[y IN $it WHERE any(z IN ns + [y] WHERE z = y)]" },
        )
        // Each operation alone, and all of them in turn, from either end of the list.
        val chains = operations.map { (name, op) -> name to List(5) { op } } +
            listOf("mixed" to operations.values.toList().take(5), "mixed, reversed" to operations.values.toList().takeLast(5).reversed())
        val consumers = listOf<(String) -> String>(
            { "$starts UNWIND $it AS x RETURN count(DISTINCT x)" },
            { "$starts WITH $it AS l UNWIND l AS x RETURN count(DISTINCT x)" },
            { "$starts RETURN size($it)" },
            { "$starts UNWIND [1, 2] AS k WITH collect($it) AS c UNWIND c[0] AS x RETURN count(DISTINCT x)" },
        )
        val wrong = mutableListOf<String>()
        compilers.forEach { compiler ->
            listOf("ns", "ns + ids").forEach { base ->
                chains.forEach { (name, ops) ->
                    consumers.forEachIndexed { c, consumer ->
                        // A depth refused by name is null: a refusal is no runaway.
                        val sizes = (1..5).map { depth ->
                            runCatching { compiler.compile(consumer(ops.take(depth).fold(base) { list, op -> op(list) })).sql.length }
                                .onFailure { if (it !is CompilerException) throw it }.getOrNull()
                        }
                        val steps = sizes.zipWithNext { a, b -> if (a != null && b != null) b - a else null }.drop(1).filterNotNull()
                        val linear = when (name) {
                            // An operation alone, after the first, which may make the list's identity, adds about as much each time.
                            in operations.keys - "quantified" -> steps.isEmpty() || steps.max() <= 1.6 * steps.min() + 3_000
                            // A comprehension that compares its items within one that does reads both the list and its identity, so
                            // it at most doubles, and is refused by name past CARRIED_ABOVE.
                            "quantified" -> sizes.zipWithNext { a, b -> a == null || b == null || b <= 2.6 * a }.all { it }
                            else -> true
                        }
                        if (!linear || sizes.any { it != null && it > 300_000 }) wrong += "${compiler::class.simpleName}: $base, $name, consumer $c: $sizes"
                    }
                }
            }
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    @Test
    fun `an item beside a node keys its numbers by their values, as one alone does, in a DISTINCT, a group, collect(DISTINCT …) and a UNION`() {
        // Two nodes of equal properties, so a node keyed by its properties would be one: each row of n below is one of them.
        val cases = listOf(
            "MATCH (n:Start) UNWIND [n, 1, 1.0] AS x WITH DISTINCT x RETURN count(*)" to listOf(3L),
            "MATCH (n:Start) UNWIND [n, 1, 1.0, 0.0, -0.0] AS x WITH x, count(*) AS c RETURN count(*)" to listOf(4L),
            "MATCH (n:Start) UNWIND [n, 1, 1.0, 0.0, -0.0] AS x RETURN size(collect(DISTINCT x))" to listOf(4L),
            "MATCH (n:Start) UNWIND [n, 1, 1.0] AS x RETURN [count(DISTINCT x), count(DISTINCT [x]), count(DISTINCT {a: x})]" to listOf(listOf(3L, 3L, 3L)),
            "MATCH (n:Start) WITH collect(n) AS ns UNWIND [ns + [1], ns + [1.0]] AS x RETURN count(DISTINCT x)" to listOf(1L),
            "MATCH (n:Start) WITH collect(n) AS ns UNWIND [ns + [1], ns + [1.0]] AS x WITH DISTINCT x RETURN count(*)" to listOf(1L),
            "MATCH (n:Start) UNWIND [[n, 1], [n, 1.0]] AS x WITH x, count(*) AS c RETURN count(*)" to listOf(2L),
            "MATCH (n:Start) UNWIND [n, 1] AS x RETURN x UNION MATCH (n:Start) UNWIND [n, 1.0] AS x RETURN x" to listOf(mapOf("k" to 1), mapOf("k" to 1), 1L),
            "MATCH (n:Start) UNWIND [n, 0.0] AS x RETURN x UNION MATCH (n:Start) UNWIND [n, -0.0] AS x RETURN x" to listOf(mapOf("k" to 1), mapOf("k" to 1), 0.0),
            "CALL { MATCH (n:Start) UNWIND [n, 1] AS x RETURN x UNION MATCH (n:Start) UNWIND [n, 1.0] AS x RETURN x } RETURN count(*)" to listOf(3L),
            // Past a double's whole range and past 2^53, as alone: 1e300, -1e300 and the greatest double apart, an integer past 2^53
            // apart from the double nearest it, as SQLite compares them (drivine-cypher-spec#309).
            "MATCH (n:Start) UNWIND [n, 1e300, -1e300, 1.7976931348623157e308] AS x WITH DISTINCT x RETURN count(*)" to listOf(5L),
            "MATCH (n:Start) UNWIND [n, 1e200, 2e200] AS x WITH x, count(*) AS c RETURN count(*)" to listOf(4L),
            "MATCH (n:Start) UNWIND [n, 9007199254740993, 9007199254740992.0] AS x RETURN count(DISTINCT x)" to listOf(4L),
        )
        cases.forEach { (cypher, _) -> compilers.forEach { compiler -> compiler.compile(cypher) } }
        SqliteStore().use { store ->
            store.run("CREATE (:Start {k: 1}), (:Start {k: 1})")
            cases.forEach { (cypher, expected) -> assertEquals(expected, rows(store.table(cypher)), cypher) }
        }
        // Oracle groups by no subquery (ORA-22818): an unwound item's identity is a column of the row, which its key reads.
        val oracle = OracleCypherCompiler("g")
        listOf(
            "MATCH (n:Start) WITH collect(n) AS ns, collect(id(n)) AS ids UNWIND tail(ids + ns) AS x WITH x, count(*) AS c RETURN count(*)",
            "MATCH (n:Start) UNWIND [n, 1e200, 2e200] AS x WITH x, count(*) AS c RETURN count(*)",
            "MATCH (n:Start) UNWIND [n, 1e300, -1e300, 1.7976931348623157e308] AS x WITH DISTINCT x RETURN count(*)",
        ).forEach { cypher ->
            val sql = oracle.compile(cypher).sql
            val groupings = Regex("""(GROUP BY|PARTITION BY)[^\n]*""").findAll(sql).map { it.value }.toList()
            assertTrue(groupings.isNotEmpty() && groupings.none { "SELECT" in it.uppercase() }, "$cypher: $groupings")
        }
    }
}
