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
 * and a relationship as its type, and so does Neo4j 2026.11.0 a node or a relationship alone. The spec's cases of it
 * (queries.yaml), and of a relationship the statement made and deleted and of a node's text (writes.yaml), run here on SQLite in
 * memory. A node or a relationship a form keeps no identity of, as a comprehension's projection, `coalesce()` or `+`, would be
 * written as its properties, a map, so `toString()` of it is refused on every SQL store; a null item is `null`, a node the
 * statement deleted fails, where each was left out of the list, and a relationship it deleted is its type, where a row holds it.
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
    fun `the spec's cases of a relationship the statement made and deleted, and of a node's text, give Neo4j 2026_11's rows on SQLite`() {
        val names = setOf(
            "A relationship the statement made, then deleted, read after", "A relationship the statement made, then deleted, compared by the rows after",
            "toString() of a node, a relationship and a map, as Neo4j 2026.11.0 writes them",
        )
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
            // head() or last() of a list of nodes or relationships alone, within a list or a map or bound by a WITH, was [{name: z}].
            "MATCH (n:Z) RETURN toString([head([n])])", "MATCH (n:Z) RETURN toString({a: last([n])})", "MATCH (n:Z) WITH head([n]) AS q RETURN toString([q])",
            "MATCH (n:Z) RETURN toString([head(collect(n))])", "MATCH p = ()-->() RETURN toString([last(relationships(p))])",
            // Every key of a map that holds a node, `m {.*}`, was its properties: {a: {name: z}}.
            "MATCH (n:Z) WITH {a: n} AS m RETURN toString(m {.*})", "MATCH (n:Z) WITH {a: n} AS m WITH m {.*} AS p RETURN toString(p)",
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
                "MATCH (n:Z) RETURN toString(head([[n]]))" to "[(:Beta:Z:alpha)]", "MATCH (n:Z) RETURN toString([head([[n]]), head([n, 1])])" to "[[(:Beta:Z:alpha)], (:Beta:Z:alpha)]", "MATCH (n:Z) WITH {a: n} AS m RETURN toString(m {.a})" to "{a: (:Beta:Z:alpha)}", "MATCH (n:Z) WITH reduce(s = 0, x IN [n] | s + 1) AS s RETURN toString([s])" to "[1]",
                // A null item is null, not left out.
                "OPTIONAL MATCH (n:Nope) RETURN toString([n])" to "[null]", "OPTIONAL MATCH (n:Nope) WITH [n] AS l RETURN toString(l)" to "[null]",
                "OPTIONAL MATCH ()-[r:NOPE]->() RETURN toString([r, r])" to "[null, null]",
            ).forEach { (cypher, text) -> assertEquals(listOf(text), rows(store.table(cypher)), cypher) }
            // A node the statement deleted fails, as a read of a deleted node's labels does, and is not left out; a relationship is
            // its type, as Neo4j 2026.11.0 writes it, where a row holds it, and fails where none does.
            assertContains(store.run("MATCH (n:Y) WITH n, [n] AS l DETACH DELETE n RETURN toString(l)"), "A node the statement deleted")
            listOf(
                "MATCH ()-[r]->() WITH r, [r] AS l DELETE r RETURN toString(l)" to "[[:T]]", "MATCH ()-[r]->() WITH r, [r, r] AS l DELETE r RETURN toString(l)" to "[[:T], [:T]]",
                "MATCH ()-[r]->() WITH [r] AS l, r DELETE r RETURN toString(l[0])" to "[:T]", "MATCH ()-[r]->() WITH [r] AS l, r DELETE r RETURN toString(head(l))" to "[:T]",
                "MATCH ()-[r]->() DELETE r RETURN toString(r)" to "[:T]", "MATCH ()-[r]->() WITH r DELETE r WITH r AS q RETURN toString(q)" to "[:T]",
                "CREATE (a:K)-[r:MADE]->(a) WITH r, [r] AS l DELETE r RETURN toString(l)" to "[[:MADE]]",
            ).forEach { (cypher, text) -> assertEquals(listOf(text), rows(store.table(cypher)), cypher); store.run("MATCH (n) DETACH DELETE n"); store.run("CREATE (:Z:alpha:Beta {name: 'z'})-[:T]->(:Y)") }
            assertContains(store.run("MATCH ()-[r]->() WITH [r] AS l DELETE l[0] RETURN toString(l)"), "A relationship the statement deleted")
            // Written by a SET, where no row holds its type, it fails, where its text would be left out.
            store.run("MATCH (n) DETACH DELETE n"); store.run("CREATE (:Z:alpha:Beta {name: 'z'})-[:T]->(:Y)")
            assertContains(store.run("MATCH (a)-[r]->() WITH a, r, [r] AS l DELETE r SET a.t = toString(l)"), "A relationship the statement deleted")
            assertContains(store.run("MATCH (n:Y) DETACH DELETE n RETURN toString(n)"), "A node the statement deleted")
            assertContains(store.run("MATCH (n:Y) WITH n, [n] AS l DETACH DELETE n RETURN toString(l[0])"), "A node the statement deleted")
        }
    }

    @Test
    fun `a map Neo4j types as one is written entry by entry, and a node alone by its labels, where each gave its JSON text`() {
        val compilers = listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))
        // A node a form keeps no identity of, alone, is refused, where it gave its properties' JSON text, {"name":"z"}.
        listOf("MATCH (n:Z) RETURN toString(coalesce(null, n))", "MATCH (n:Z) UNWIND [n, 1] AS x RETURN toString(x)", "MATCH (n:Z) RETURN [x IN [n, 1] | toString(x)]").forEach { cypher ->
            compilers.forEach { compiler ->
                val failure = runCatching { compiler.compile(cypher) }.exceptionOrNull()
                assertTrue(failure is CompilerException && failure.message == "toString() of a list or a map that may hold a node or a relationship it keeps no identity of is Cypher, and is not compiled to SQL yet.", "${compiler::class.simpleName}: $cypher: $failure")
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
                // A reduce() that gives a list, written item by item, where it gave ["a"], and one that gives a map.
                "RETURN toString(reduce(acc = [], x IN ['a'] | acc + x))" to "[a]", "RETURN toString(reduce(acc = null, x IN ['a'] | [x]))" to "[a]",
                "RETURN toString(reduce(acc = {}, x IN ['a'] | {k: x}))" to "{k: a}", "RETURN toString(reduce(acc = {}, x IN ['a', 'b'] | acc {.*, b: x}))" to "{b: b}",
                // An item unwound from a list of maps, map projections or properties() alone.
                "MATCH (n:Z) UNWIND [n {.name}, properties(n), {a: 1}] AS m RETURN toString(m)" to "{name: z}",
                // A variable of open kind that is no map keeps its text, a store's property too.
                "MATCH (n:Z) WITH n.name AS v RETURN toString(v)" to "z", "MATCH (n:Z) RETURN toString(n.l)" to "[1, x]",
                // A node or a relationship alone, as Neo4j 2026.11.0 writes it: bound, carried, taken from a list or a map by its id.
                "MATCH (n:Z) RETURN toString(n)" to "(:Z)", "MATCH ()-[r]->() RETURN toString(r)" to "[:T]", "MATCH (n:Z) WITH n AS m RETURN toString(m)" to "(:Z)",
                "MATCH (n:Z) CREATE (:K) WITH n AS m RETURN toString(m)" to "(:Z)", "MATCH (n:Z) UNWIND [n] AS x RETURN toString(x)" to "(:Z)",
                "MATCH (n:Z) WITH collect(n) AS ns UNWIND ns AS x RETURN toString(x)" to "(:Z)", "MATCH (n:Z) RETURN [x IN [n] | toString(x)][0]" to "(:Z)",
                "MATCH (n:Z) RETURN toString(head([n]))" to "(:Z)", "MATCH (n:Z)-[r]->(y) RETURN toString(last([n, y]))" to "(:Y)", "MATCH (n:Z)-[r]->() RETURN toString(head([r]))" to "[:T]",
                "MATCH (n:Z) RETURN toString(head(collect(n)))" to "(:Z)", "MATCH (n:Z) WITH collect(n) AS ns RETURN toString(head(ns))" to "(:Z)",
                "MATCH (n:Z) RETURN toString([n][0])" to "(:Z)", "MATCH (n:Z) WITH [n, 1] AS l RETURN toString(l[0])" to "(:Z)",
                "MATCH p = (:Z)-->() RETURN toString(nodes(p)[1])" to "(:Y)", "MATCH p = (:Z)-->() RETURN toString(relationships(p)[0])" to "[:T]",
                "MATCH (n:Z) WITH {a: n} AS m RETURN toString(m.a)" to "(:Z)", "MATCH (:Z)-[r]->() WITH {a: r} AS m RETURN toString(m.a)" to "[:T]",
                "MATCH (n:Z)-[r]->(y) RETURN toString(endNode(r))" to "(:Y)", "MATCH (n:Z) RETURN toString(CASE WHEN n.b > 0 THEN n END)" to "(:Z)",
                "OPTIONAL MATCH (n:Nope) RETURN toString(n)" to "null", "OPTIONAL MATCH ()-[r:NOPE]->() RETURN toString(r)" to "null",
                "OPTIONAL MATCH (n:Nope) RETURN toString(head([n]))" to "null",
            ).forEach { (cypher, text) -> assertEquals(listOf(text), store.rows(cypher).take(1).map { json.readTree(it).let { t -> if (t.isNull) "null" else t.asText() } }, cypher) }
            assertEquals(listOf("{name: z}", "{B: 2, b: 1, l: [1, x], name: z, q: a\"b}", "{a: 1}"), store.rows("MATCH (n:Z) UNWIND [n {.name}, properties(n), {a: 1}] AS m RETURN toString(m)").map { json.readTree(it).asText() })
            // A map whose kind only the row tells, unwound or collected, fails by name as it runs, where it gave its JSON text.
            listOf("MATCH (n:Z) WITH collect(properties(n)) AS l UNWIND l AS m RETURN toString(m)", "MATCH (n:Z) UNWIND [n {.name}, 1] AS m RETURN toString(m)").forEach { cypher ->
                assertContains(store.run(cypher), "toString() of a map read as the statement runs is not compiled to SQL yet", message = cypher)
            }
        }
    }

    @Test
    fun `a node's labels are written in the order of their code points, and a label or a type that is no plain name fails by name`() {
        SqliteStore().use { store ->
            listOf(
                "CREATE (n:b:A:a:B:Ab:_c:Z9) RETURN toString(n)" to "(:A:Ab:B:Z9:_c:a:b)", "CREATE (n) RETURN toString(n)" to "()",
                "CREATE (n) RETURN toString([n, n])" to "[(), ()]", "CREATE ()-[r:_T9]->() RETURN toString([r])" to "[[:_T9]]",
            ).forEach { (cypher, text) -> assertEquals(listOf(text), rows(store.table(cypher)), cypher) }
            // Neo4j's text of a label or a type a name in backticks gives, escaped or not, isn't recorded: each fails, alone, in a list or in a map.
            listOf(
                "CREATE (n:`Two words`) RETURN toString(n)", "CREATE (n:Café) RETURN toString(n)", "CREATE (n:A:`a:b`) RETURN toString([n])",
                "CREATE (n:`9x`) RETURN toString({a: n})", "CREATE ()-[r:`KN OWS`]->() RETURN toString(r)", "CREATE ()-[r:`9x`]->() RETURN toString([r])",
                "CREATE (n:`a``b`) RETURN toString(n)", "CREATE (n:`a'b`) RETURN toString(n)",
            ).forEach { cypher -> assertContains(store.run(cypher), "toString() of a node or a relationship whose label or type is no plain name is not compiled to SQL yet: it is", message = cypher) }
        }
    }
}
