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

    /** What `toString()` of a value that may be or hold a node it keeps no identity of is refused with, on every SQL store (#899). */
    private val TEXT_OF_NODE = "toString() of a value that may be or hold a node or a relationship it keeps no identity of is not compiled to SQL yet " +
        "(liberation-data/drivine-cypher-spec#899): write labels(n), type(r) or a property of it, or the node or the relationship itself, " +
        "alone or in a list or a map, as toString([n, r]) or toString({a: n})."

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
    fun `a node or a relationship a value holds is written by its labels or its type, through every form that builds the value`() {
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
        ).let { forms ->
            // Each now holds the node by its token (liberation-data/drivine-cypher-spec#931), and writes it by its labels, never its properties.
            val refused = mutableListOf<String>()
            forms.forEach { cypher -> compilers.forEach { compiler -> runCatching { compiler.compile(cypher) }.onFailure { refused += "${compiler::class.simpleName}: $cypher: ${it.message}" } } }
            assertTrue(refused.isEmpty(), refused.joinToString("\n"))
            SqliteStore().use { store ->
                store.run("CREATE (:Z:alpha:Beta {name: 'z'})-[:T {w: 1}]->(:Y)")
                forms.forEach { cypher ->
                    val text = rows(store.table(cypher)).toString()
                    // tail() of a walk one relationship long is empty.
                    assertTrue(("(:Beta:Z:alpha)" in text || "(:Y)" in text || "[:T]" in text || text == "[[]]") && "name" !in text && "w:" !in text, "$cypher: $text")
                }
            }
        }
        // reduce() over a list of nodes alone holds each item by its token too, and so writes it by its labels.
        SqliteStore().use { store ->
            store.run("CREATE (:Z:alpha:Beta {name: 'z'})")
            listOf("MATCH (n:Z) RETURN toString(reduce(acc = null, x IN [n] | x))" to "(:Beta:Z:alpha)", "MATCH (n:Z) RETURN toString(reduce(acc = [], x IN [n, n] | acc + x))" to "[(:Beta:Z:alpha), (:Beta:Z:alpha)]")
                .forEach { (cypher, text) ->
                    compilers.forEach { it.compile(cypher) }
                    assertEquals(listOf(text), rows(store.table(cypher)), cypher)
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
        // A node coalesce() or an item an UNWIND binds beside another value holds by its token (liberation-data/drivine-cypher-spec#931),
        // where it gave its properties' JSON text, {"name":"z"}, and was then refused: compiled on every store, written below.
        listOf("MATCH (n:Z) RETURN toString(coalesce(null, n))", "MATCH (n:Z) UNWIND [n, 1] AS x RETURN toString(x)", "MATCH (n:Z) RETURN [x IN [n, 1] | toString(x)]")
            .forEach { cypher -> compilers.forEach { compiler -> compiler.compile(cypher) } }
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
                "MATCH (n:Z) RETURN toString(coalesce(null, n))" to "(:Z)", "MATCH (n:Z) UNWIND [n, 1] AS x RETURN toString(x)" to "(:Z)",
            ).forEach { (cypher, text) -> assertEquals(listOf(text), store.rows(cypher).take(1).map { json.readTree(it).let { t -> if (t.isNull) "null" else t.asText() } }, cypher) }
            assertEquals(listOf("{name: z}", "{B: 2, b: 1, l: [1, x], name: z, q: a\"b}", "{a: 1}"), store.rows("MATCH (n:Z) UNWIND [n {.name}, properties(n), {a: 1}] AS m RETURN toString(m)").map { json.readTree(it).asText() })
            // A map whose kind only the row tells, unwound or collected, fails by name as it runs, where it gave its JSON text.
            listOf("MATCH (n:Z) WITH collect(properties(n)) AS l UNWIND l AS m RETURN toString(m)", "MATCH (n:Z) UNWIND [n {.name}, 1] AS m RETURN toString(m)").forEach { cypher ->
                assertContains(store.run(cypher), "toString() of a map read as the statement runs is not compiled to SQL yet", message = cypher)
            }
        }
    }

    /** [cypher]'s refusal on each SQL store's compiler: [TEXT_OF_NODE] on every one, never SQL that writes a node's properties. */
    private fun assertRefused(cypher: String, parameters: Map<String, Any?> = emptyMap()) {
        listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            val failure = runCatching { compiler.compile(cypher, parameters) }.exceptionOrNull()
            assertTrue(failure is CompilerException && failure.message == TEXT_OF_NODE, "${compiler::class.simpleName}: $cypher: $failure")
        }
    }

    /** [cypher]'s rows' first values on SQLite, compiled on Postgres and Oracle too, as `toString()` gives each, or null. */
    private fun texts(store: SqliteStore, cypher: String, parameters: Map<String, Any?> = emptyMap()): List<String?> {
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            assertTrue(runCatching { compiler.compile(cypher, parameters) }.isSuccess, "${compiler::class.simpleName}: $cypher")
        }
        return store.rows(cypher, parameters).map { json.readTree(it).let { t -> if (t.isNull) null else t.asText() } }
    }

    /** The graph [identityChecklist] reads: a node of three labels and two properties, its relationship, and the node it reaches. */
    private val checklistGraph = "CREATE (:Z:alpha:Beta {name: 'z', b: 1})-[:T {w: 1}]->(:Y {name: 'y'})"

    /**
     * #899's allowlist: `toString()` writes a node's or a relationship's text only from what carries its identity, a node, a
     * relationship, a list of them or a value that holds them by its identity alone. Every way a node or a relationship reaches
     * a value (the checklist of #899) either gives Neo4j 2026.11.0's text, `(:Beta:Z:alpha)`, or is refused by name on every
     * SQL store: none writes the node as its properties, `{b: 1, name: z}`, as a form that keeps no identity of it did.
     */
    @Test
    fun `every way a node or a relationship reaches a value gives its text where its identity is kept, and is refused by name where it isn't`() {
        val z = "(:Beta:Z:alpha)"
        SqliteStore().use { store ->
            store.run(checklistGraph)
            listOf(
                // A CALL subquery's RETURN, and what it carries.
                "CALL { MATCH (n:Z) RETURN n } RETURN toString(n)" to listOf(z), "CALL { MATCH (n:Z) RETURN [n, 1] AS l } RETURN toString(l)" to listOf("[$z, 1]"),
                "CALL { MATCH (n:Z) RETURN coalesce(n, n) AS x } RETURN toString(x)" to listOf(z),
                // A shortest path's nodes and relationships, read through a comprehension or unwound.
                "MATCH p = shortestPath((a:Z)-[*]->(b:Y)) RETURN toString(nodes(p))" to listOf("[$z, (:Y)]"),
                "MATCH p = shortestPath((a:Z)-[*]->(b:Y)) RETURN toString([x IN nodes(p) | x])" to listOf("[$z, (:Y)]"),
                "MATCH p = shortestPath((a:Z)-[*]->(b:Y)) UNWIND nodes(p) AS x RETURN toString(x)" to listOf(z, "(:Y)"),
                "MATCH p = allShortestPaths((a:Z)-[*]->(b:Y)) RETURN toString(relationships(p))" to listOf("[[:T]]"),
                // CASE in both forms, head(), last(), a slice and an item.
                "MATCH (n:Z), (m:Y) RETURN toString(CASE n WHEN m THEN n END)" to listOf(null), "MATCH (n:Z), (m:Y) RETURN toString(CASE n WHEN n THEN m END)" to listOf("(:Y)"),
                "MATCH (n:Z) RETURN toString([CASE WHEN true THEN n END])" to listOf("[$z]"), "MATCH (n:Z) RETURN toString(last([n]))" to listOf(z),
                "MATCH (n:Z) RETURN toString([n][0..1])" to listOf("[$z]"), "MATCH (n:Z) RETURN toString([n, 1][0..1])" to listOf("[$z]"),
                "MATCH (n:Z) RETURN toString([[n][0..1]])" to listOf("[[$z]]"), "MATCH (n:Z) RETURN toString([[n][0]])" to listOf("[$z]"),
                "MATCH (n:Z) RETURN toString({a: [n][0]})" to listOf("{a: $z}"),
                // A map's key, static and dynamic.
                "MATCH (n:Z) RETURN toString({k: n}.k)" to listOf(z), "MATCH (n:Z) RETURN toString({k: n}['k'])" to listOf(z),
                "MATCH (n:Z) WITH 'k' AS key, n RETURN toString({k: n}[key])" to listOf(z), "MATCH (n:Z) RETURN toString([{k: n}.k])" to listOf("[$z]"),
                // A map projection that carries the node itself, and one of its data.
                "MATCH (n:Z) RETURN toString(n {.name, self: n})" to listOf("{name: z, self: $z}"), "MATCH (n:Z) RETURN toString(n {.*})" to listOf("{b: 1, name: z}"),
                "MATCH (n:Z) RETURN toString([n] + [n])" to listOf("[$z, $z]"),
                // startNode() and endNode() within a list, a map and head().
                "MATCH (n:Z)-[r]->() RETURN toString([startNode(r)])" to listOf("[$z]"), "MATCH (n:Z)-[r]->() RETURN toString({a: endNode(r)})" to listOf("{a: (:Y)}"),
                "MATCH (n:Z)-[r]->() RETURN toString(head([startNode(r)]))" to listOf(z),
                // Comprehensions that keep it, and those of its data.
                "MATCH (n:Z) RETURN toString([x IN [n] | x])" to listOf("[$z]"), "MATCH (n:Z) RETURN toString([x IN [n] WHERE true])" to listOf("[$z]"),
                "MATCH (n:Z) RETURN toString([(n)-[r]->(m) | r])" to listOf("[[:T]]"), "MATCH (n:Z) RETURN toString([(n)-[r]->(m) | m.name])" to listOf("[y]"),
                "MATCH (n:Z) RETURN toString([x IN [n] | x.name])" to listOf("[z]"), "MATCH (n:Z) RETURN toString([x IN [n, 1] | x.name])" to listOf("[z, null]"),
                "MATCH (n:Z) RETURN toString([(n)-->(m) | m {.name}])" to listOf("[{name: y}]"),
                "MATCH ()-[r:T*]->() RETURN toString(r)" to listOf("[[:T]]"),
                // collect(), its item and DISTINCT.
                "MATCH (n:Z) RETURN toString(collect(n)[0])" to listOf(z), "MATCH (n:Z) RETURN toString([collect(n)[0]])" to listOf("[$z]"),
                "MATCH (n:Z) RETURN toString(collect([n]))" to listOf("[[$z]]"), "MATCH (n:Z) RETURN toString(collect(DISTINCT [n, 1]))" to listOf("[[$z, 1]]"),
                "MATCH (n:Z) RETURN toString(collect(DISTINCT n))" to listOf("[$z]"), "MATCH (n:Z) WITH collect(n) AS ns RETURN toString([ns[0]])" to listOf("[$z]"),
                // An OPTIONAL MATCH's null, a UNION's column and WITH DISTINCT.
                "OPTIONAL MATCH (n:Nope) RETURN toString([n, 1])" to listOf("[null, 1]"),
                "CALL { MATCH (n:Z) RETURN [n, 1] AS l UNION MATCH (n:Z) RETURN head(collect([n, 1])) AS l } RETURN toString(l)" to listOf("[$z, 1]"),
                "MATCH (n:Z) WITH DISTINCT [n, 1] AS l RETURN toString(l)" to listOf("[$z, 1]"), "MATCH (n:Z) WITH DISTINCT {a: n} AS m RETURN toString(m)" to listOf("{a: $z}"),
                // A quantifier's item that is the node itself.
                "MATCH (n:Z) RETURN any(x IN [n] WHERE toString(x) = '$z')" to listOf("true"),
                // Data of a node, which holds none: the scalar terminators.
                "MATCH (n:Z) RETURN toString(properties({a: n}))" to listOf("{a: $z}"), "MATCH (n:Z) RETURN toString(head([n]).name)" to listOf("z"),
                "MATCH (n:Z) RETURN toString([head([n]).name, coalesce(n, n).name, size([n]), id(n) >= 0, n:Z, n IS NULL, labels(n), keys(n)])" to listOf("[z, z, 1, true, true, false, [Z, alpha, Beta], [b, name]]"),
                "MATCH (n:Z) WITH {a: n} AS m RETURN toString([m.a.name, m.a])" to listOf("[z, $z]"),
                // A property by a key worked out, of a node or a relationship, is data too, as n.name is.
                "MATCH (n:Z)-[r]->() RETURN toString([n['name'], r['w'], head([n])['b']])" to listOf("[z, 1, 1]"), "MATCH (n:Z) RETURN toString(n['name'])" to listOf("z"),
            ).forEach { (cypher, want) -> assertEquals(want, texts(store, cypher), cypher) }
            assertEquals(setOf("[$z]", "[(:Y)]", "{a: 1}", "{a: $z}"), (
                texts(store, "CALL { MATCH (n:Z) RETURN [n] AS l UNION MATCH (n:Y) RETURN [n] AS l } RETURN toString(l)") +
                    texts(store, "CALL { MATCH (n:Z) RETURN {a: 1} AS l UNION MATCH (n:Z) RETURN {a: n} AS l } RETURN toString(l)")
                ).filterNotNull().toSet())
            // Values a write carries on keep it, as a FOREACH's item of a list of nodes does.
            listOf(
                "MATCH (n:Z) CREATE (k:K) WITH n, [n, 1] AS l RETURN toString(l)" to "[$z, 1]", "MATCH (n:Z) CREATE (k:K) WITH [n] AS l RETURN toString(l)" to "[$z]",
                "MATCH (n:Z) SET n.c = 1 WITH {a: n} AS m RETURN toString(m)" to "{a: $z}", "MATCH (n:Y) FOREACH (x IN [n] | SET n.t = toString(x)) RETURN n.t" to "(:Y)",
            ).forEach { (cypher, want) -> assertEquals(listOf(want), texts(store, cypher), cypher) }
        }
        // A node a procedure yields is the node itself.
        val vector = listOf(org.drivine.schema.VectorIndexSpec("Chunk", "embedding", 3, org.drivine.schema.SimilarityFunction.COSINE, name = "chunk_cos"))
        val search = "CALL db.index.vector.queryNodes('chunk_cos', 2, [1.0, 0.0, 0.0]) YIELD node, score"
        listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g")).onEach { it.vectorIndexes = vector }.forEach { compiler ->
            listOf("$search RETURN toString(node)", "$search RETURN toString([node, score])").forEach { compiler.compile(it) }
            compiler.compile("$search RETURN toString(coalesce(node, node))")
        }
        // Each form that keeps no identity of a node or a relationship it may give, which compiled to its properties, {b: 1, name: z}.
        listOf(
            // A CALL subquery's RETURN of such a form, and of head() of a list of nodes, which holds the node's properties.
            "CALL { MATCH (n:Z) RETURN [x IN [1] | n] AS l } RETURN toString(l)", "CALL { MATCH (n:Z) RETURN head([n]) AS h } RETURN toString(h)",
            "CALL { MATCH (n:Z) RETURN head([n]) AS h } RETURN toString([h])",
            // reduce(): its accumulator, its item, and a toString() within its step of either.
            "MATCH p = shortestPath((a:Z)-[*]->(b:Y)) RETURN toString(reduce(acc = [], x IN nodes(p) | acc + [x]))",
            "MATCH (n:Z) RETURN toString(reduce(acc = null, x IN [n] | x))", "MATCH (n:Z) RETURN toString(reduce(acc = n, x IN [1] | acc))",
            "MATCH (n:Z) RETURN reduce(acc = '', x IN [n, 1] | acc + toString(x))", "MATCH (n:Z) RETURN reduce(acc = '', x IN [n] | acc + toString(x))",
            "MATCH (n:Z) RETURN toString(reduce(s = [], x IN [{a: n}] | s + [x.a]))",
            // coalesce(), tail(), reverse() and +.
            "MATCH (n:Z), (m:Y) RETURN toString(coalesce(n, m))", "MATCH (n:Z) RETURN toString(tail([n, n]))", "MATCH (n:Z) RETURN toString(reverse([n, 1]))",
            "MATCH (n:Z) RETURN toString(reverse([n]))", "MATCH (n:Z) RETURN toString(n + [])", "MATCH (n:Z) RETURN toString([] + n)",
            "MATCH (n:Z) RETURN toString(n.name + [n])", "MATCH (n:Z)-[r]->() RETURN toString(coalesce(startNode(r)))",
            "OPTIONAL MATCH (n:Nope) RETURN toString(coalesce(n, n))",
            // Every property beside the node itself, and every key of a map that holds one.
            "MATCH (n:Z) RETURN toString(n {.*, self: n})", "MATCH (n:Z) WITH {a: n} AS m RETURN toString(m {.*})",
            // A comprehension's projection of more than its pattern's variable, or of a node it doesn't bind.
            "MATCH (n:Z)-[r]->() RETURN toString([x IN [1] | endNode(r)])", "MATCH (n:Z) RETURN toString([(n)-->(m) | [m]])",
            "MATCH (n:Z) RETURN toString([x IN [{a: n}] | x.a])",
            // An item an UNWIND or a comprehension binds of a list that holds a node beside other values.
            "MATCH (n:Z) UNWIND [n, 1] AS x RETURN toString(x)", "MATCH (n:Z) UNWIND [[n]] AS x RETURN toString(x)",
            "MATCH (n:Z) RETURN [x IN [n, 1] | toString(x)]", "MATCH (n:Z) RETURN [x IN [[n]] | toString(x)]",
            "MATCH (n:Z) RETURN any(x IN [n, 1] WHERE toString(x) = 'z')", "MATCH (n:Z) FOREACH (x IN [n, 1] | SET n.t = toString(x))",
            // head() or last() of a list of nodes within another value, which holds the node's properties.
            "MATCH (n:Z) WITH collect(n) AS ns RETURN toString([head(ns)])", "MATCH (n:Z) RETURN toString(collect([n, head([n])]))",
            // A value only part of which keeps the identity: each is refused whole.
            "MATCH (n:Z) RETURN toString([n, coalesce(n, n)])", "MATCH (n:Z) WITH [n, [x IN [1] | n]] AS m RETURN toString(m[0])",
            "MATCH (n:Z) WITH {a: n, b: [x IN [1] | n]} AS m RETURN toString(m {.b})", "MATCH (n:Z) WITH {a: n, b: [x IN [1] | n]} AS m RETURN toString(m.a)",
            "MATCH (n:Z) WITH {a: n, b: [x IN [1] | n]} AS m RETURN toString(m['a'])", "MATCH (n:Z) WITH {a: n, b: [x IN [1] | n]} AS m, 'a' AS k RETURN toString([m[k]])",
            // A function the walk doesn't name passes on what its arguments may hold: min() of a list of nodes.
            "MATCH (n:Z) RETURN toString(min([n]))",
        ).let { forms ->
            // Each now holds the node by its token (liberation-data/drivine-cypher-spec#931), and so writes it by its labels, or is refused
            // by name: never as its properties.
            SqliteStore().use { store ->
                // reverse() of a text, as each library registers it: the statements here reverse lists, which the SQL does itself.
                store.register("drivine_reverse", object : org.sqlite.Function() {
                    override fun xFunc() = result(value_text(0)?.reversed())
                }, 1)
                store.run(checklistGraph)
                forms.forEach { cypher ->
                    val refusals = listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g")).map { compiler ->
                        runCatching { compiler.compile(cypher) }.exceptionOrNull()?.message
                    }
                    if (refusals.all { it != null }) return@forEach
                    assertTrue(refusals.all { it == null }, "$cypher: $refusals")
                    if (refusals[0] == null) {
                        val text = store.table(cypher).toString()
                        // Never a node written as its properties, a map: n {.*} of its data writes them, as Neo4j does.
                        assertTrue("{b: 1, name: z}" !in text && "{name: y}" !in text, "$cypher: $text")
                    }
                }
            }
        }
        // Oracle works out a reduce()'s step in a function given the row as JSON, where a node is its properties: refused there alone.
        SqliteStore().use { store ->
            store.run(checklistGraph)
            assertEquals(listOf(z), store.rows("MATCH (n:Z) RETURN reduce(acc = '', x IN [1] | acc + toString(n))").map { json.readTree(it).asText() })
        }
        PostgresCypherCompiler("g").compile("MATCH (n:Z) RETURN reduce(acc = '', x IN [1] | acc + toString(n))")
        assertEquals(TEXT_OF_NODE, runCatching { OracleCypherCompiler("g").compile("MATCH (n:Z) RETURN reduce(acc = '', x IN [1] | acc + toString(n))") }.exceptionOrNull()?.message)
    }

    /**
     * Each kind of expression in a statement that holds a node, so a kind added to [org.drivine.cypher.ast.Expression] fails here
     * until it is placed in #899's walk (`mayHoldEntity`, whose `when` has no default) and given a statement: Neo4j 2026.11.0's
     * text where the value keeps the node's identity, and null where it is refused by name.
     */
    @Test
    fun `each kind of expression is placed in the walk that tells whether a node may reach a value`() {
        val z = "(:Beta:Z:alpha)"
        val byKind = mapOf(
            "Literal" to ("MATCH (n:Z) RETURN toString([n, 'a'])" to "[$z, a]"),
            "Parameter" to ("MATCH (n:Z) RETURN toString({a: n, b: \$p})" to "{a: $z, b: 1}"),
            "Variable" to ("MATCH (n:Z) RETURN toString(n)" to z),
            "Property" to ("MATCH (n:Z) WITH {a: n} AS m RETURN toString(m.a)" to z),
            "HasLabels" to ("MATCH (n:Z) RETURN toString([n:Z, n])" to "[true, $z]"),
            "ListLiteral" to ("MATCH (n:Z) RETURN toString([n, 1])" to "[$z, 1]"),
            "MapLiteral" to ("MATCH (n:Z) RETURN toString({a: n})" to "{a: $z}"),
            "MapProjection" to ("MATCH (n:Z) RETURN toString(n {.name, self: n})" to "{name: z, self: $z}"),
            "Binary" to ("MATCH (n:Z) RETURN toString([n] + [n])" to "[$z, $z]"),
            "Unary" to ("MATCH (n:Z) RETURN toString([NOT n:Z, n IS NULL, n])" to "[false, false, $z]"),
            "Index" to ("MATCH (n:Z) RETURN toString([n][0])" to z),
            "Slice" to ("MATCH (n:Z) RETURN toString([n, 1][0..1])" to "[$z]"),
            "Function" to ("MATCH (n:Z) RETURN toString(head([n]))" to z),
            "CountStar" to ("MATCH (n:Z) RETURN toString({c: count(*)})" to "{c: 1}"),
            "Case" to ("MATCH (n:Z) RETURN toString(CASE WHEN true THEN n END)" to z),
            "ListComprehension" to ("MATCH (n:Z) RETURN toString([x IN [n] | x])" to "[$z]"),
            "Reduce" to ("MATCH (n:Z) RETURN toString(reduce(acc = null, x IN [n] | x))" to z),
            "PatternComprehension" to ("MATCH (n:Z) RETURN toString([(n)-->(m) | m])" to "[(:Y)]"),
            // A pattern is a condition alone, as in Neo4j: here, a CASE's.
            "PatternPredicate" to ("MATCH (n:Z) RETURN toString(CASE WHEN (n)-->() THEN n END)" to z),
            "Exists" to ("MATCH (n:Z) RETURN toString([EXISTS { (n)-->() }, n])" to "[true, $z]"),
            "Subquery" to ("MATCH (n:Z) RETURN toString([COUNT { MATCH (n)-->() }, n])" to "[1, $z]"),
            "Quantifier" to ("MATCH (n:Z) RETURN toString([any(x IN [n] WHERE x:Z), n])" to "[true, $z]"),
        )
        val kinds = org.drivine.cypher.ast.Expression::class.java.declaredClasses
            .filter { org.drivine.cypher.ast.Expression::class.java.isAssignableFrom(it) }.map { it.simpleName }.toSet()
        assertEquals(kinds, byKind.keys, "a kind of expression #899's walk doesn't place, or one gone")
        SqliteStore().use { store ->
            store.run(checklistGraph)
            byKind.values.forEach { (cypher, want) ->
                val parameters = mapOf("p" to 1L)
                if (want == null) assertRefused(cypher, parameters) else assertEquals(listOf(want), texts(store, cypher, parameters), cypher)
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
