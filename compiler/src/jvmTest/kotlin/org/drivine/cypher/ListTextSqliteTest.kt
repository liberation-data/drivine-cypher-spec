package org.drivine.cypher

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.spec.CypherSpec

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#899: Neo4j 2026.11 gives `toString()` of any list its text, a node in it as its labels
 * and a relationship as its type. The spec's cases of it (queries.yaml), and of a relationship the statement made and deleted
 * (writes.yaml), run here on SQLite in memory. A node or a relationship a form keeps no identity of, as a comprehension's
 * projection, `coalesce()` or `+`, would be written as its properties, a map, so `toString()` of it is refused on every SQL
 * store; a null item is `null`, and a node the statement deleted fails, where each was left out of the list.
 */
class ListTextSqliteTest {

    private val json = ObjectMapper()

    /** A JSON value of a row as the spec writes it: an integer a Long, a list a list. */
    private fun value(node: JsonNode): Any? = when {
        node.isNull -> null
        node.isIntegralNumber -> node.longValue()
        node.isNumber -> node.doubleValue()
        node.isTextual -> node.asText()
        node.isArray -> node.map { value(it) }
        else -> json.treeToValue(node, Any::class.java)
    }

    private fun rows(table: List<List<String>>): List<Any?> = table.map { row -> row.map { value(json.readTree(it)) }.let { if (it.size == 1) it[0] else it } }

    @Test
    fun `the spec's toString() cases of lists and maps give Neo4j 2026_11's rows on SQLite`() {
        val names = setOf("toString() of a list or a map", "toString of a list or a map", "toString() of a list of open kind")
        // reverse() and split() of a text call drivine_reverse and drivine_split, which each library registers itself.
        val spec = CypherSpec.load("queries.yaml").let { it.copy(cases = it.cases.filter { case -> case.name in names }.map { case -> case.copy(steps = case.steps.filter { "reverse(" !in it.cypher && "split(" !in it.cypher }) }) }
        assertEquals(names, spec.cases.map { it.name }.toSet())
        var steps = 0
        SqliteStore().use { store ->
            // The graph emptied and written again before each case, as the spec says.
            val before = { store.run("MATCH (n) DETACH DELETE n"); store.run(spec.graph!!); Unit }
            spec.tests("sqlite", before) { step -> steps++; rows(store.table(step.cypher, step.parameters)) }.forEach { it.executable.execute() }
        }
        assertTrue(steps >= 80, "$steps")
    }

    @Test
    fun `the spec's cases of a relationship the statement made and deleted give Neo4j 2026_11's rows on SQLite`() {
        val names = setOf("A relationship the statement made, then deleted, read after", "A relationship the statement made, then deleted, compared by the rows after")
        val spec = CypherSpec.load("writes.yaml").let { it.copy(cases = it.cases.filter { case -> case.name in names }) }
        assertEquals(names, spec.cases.map { it.name }.toSet())
        spec.cases.forEach { case ->
            SqliteStore().use { store ->
                spec.copy(cases = listOf(case)).tests("sqlite", before = {}) { step -> rows(store.table(step.cypher, step.parameters)) }.forEach { it.executable.execute() }
            }
        }
    }

    @Test
    fun `a node or a relationship a form keeps no identity of is refused on every store, and one it keeps is written`() {
        val refused = "toString() of a list or a map that may hold a node or a relationship it keeps no identity of is Cypher, and is not compiled to SQL yet."
        val compilers = listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))
        // Each was written [{name: Z}], its properties, where Neo4j writes the node by its labels.
        listOf(
            "MATCH (n:Z) RETURN toString([x IN [1] | n])", "MATCH (n:Z) RETURN toString([x IN [1] | [n]])", "MATCH (n:Z) RETURN toString([x IN [1] | {a: n}])",
            "MATCH (n:Z) RETURN toString([x IN [n, 1] | x])", "MATCH (n:Z) RETURN toString([x IN [n] | [x]])", "MATCH (n:Z) RETURN toString([x IN [[n]] | x])",
            "MATCH (n:Z)-[r]->(m) RETURN toString([(n)-[r]->(m) | [n, r]])", "MATCH (n:Z) RETURN toString([(n)-->(m) | {a: m}])",
            "MATCH (n:Z) RETURN toString(coalesce([n], []))", "MATCH (n:Z) RETURN toString({a: coalesce([n], [])})", "MATCH (n:Z) RETURN toString(tail([1, n]))",
            "MATCH (n:Z) RETURN toString([n] + 1)", "MATCH p = ()-->() RETURN toString(nodes(p) + [1])",
            // tail() of a variable-length relationship two long was written [{w: 1}].
            "MATCH ()-[r:T*]->() RETURN toString(tail(r))", "MATCH (n:Z) RETURN toString([[x IN [1] | n], n])",
            "MATCH (n:Z) RETURN toString(head([[x IN [1] | n]]))", "MATCH (n:Z) RETURN toString(n {a: [x IN [1] | n]})",
            // Carried by a WITH or unwound, and an item a comprehension binds.
            "MATCH (n:Z) WITH [x IN [1] | n] AS l RETURN toString(l)", "MATCH (n:Z) WITH coalesce([n], []) AS l RETURN toString([l])",
            "MATCH (n:Z) UNWIND [x IN [1] | [n]] AS y RETURN toString(y)", "MATCH (n:Z) RETURN [x IN [[n]] | toString(x)]",
        ).forEach { cypher ->
            compilers.forEach { compiler ->
                val failure = runCatching { compiler.compile(cypher) }.exceptionOrNull()
                assertTrue(failure is CompilerException && failure.message == refused, "${compiler::class.simpleName}: $cypher: $failure")
            }
        }
        SqliteStore().use { store ->
            store.run("CREATE (:Z:alpha:Beta {name: 'z'})-[:T]->(:Y)")
            // A form that keeps the identity, or reads no node: as Neo4j writes it.
            listOf(
                "MATCH (n:Z) RETURN toString([x IN [1] | n.name])" to "[z]", "MATCH (n:Z) RETURN toString([x IN [1] | labels(n)])" to "[[Z, alpha, Beta]]",
                "MATCH (n:Z) RETURN toString([(n)-->(m) | m])" to "[(:Y)]", "MATCH (n:Z) RETURN toString([(n)-->(m) | m.name])" to "[null]",
                "MATCH (n:Z) RETURN toString(head([[n]]))" to "[(:Beta:Z:alpha)]", "MATCH (n:Z) WITH reduce(s = 0, x IN [n] | s + 1) AS s RETURN toString([s])" to "[1]",
                // A null item is null, not left out.
                "OPTIONAL MATCH (n:Nope) RETURN toString([n])" to "[null]", "OPTIONAL MATCH (n:Nope) WITH [n] AS l RETURN toString(l)" to "[null]",
                "OPTIONAL MATCH ()-[r:NOPE]->() RETURN toString([r, r])" to "[null, null]",
            ).forEach { (cypher, text) -> assertEquals(listOf(text), rows(store.table(cypher)), cypher) }
            // A node or a relationship the statement deleted fails, as a read of a deleted node's labels does, and is not left out.
            assertContains(store.run("MATCH (n:Y) WITH n, [n] AS l DETACH DELETE n RETURN toString(l)"), "A node the statement deleted")
            assertContains(store.run("MATCH ()-[r]->() WITH r, [r] AS l DELETE r RETURN toString(l)"), "A relationship the statement deleted")
        }
    }

    @Test
    fun `a map Neo4j types as one is written entry by entry, and a node alone is refused, where each gave its JSON text`() {
        val compilers = listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))
        // Each gave its properties' JSON text, {"name":"z"}.
        listOf(
            "MATCH (n:Z) RETURN toString(n)", "MATCH ()-[r]->() RETURN toString(r)", "MATCH (n:Z) WITH n AS m RETURN toString(m)",
            "MATCH (n:Z) CREATE (:K) WITH n AS m RETURN toString(m)", "MATCH (n:Z) UNWIND [n] AS x RETURN toString(x)",
            "MATCH (n:Z) WITH collect(n) AS ns UNWIND ns AS x RETURN toString(x)", "MATCH (n:Z) RETURN [x IN [n] | toString(x)]",
            "MATCH (n:Z) RETURN toString(head([n]))", "MATCH (n:Z) RETURN toString(head(collect(n)))", "MATCH (n:Z) RETURN toString([n][0])",
            "MATCH (n:Z) WITH [n] AS l RETURN toString(l[0])", "MATCH p = (:Z)-->() RETURN toString(nodes(p)[0])",
        ).forEach { cypher ->
            compilers.forEach { compiler ->
                val failure = runCatching { compiler.compile(cypher) }.exceptionOrNull()
                assertTrue(failure is CompilerException && failure.message == "toString() of a node or a relationship is Cypher, and is not compiled to SQL yet.", "${compiler::class.simpleName}: $cypher: $failure")
            }
        }
        SqliteStore().use { store ->
            store.run("CREATE (:Z {name: 'z', b: 1, B: 2, q: 'a\"b', l: ['1', 'x']})-[:T]->(:Y)")
            listOf(
                // A map projection or properties() a WITH, a CALL's RETURN or a write's rows bind: as Neo4j writes a map.
                "MATCH (n:Z) WITH n {.*} AS m RETURN toString(m)" to "{B: 2, b: 1, l: [1, x], name: z, q: a\"b}",
                "MATCH (n:Z) WITH n {.name, .b} AS m RETURN toString(m)" to "{b: 1, name: z}",
                "MATCH (n:Z) WITH properties(n) AS m RETURN toString(m)" to "{B: 2, b: 1, l: [1, x], name: z, q: a\"b}",
                "MATCH (n:Z) RETURN toString(properties(n))" to "{B: 2, b: 1, l: [1, x], name: z, q: a\"b}",
                "CALL { MATCH (n:Z) RETURN n {.name} AS m } RETURN toString(m)" to "{name: z}",
                "MATCH (n:Z) CREATE (:K) WITH n {.name} AS m RETURN toString(m)" to "{name: z}",
                "OPTIONAL MATCH (n:Nope) WITH n {.*} AS m RETURN toString(m)" to "null",
                // A map projection that holds a node by its identity writes it by its labels.
                "MATCH (n:Z)-->(y) WITH n {.name, y: y} AS m RETURN toString(m)" to "{name: z, y: (:Y)}",
                // A reduce() that gives a list, written item by item, where it gave ["a"].
                "RETURN toString(reduce(acc = [], x IN ['a'] | acc + x))" to "[a]", "RETURN toString(reduce(acc = null, x IN ['a'] | [x]))" to "[a]",
                // A variable of open kind that is no map keeps its text, a store's property too.
                "MATCH (n:Z) WITH n.name AS v RETURN toString(v)" to "z", "MATCH (n:Z) RETURN toString(n.l)" to "[1, x]",
            ).forEach { (cypher, text) -> assertEquals(listOf(text), store.rows(cypher).map { json.readTree(it).let { t -> if (t.isNull) "null" else t.asText() } }, cypher) }
            // A map whose kind only the row tells, unwound or reduced, fails by name as it runs, where it gave its JSON text.
            listOf(
                "MATCH (n:Z) UNWIND [n {.name}] AS m RETURN toString(m)", "MATCH (n:Z) WITH collect(properties(n)) AS l UNWIND l AS m RETURN toString(m)",
                "RETURN toString(reduce(acc = {}, x IN ['a'] | {k: x}))",
            ).forEach { cypher -> assertContains(store.run(cypher), "toString() of a map read as the statement runs is not compiled to SQL yet", message = cypher) }
            // A node read from a map, by its identity, fails by name as it runs.
            assertContains(store.run("MATCH (n:Z) WITH {a: n} AS m RETURN toString(m.a)"), "toString() of a node or a relationship read as the statement runs")
        }
    }
}
